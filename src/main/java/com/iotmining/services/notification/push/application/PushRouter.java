package com.iotmining.services.notification.push.application;

import com.iotmining.services.notification.push.application.EventParser.MalformedEventException;
import com.iotmining.services.notification.push.application.PushMetrics.Reason;
import com.iotmining.services.notification.push.application.SourceGate.Decision;
import com.iotmining.services.notification.push.domain.Camera;
import com.iotmining.services.notification.push.domain.CameraEvent;
import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.domain.Installation;
import com.iotmining.services.notification.push.domain.PushPreferences;
import com.iotmining.services.notification.push.domain.Recipient;
import com.iotmining.services.notification.push.infrastructure.CameraDirectory;
import com.iotmining.services.notification.push.infrastructure.CameraDirectory.LookupFailedException;
import com.iotmining.services.notification.push.infrastructure.InstallationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Decides which event becomes an alert on which phone. */
public class PushRouter {

    private static final Logger log = LoggerFactory.getLogger(PushRouter.class);
    private static final int MAX_IN_FLIGHT = 64;
    private static final Duration STORAGE_WINDOW = Duration.ofSeconds(60);
    private static final Duration STORAGE_WAIT = Duration.ofSeconds(3);
    /**
     * How long a tamper event waits for a free lookup. It is the only kind that is queued at the broker, and it is
     * acknowledged after this, so it must not be dropped because other events used up the lookups of this second. A
     * camera that is not remembered as registered (after a restart, for example) queues only while fewer than
     * {@link CameraDirectory#MAX_UNKNOWN_WAITERS} such events wait; otherwise the event fails and is acknowledged at
     * once. The other kinds never wait.
     */
    private static final Duration TAMPER_LOOKUP_WAIT = Duration.ofSeconds(5);

    private final EventParser parser;
    private final EventAge age;
    private final SourceGate gate;
    private final CameraDirectory cameras;
    private final InstallationRepository installations;
    private final MessageFormatter formatter;
    private final PushDispatcher dispatcher;
    private final PushMetrics metrics;
    private final ExecutorService executor;
    private final Clock clock;
    private final Semaphore inFlight = new Semaphore(MAX_IN_FLIGHT, true);

    private volatile boolean accepting = true;

    private record Accepted(CameraEvent event, Instant lateSince, Instant receivedAt, long receivedNanos) {
    }

    public PushRouter(EventParser parser, EventAge age, SourceGate gate, CameraDirectory cameras,
                      InstallationRepository installations, MessageFormatter formatter, PushDispatcher dispatcher,
                      PushMetrics metrics, ExecutorService executor, Clock clock) {
        this.parser = parser;
        this.age = age;
        this.gate = gate;
        this.cameras = cameras;
        this.installations = installations;
        this.formatter = formatter;
        this.dispatcher = dispatcher;
        this.metrics = metrics;
        this.executor = executor;
        this.clock = clock;
    }

    /**
     * Handles one MQTT message. Called by one thread, in the order of arrival. Blocks while too many alerts are in
     * flight.
     *
     * @param acknowledge called once, when every phone has a final result or a scheduled retry
     */
    public void accept(String topic, byte[] payload, Runnable acknowledge) throws InterruptedException {
        if (!accepting) {
            return;
        }
        List<Accepted> alerts = screen(topic, payload);
        if (alerts.isEmpty()) {
            acknowledge.run();
            return;
        }
        AtomicInteger open = new AtomicInteger(alerts.size());
        AtomicBoolean complete = new AtomicBoolean(true);
        for (Accepted alert : alerts) {
            inFlight.acquire();
            executor.execute(() -> {
                try {
                    route(alert);
                } catch (InterruptedException e) {
                    complete.set(false);
                    Thread.currentThread().interrupt();
                } catch (RuntimeException e) {
                    log.error("Alert {} failed: {}", alert.event().eventId(), e.getClass().getSimpleName());
                } finally {
                    try {
                        if (open.decrementAndGet() == 0 && complete.get()) {
                            acknowledge.run();
                        }
                    } finally {
                        inFlight.release();
                    }
                }
            });
        }
    }

