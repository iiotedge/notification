package com.iotmining.services.notification.push.application;

import com.iotmining.services.notification.push.application.PushMetrics.BindingDrop;
import com.iotmining.services.notification.push.application.PushMetrics.Reason;
import com.iotmining.services.notification.push.application.PushMetrics.RetryDrop;
import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.domain.Installation;
import com.iotmining.services.notification.push.domain.Platform;
import com.iotmining.services.notification.push.domain.PushMessage;
import com.iotmining.services.notification.push.domain.SendResult;
import com.iotmining.services.notification.push.domain.SendResult.Outcome;
import com.iotmining.services.notification.push.infrastructure.DeliveryClaims;
import com.iotmining.services.notification.push.infrastructure.DeliveryClaims.Claim;
import com.iotmining.services.notification.push.infrastructure.InstallationRepository;
import com.iotmining.services.notification.push.infrastructure.SnapshotUrlClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.function.DoubleSupplier;

/**
 * Delivers one alert to a list of phones. Each phone is claimed right before its first attempt, so an alert that is
 * processed again reaches only the phones it has not been handed over for.
 *
 * <p>When a provider did not take a critical or high alert, that phone gets retries of its own. They wait in memory,
 * apart from the delivery: {@link #deliver} returns once every phone has a final result or a scheduled retry. A retry
 * waits at least as long as the provider's answer and rules ask for, and none starts once the alert has expired.
 */
public class PushDispatcher {

    private static final Logger log = LoggerFactory.getLogger(PushDispatcher.class);
    private static final int MAX_CALLS = 100;
    static final int MAX_RETRIES = 4;
    static final int MAX_PENDING_RETRIES = 1_000;
    /** Our own waits, for a request that never left this host and a provider that names none. */
    private static final List<Duration> STEPS = List.of(Duration.ofMillis(500), Duration.ofSeconds(2),
            Duration.ofSeconds(5), Duration.ofSeconds(15));
    /** A wait is lengthened by a random part of up to a quarter, never shortened. */
    private static final double MAX_JITTER = 0.25;
    /** Longer than any alert lives; longer waits are cut to this before they are doubled or lengthened. */
    private static final Duration MAX_WAIT = Duration.ofDays(1);
    /** A first attempt that waited longer than this for a free call checks again that the phone is still bound. */
    static final Duration LONG_CALL_WAIT = Duration.ofSeconds(1);

    /** Runs a task once after a delay, on a thread of its own. */
    @FunctionalInterface
    public interface RetryTimer {
        void schedule(Duration delay, Runnable task);
    }

    private final Map<Platform, PushProvider> providers;
    private final DeliveryClaims claims;
    private final SnapshotUrlClient snapshots;
    private final InstallationRepository installations;
    private final PushMetrics metrics;
    private final ExecutorService executor;
    private final RetryTimer timer;
    private final Duration maxAge;
    private final Clock clock;
    private final DoubleSupplier jitter;
    private final Semaphore calls = new Semaphore(MAX_CALLS, true);
    private final Set<Attempt> pending = ConcurrentHashMap.newKeySet();

    /** Guarded by {@link #pending}. */
    private boolean retriesStopped;

    /**
     * @param maxAge a retry that starts later than this after the receipt of the event uses the late form
     * @param jitter random numbers from 0 (inclusive) to 1 (exclusive)
     */
    public PushDispatcher(Map<Platform, PushProvider> providers, DeliveryClaims claims, SnapshotUrlClient snapshots,
                          InstallationRepository installations, PushMetrics metrics, ExecutorService executor,
                          RetryTimer timer, Duration maxAge, Clock clock, DoubleSupplier jitter) {
        this.providers = providers;
        this.claims = claims;
        this.snapshots = snapshots;
        this.installations = installations;
        this.metrics = metrics;
        this.executor = executor;
        this.timer = timer;
        this.maxAge = maxAge;
        this.clock = clock;
        this.jitter = jitter;
    }

    /** The delivery to one phone, after {@code retries} retries. Identity matters: each one is pending once. */
    private static final class Attempt {
        private final PushMessage message;
        private final Installation phone;
        private final OptionalInt badge;
        private final int retries;
        private final long receivedNanos;

        private Attempt(PushMessage message, Installation phone, OptionalInt badge, int retries, long receivedNanos) {
            this.message = message;
            this.phone = phone;
            this.badge = badge;
            this.retries = retries;
            this.receivedNanos = receivedNanos;
        }

        private Attempt next(PushMessage content) {
            return new Attempt(content, phone, badge, retries + 1, receivedNanos);
        }
    }

    /** Values that are looked up once per alert, by the first phone that needs them. */
    private final class Shared {
        private final Map<UUID, FutureTask<OptionalInt>> badges = new ConcurrentHashMap<>();
        private final FutureTask<PushMessage> message;

        private Shared(PushMessage message) {
            this.message = new FutureTask<>(() ->
                    snapshots.find(message.deviceId()).map(message::withSnapshotUrl).orElse(message));
        }