    /** The steps that need no other system. Most events end here. */
    private List<Accepted> screen(String topic, byte[] payload) {
        Instant receivedAt = clock.instant();
        long receivedNanos = System.nanoTime();
        List<CameraEvent> events;
        try {
            events = parser.parse(topic, payload);
        } catch (MalformedEventException e) {
            metrics.suppressed(e.kind(), Reason.MALFORMED);
            log.debug("Malformed camera message: {}", e.getMessage());
            return List.of();
        }
        List<Accepted> alerts = new ArrayList<>();
        for (CameraEvent event : events) {
            if (!gate.observe(event)) {
                metrics.suppressed(event.kind(), Reason.INACTIVE);
                continue;
            }
            EventAge.Verdict verdict = age.of(event);
            if (verdict.stale()) {
                metrics.suppressed(event.kind(), Reason.STALE);
                continue;
            }
            boolean late = verdict.late() != null;
            Decision decision = gate.check(event, late);
            if (decision != Decision.ALERT) {
                metrics.suppressed(event.kind(), decision == Decision.CAP ? Reason.CAP : Reason.GATE);
                continue;
            }
            alerts.add(new Accepted(event, late ? receivedAt.minus(verdict.late()) : null, receivedAt, receivedNanos));
        }
        return alerts;
    }

    private void route(Accepted alert) throws InterruptedException {
        CameraEvent event = alert.event();
        EventKind kind = event.kind();
        Optional<Camera> camera;
        try {
            camera = cameras.find(event.camera(), kind == EventKind.TAMPER ? TAMPER_LOOKUP_WAIT : Duration.ZERO);
        } catch (LookupFailedException e) {
            metrics.suppressed(kind, Reason.LOOKUP_FAILED);
            return;
        }
        if (camera.isEmpty()) {
            metrics.suppressed(kind, Reason.UNREGISTERED);
            return;
        }
        List<Recipient> recipients = recipients(kind, camera.get().allowedIds());
        if (recipients == null) {
            metrics.suppressed(kind, Reason.STORAGE_FAILED);
            return;
        }
        if (recipients.isEmpty()) {
            metrics.suppressed(kind, Reason.NO_RECIPIENT);
            return;
        }
        List<Installation> phones = select(recipients, kind, camera.get().deviceId(), alert.receivedAt());
        if (!phones.isEmpty()) {
            dispatcher.deliver(formatter.format(event, camera.get(), alert.lateSince(), alert.receivedAt()), phones,
                    alert.receivedNanos());
        }
    }

    private List<Installation> select(List<Recipient> recipients, EventKind kind, UUID deviceId, Instant receivedAt) {
        List<Installation> phones = new ArrayList<>();
        Set<UUID> suppressed = new HashSet<>();
        for (Recipient recipient : recipients) {
            PushPreferences preferences = recipient.preferences();
            Reason reason = null;
            if (!preferences.wants(kind, deviceId)) {
                reason = Reason.PREFERENCE;
            } else if (preferences.quietHours() != null
                    && preferences.quietHours().suppresses(receivedAt, kind.severity())) {
                reason = Reason.QUIET_HOURS;
            }
            if (reason == null) {
                phones.add(recipient.installation());
            } else if (suppressed.add(recipient.installation().userId())) {
                metrics.suppressed(kind, reason);
            }
        }
        return phones;
    }

    /** @return the phones, or {@code null} if the database did not answer; a tamper alert waits for it for a while */
    private List<Recipient> recipients(EventKind kind, Set<UUID> allowedIds) throws InterruptedException {
        long start = System.nanoTime();
        while (true) {
            try {
                return installations.findRecipients(allowedIds);
            } catch (DataAccessException e) {
                log.warn("Recipients could not be read: {}", e.getClass().getSimpleName());
                Duration elapsed = Duration.ofNanos(System.nanoTime() - start);
                if (kind != EventKind.TAMPER || elapsed.plus(STORAGE_WAIT).compareTo(STORAGE_WINDOW) > 0) {
                    return null;
                }
                Thread.sleep(STORAGE_WAIT);
            }
        }
    }

    public void resume() {
        accepting = true;
    }

    /** Events between their receipt and the end of their delivery; at most {@value #MAX_IN_FLIGHT}. */
    public int alertsInFlight() {
        return MAX_IN_FLIGHT - inFlight.availablePermits();
    }

    /**
     * Takes no more messages and waits for the alerts in flight. A message that arrives later is not acknowledged, so
     * the broker delivers it again.
     */
    public void drain(Duration timeout) throws InterruptedException {
        accepting = false;
        if (inFlight.tryAcquire(MAX_IN_FLIGHT, timeout.toMillis(), TimeUnit.MILLISECONDS)) {
            inFlight.release(MAX_IN_FLIGHT);
        }
    }
}