        private OptionalInt badge(UUID userId) throws InterruptedException, ExecutionException {
            return get(badges.computeIfAbsent(userId, id -> new FutureTask<>(() -> claims.incrementBadge(id))));
        }

        private PushMessage message() throws InterruptedException, ExecutionException {
            return get(message);
        }

        private <T> T get(FutureTask<T> task) throws InterruptedException, ExecutionException {
            task.run();
            return task.get();
        }
    }

    /**
     * Returns when every phone has a final result or a scheduled retry.
     *
     * @param receivedAt when the event arrived, from {@link System#nanoTime()}
     */
    public void deliver(PushMessage message, List<Installation> phones, long receivedAt) throws InterruptedException {
        Shared shared = new Shared(message);
        List<Future<?>> deliveries = new ArrayList<>(phones.size());
        for (Installation phone : phones) {
            deliveries.add(executor.submit(() -> {
                deliver(message, shared, phone, receivedAt);
                return null;
            }));
        }
        boolean interrupted = false;
        for (Future<?> delivery : deliveries) {
            try {
                delivery.get();
            } catch (ExecutionException e) {
                interrupted |= e.getCause() instanceof InterruptedException;
            }
        }
        if (interrupted) {
            throw new InterruptedException("delivery was interrupted");
        }
    }

    /** Ends every pending retry as {@code failed}; retries that come up later end the same way. */
    public void stopRetries() {
        List<Attempt> stopped;
        synchronized (pending) {
            retriesStopped = true;
            stopped = new ArrayList<>(pending);
            pending.clear();
        }
        stopped.forEach(attempt -> dropRetry(attempt, RetryDrop.SHUTDOWN));
    }

    public void resumeRetries() {
        synchronized (pending) {
            retriesStopped = false;
        }
    }

    /** Retries waiting for their time; at most {@value #MAX_PENDING_RETRIES}. */
    public int pendingRetries() {
        return pending.size();
    }

    /** Calls to the providers that have not answered yet; at most {@value #MAX_CALLS}. */
    public int callsInFlight() {
        return MAX_CALLS - calls.availablePermits();
    }

    /**
     * The wait before the next attempt: the largest of the provider's hint, doubled per retry made so far, and our
     * own step; then lengthened by up to a quarter.
     *
     * @param hint    the least wait the last answer asks for, or {@code null}
     * @param retries retries made so far
     * @param random  from 0 (inclusive) to 1 (exclusive)
     */
    static Duration waitBefore(Duration hint, int retries, double random) {
        Duration wait = STEPS.get(Math.min(retries, STEPS.size() - 1));
        if (hint != null) {
            Duration doubled = shorter(hint, MAX_WAIT).multipliedBy(1L << Math.min(retries, 30));
            if (doubled.compareTo(wait) > 0) {
                wait = shorter(doubled, MAX_WAIT);
            }
        }
        return wait.plusNanos((long) (wait.toNanos() * MAX_JITTER * random));
    }

    private static Duration shorter(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }

    private void deliver(PushMessage message, Shared shared, Installation phone, long receivedAt)
            throws InterruptedException {
        try {
            PushProvider provider = providers.get(phone.platform());
            Instant asked = clock.instant();
            calls.acquire();
            Attempt first;
            SendResult result;
            try {
                if (Duration.between(asked, clock.instant()).compareTo(LONG_CALL_WAIT) > 0
                        && !isStillBound(new Attempt(message, phone, OptionalInt.empty(), 0, receivedAt))) {
                    return;
                }
                if (!claim(message, phone)) {
                    return;
                }
                first = new Attempt(shared.message(), phone, shared.badge(phone.userId()), 0, receivedAt);
                result = provider.send(phone, first.message, first.badge);
            } finally {
                calls.release();
            }
            settle(first, result);
        } catch (ExecutionException | RuntimeException e) {
            log.error("Push to installation {} failed: {}", phone.shortId(), e.getClass().getSimpleName());
            finish(new Attempt(message, phone, OptionalInt.empty(), 0, receivedAt),
                    SendResult.unknown("internal error"));
        }
    }

    /** Ends the delivery to the phone, or schedules its next attempt. */
    private void settle(Attempt attempt, SendResult result) {
        PushMessage message = attempt.message;
        if (!result.retryable() || !message.severity().urgent() || attempt.retries >= MAX_RETRIES) {
            finish(attempt, result);
            return;
        }
        Duration wait = waitBefore(result.retryAfter(), attempt.retries, jitter.getAsDouble());
        if (!clock.instant().plus(wait).isBefore(message.expiresAt())) {
            finish(attempt, result);
            return;
        }
        Attempt next = attempt.next(message);
        RetryDrop dropped;
        synchronized (pending) {
            dropped = retriesStopped ? RetryDrop.SHUTDOWN
                    : pending.size() >= MAX_PENDING_RETRIES ? RetryDrop.OVERFLOW : null;
            if (dropped == null) {
                pending.add(next);
            }
        }
        if (dropped == null) {
            try {
                timer.schedule(wait, () -> start(next));
                return;
            } catch (RuntimeException e) {
                pending.remove(next);
                dropped = RetryDrop.SHUTDOWN;
            }
        }
        dropRetry(attempt, dropped);
    }

    /** Ends the delivery as {@code failed}, as before, and counts why the retry was not made. */
    private void dropRetry(Attempt attempt, RetryDrop reason) {
        metrics.retryDropped(reason);
        finish(attempt, SendResult.failed(reason == RetryDrop.OVERFLOW ? "retry_dropped" : "shutdown"));
    }

    /** Called by the timer; hands the attempt to a worker unless it was stopped meanwhile. */
    private void start(Attempt attempt) {
        if (!pending.remove(attempt)) {
            return;
        }
        try {
            executor.execute(() -> retry(attempt));
        } catch (RejectedExecutionException e) {
            dropRetry(attempt, RetryDrop.SHUTDOWN);
        }
    }

    private void retry(Attempt scheduled) {
        try {
            if (!isStillBound(scheduled)) {
                return;
            }
            retryBound(scheduled);
        } catch (RuntimeException e) {
            log.error("Retry to installation {} failed: {}", scheduled.phone.shortId(), e.getClass().getSimpleName());
            finish(scheduled, SendResult.unknown("internal error"));
        }
    }

    /**
     * A retry, or a first attempt that waited long for a free call, goes only to a phone that is still registered to
     * the same user in the same tenant with the same token; otherwise the attempt ends here. Such an end is counted in
     * {@code push.binding.dropped}, not in {@code push.sent}: no alert was meant for the phone any more.
     */
    private boolean isStillBound(Attempt scheduled) {
        boolean bound;
        try {
            bound = installations.isBound(scheduled.phone);
        } catch (DataAccessException e) {
            dropBinding(scheduled, BindingDrop.STORAGE_FAILED);
            return false;
        }
        if (!bound) {
            dropBinding(scheduled, BindingDrop.UNREGISTERED);
        }
        return bound;
    }

    private void dropBinding(Attempt attempt, BindingDrop reason) {
        PushMessage message = attempt.message;
        Installation phone = attempt.phone;
        metrics.bindingDropped(message.kind(), reason, attempt.retries == 0);
        log.info("push result=dropped platform={} kind={} eventId={} deviceId={} tenantId={} installation={} "
                        + "reason={} retries={}",
                phone.platform().value(), message.kind().topic(), message.eventId(), message.deviceId(),
                message.tenantId(), phone.shortId(), reason.name().toLowerCase(Locale.ROOT), attempt.retries);
    }

    private void retryBound(Attempt scheduled) {
        PushMessage content = scheduled.message;
        if (!content.late() && clock.instant().isAfter(content.receivedAt().plus(maxAge))) {
            content = content.asLate();
        }
        Attempt attempt = content == scheduled.message ? scheduled
                : new Attempt(content, scheduled.phone, scheduled.badge, scheduled.retries, scheduled.receivedNanos);
        SendResult result;
        try {
            calls.acquire();
            try {
                metrics.retried(attempt.phone.platform(), attempt.message.kind());
                result = providers.get(attempt.phone.platform()).send(attempt.phone, attempt.message, attempt.badge);
            } finally {
                calls.release();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            dropRetry(attempt, RetryDrop.SHUTDOWN);
            return;
        } catch (RuntimeException e) {
            log.error("Push to installation {} failed: {}", attempt.phone.shortId(), e.getClass().getSimpleName());
            result = SendResult.unknown("internal error");
        }
        settle(attempt, result);
    }

    private boolean claim(PushMessage message, Installation phone) {
        Claim claim = claims.claim(message.eventId(), phone.installationId());
        if (claim == Claim.UNAVAILABLE && message.kind() == EventKind.TAMPER) {
            metrics.claimBypassed();
            return true;
        }
        if (claim != Claim.GRANTED) {
            metrics.suppressed(message.kind(), claim == Claim.DUPLICATE ? Reason.DUPLICATE : Reason.CLAIM_FAILED);
        }
        return claim == Claim.GRANTED;
    }

    private void finish(Attempt attempt, SendResult result) {
        PushMessage message = attempt.message;
        Installation phone = attempt.phone;
        metrics.sent(phone.platform(), message.kind(), result.outcome());
        if (result.outcome() == Outcome.SENT && attempt.retries == 0 && !message.late()) {
            metrics.latency(phone.platform(), message.kind(),
                    Duration.ofNanos(System.nanoTime() - attempt.receivedNanos));
        }
        log.info("push result={} platform={} kind={} eventId={} deviceId={} tenantId={} installation={} "
                        + "providerId={} reason={} retries={}",
                result.outcome().label(), phone.platform().value(), message.kind().topic(), message.eventId(),
                message.deviceId(), message.tenantId(), phone.shortId(), result.providerId(), result.reason(),
                attempt.retries);
        if (result.outcome() == Outcome.INVALID_TOKEN) {
            try {
                installations.deleteInvalid(phone, result.invalidSince());
            } catch (DataAccessException e) {
                log.warn("Installation {} could not be deleted: {}", phone.shortId(), e.getClass().getSimpleName());
            }
        }
    }
}
