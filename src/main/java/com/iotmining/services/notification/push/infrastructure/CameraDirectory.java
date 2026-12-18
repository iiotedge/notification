package com.iotmining.services.notification.push.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.iotmining.services.notification.push.PushProperties;
import com.iotmining.services.notification.push.application.PreferencesCodec;
import com.iotmining.services.notification.push.application.PushJson;
import com.iotmining.services.notification.push.application.PushMetrics;
import com.iotmining.services.notification.push.domain.Camera;
import com.iotmining.services.notification.push.domain.CameraEvent.CameraRef;
import com.iotmining.services.notification.utils.LogThrottle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Asks device-management which registered device a camera is and who may see it, and remembers the answers.
 *
 * <p>At most 20 lookups per second reach device-management. Cameras that answered as registered before have a budget of
 * their own, so names that device-management does not know cannot use up the lookups of known cameras, and they are
 * remembered apart, so they cannot push known cameras out of memory either. A caller that may wait for a free lookup
 * queues for it, first come first served, without holding any lock. For names that were not registered at their last
 * lookup, or are not remembered at all (after a restart, for new cameras), at most {@value #MAX_UNKNOWN_WAITERS} callers
 * queue; the others fail at once.
 */
public class CameraDirectory {

    private static final Logger log = LoggerFactory.getLogger(CameraDirectory.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(1);
    private static final long SECOND = Duration.ofSeconds(1).toNanos();
    private static final long FRESH = Duration.ofSeconds(60).toNanos();
    private static final long FRESH_UNKNOWN = Duration.ofSeconds(30).toNanos();
    private static final long USABLE_IF_UNAVAILABLE = Duration.ofMinutes(10).toNanos();
    /** Lookups per second of cameras that were registered at their last lookup. */
    public static final int KNOWN_LOOKUPS_PER_SECOND = 15;
    /** Lookups per second of all other names. */
    public static final int UNKNOWN_LOOKUPS_PER_SECOND = 5;
    private static final int MAX_KNOWN = 10_000;
    private static final int MAX_UNKNOWN = 2_000;
    private static final int LOCKS = 64;
    /**
     * Callers that may queue for a lookup of a name not registered at its last lookup. In the longest wait the router
     * allows (5 seconds) at most about 25 of them can be served; a longer queue would only keep events waiting that
     * then fail anyway.
     */
    public static final int MAX_UNKNOWN_WAITERS = 32;
    /** How often a queued caller that is not first in line looks again. */
    private static final long POLL = Duration.ofMillis(50).toNanos();

    /** device-management did not answer, or no lookup was free, and there is no recent answer to fall back on. */
    public static class LookupFailedException extends Exception {
        LookupFailedException(String reason) {
            super(reason);
        }
    }

    /** Waits for the next lookup; {@link Thread#sleep} in production, a clock that moves in tests. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(long nanos) throws InterruptedException;
    }

    /** @param camera {@code null} if the camera is not registered */
    private record Entry(Camera camera, long loadedAt) {
    }

    /**
     * Lookups per one-second window, with a queue of callers that wait for one. Queued callers are served first and in
     * the order they came: while one waits, every other caller either joins the queue or gets no lookup.
     */
    static final class Budget {
        private final int perSecond;
        private final int maxWaiters;
        private final ArrayDeque<Object> queue = new ArrayDeque<>();
        private long windowStart;
        private int used;

        Budget(int perSecond, int maxWaiters, long now) {
            this.perSecond = perSecond;
            this.maxWaiters = maxWaiters;
            this.windowStart = now;
        }

        /** A lookup for a caller that is not queued; none while anyone is queued. */
        synchronized boolean take(long now) {
            return queue.isEmpty() && grant(now);
        }

        /** @return the place in the queue, or {@code null} if the queue is full */
        synchronized Object join() {
            if (queue.size() >= maxWaiters) {
                return null;
            }
            Object place = new Object();
            queue.addLast(place);
            return place;
        }

        /** A lookup for the first in the queue; it then leaves the queue. */
        synchronized boolean takeInTurn(Object place, long now) {
            if (queue.peekFirst() != place || !grant(now)) {
                return false;
            }
            queue.removeFirst();
            return true;
        }

        synchronized void leave(Object place) {
            queue.remove(place);
        }

        synchronized boolean isFirst(Object place) {
            return queue.peekFirst() == place;
        }

        synchronized long untilNextWindow(long now) {
            return Math.max(1, windowStart + SECOND - now);
        }

        synchronized int waiting() {
            return queue.size();
        }

        private boolean grant(long now) {
            if (now - windowStart >= SECOND) {
                windowStart = now;
                used = 0;
            }
            if (used >= perSecond) {
                return false;
            }
            used++;
            return true;
        }
    }

    private final PushProperties.DeviceManagement settings;
    private final HttpClient http;
    private final PushMetrics metrics;
    private final LongSupplier clock;
    private final Sleeper sleeper;
    private final Lock[] locks = new Lock[LOCKS];
    private final Map<CameraRef, Entry> known = lru(MAX_KNOWN);
    private final Map<CameraRef, Entry> unknown = lru(MAX_UNKNOWN);
    private final Budget knownLookups;
    private final Budget unknownLookups;
    private final LogThrottle warnings = new LogThrottle(Duration.ofSeconds(10));

    public CameraDirectory(PushProperties.DeviceManagement settings, HttpClient http, PushMetrics metrics,
                           LongSupplier clock) {
        this(settings, http, metrics, clock, nanos -> Thread.sleep(Duration.ofNanos(nanos)));
    }

    /** @param clock nanoseconds, as {@link System#nanoTime()} */
    public CameraDirectory(PushProperties.DeviceManagement settings, HttpClient http, PushMetrics metrics,
                           LongSupplier clock, Sleeper sleeper) {
        this.settings = settings;
        this.http = http;
        this.metrics = metrics;
        this.clock = clock;
        this.sleeper = sleeper;
        this.knownLookups = new Budget(KNOWN_LOOKUPS_PER_SECOND, Integer.MAX_VALUE, clock.getAsLong());
        this.unknownLookups = new Budget(UNKNOWN_LOOKUPS_PER_SECOND, MAX_UNKNOWN_WAITERS, clock.getAsLong());
        for (int i = 0; i < LOCKS; i++) {
            locks[i] = new ReentrantLock();
        }
    }

    private static Map<CameraRef, Entry> lru(int capacity) {
        return new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<CameraRef, Entry> eldest) {
                return size() > capacity;
            }
        };
    }

    /** @return the camera, or empty if it is not registered; no wait for a lookup */
    public Optional<Camera> find(CameraRef ref) throws LookupFailedException, InterruptedException {
        return find(ref, Duration.ZERO);
    }

    /**
     * Lookups of the same camera share one call. A caller that waits for a free lookup holds no lock meanwhile.
     *
     * @param patience how long to wait for a free lookup when the budget of this second is used up; a name that was
     *                 not registered at its last lookup, or is not remembered, waits only if fewer than
     *                 {@value #MAX_UNKNOWN_WAITERS} such callers wait already
     * @return the camera, or empty if it is not registered
     */
    public Optional<Camera> find(CameraRef ref, Duration patience) throws LookupFailedException, InterruptedException {
        Entry current = entry(ref);
        if (isFresh(current)) {
            return Optional.ofNullable(current.camera());
        }
        Lock lock = locks[Math.floorMod(ref.hashCode(), LOCKS)];
        boolean permitted = false;
        boolean waited = false;
        while (true) {
            Budget budget;
            lock.lockInterruptibly();
            try {
                current = entry(ref);
                if (isFresh(current)) {
                    return Optional.ofNullable(current.camera());
                }
                boolean registered = current != null && current.camera() != null;
                if (settings.url().isBlank()) {
                    return fallBack(current, new LookupFailedException("DMS_URL is not set"));
                }
                budget = registered ? knownLookups : unknownLookups;
                boolean mayWait = patience.isPositive();
                permitted = permitted || budget.take(clock.getAsLong());
                if (permitted) {
                    return lookUp(ref, current);
                }
                if (!mayWait || waited) {
                    return fallBack(current, failed("too many lookups"));
                }
            } finally {
                lock.unlock();
            }
            Turn turn = awaitPermit(ref, budget, patience);
            permitted = turn == Turn.GRANTED;
            waited = true;
        }
    }

    /** How a wait in the queue ended. */
    private enum Turn {
        /** A lookup was granted. */
        GRANTED,
        /** Another caller looked the camera up meanwhile; no lookup was used. */
        NOT_NEEDED,
        /** The queue was full, or the patience ran out. */
        NONE
    }

    /** Calls device-management with a lookup already granted. Runs under the lock of {@code ref}. */
    private Optional<Camera> lookUp(CameraRef ref, Entry current) throws LookupFailedException, InterruptedException {
        try {
            Entry loaded = new Entry(load(ref), clock.getAsLong());
            remember(ref, loaded);
            return Optional.ofNullable(loaded.camera());
        } catch (LookupFailedException e) {
            return fallBack(current, e);
        }
    }

    /** The last answer for a registered camera if it is recent enough; otherwise the failure. */
    private Optional<Camera> fallBack(Entry current, LookupFailedException failure) throws LookupFailedException {
        if (current != null && current.camera() != null
                && clock.getAsLong() - current.loadedAt() < USABLE_IF_UNAVAILABLE) {
            return Optional.of(current.camera());
        }
        throw failure;
    }

    private Entry entry(CameraRef ref) {
        synchronized (known) {
            Entry entry = known.get(ref);
            return entry != null ? entry : unknown.get(ref);
        }
    }

    private void remember(CameraRef ref, Entry entry) {
        synchronized (known) {
            if (entry.camera() != null) {
                unknown.remove(ref);
                known.put(ref, entry);
            } else {
                known.remove(ref);
                unknown.put(ref, entry);
            }
        }
    }

    private boolean isFresh(Entry entry) {
        return entry != null
                && clock.getAsLong() - entry.loadedAt() < (entry.camera() == null ? FRESH_UNKNOWN : FRESH);
    }

    private Camera load(CameraRef ref) throws LookupFailedException, InterruptedException {
        HttpResponse<byte[]> response;
        try {
            response = HttpCalls.send(http, HttpRequest.newBuilder(uri(ref))
                    .header("X-Service-Token", settings.token())
                    .header("Accept", "application/json").GET().build(), TIMEOUT);
        } catch (IOException e) {
            throw failed(e.getClass().getSimpleName());
        }
        // Only 404 says that the camera is not registered; any other status says nothing about it.
        return switch (response.statusCode()) {
            case 200 -> PushJson.read(response.body()).flatMap(this::camera)
                    .orElseThrow(() -> failed("unreadable answer"));
            case 404 -> null;
            default -> throw failed("status " + response.statusCode());
        };
    }

    private LookupFailedException failed(String reason) {
        long held = warnings.admit();
        if (held != LogThrottle.HOLD) {
            log.warn("Camera lookup failed: {} ({} more since the last report)", reason, held);
        }
        return new LookupFailedException(reason);
    }

    private URI uri(CameraRef ref) {
        return URI.create(trimSlash(settings.url()) + "/internal/v1/cameras/resolve?groupId=" + encode(ref.groupId())
                + "&nodeId=" + encode(ref.nodeId()) + "&firmwareId=" + encode(ref.firmwareId()));
    }

    static String trimSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private Optional<Camera> camera(JsonNode body) {
        Optional<UUID> deviceId = PreferencesCodec.uuid(body.path("deviceId").asText(null));
        Optional<UUID> tenantId = PreferencesCodec.uuid(body.path("tenantId").asText(null));
        if (deviceId.isEmpty() || tenantId.isEmpty() || !body.path("allowedIds").isArray()) {
            return Optional.empty();
        }
        Set<UUID> allowedIds = new HashSet<>();
        for (JsonNode entry : body.path("allowedIds")) {
            PreferencesCodec.uuid(entry.asText(null)).ifPresentOrElse(allowedIds::add, metrics::allowedIdSkipped);
        }
        return Optional.of(new Camera(deviceId.get(), tenantId.get(), body.path("name").asText(null),
                Set.copyOf(allowedIds)));
    }

    /**
     * Queues, without any lock, until it is this caller's turn and the budget has a lookup, or {@code patience} is
     * over. While it waits, callers that do not queue get no lookup from this budget. A caller whose camera was looked
     * up by another caller meanwhile leaves the queue without using a lookup.
     *
     * @return {@link Turn#NONE} at once if the queue is full
     */
    private Turn awaitPermit(CameraRef ref, Budget budget, Duration patience) throws InterruptedException {
        long deadline = clock.getAsLong() + patience.toNanos();
        Object place = budget.join();
        if (place == null) {
            return Turn.NONE;
        }
        try {
            while (true) {
                if (isFresh(entry(ref))) {
                    return Turn.NOT_NEEDED;
                }
                long now = clock.getAsLong();
                if (budget.takeInTurn(place, now)) {
                    return Turn.GRANTED;
                }
                long left = deadline - now;
                if (left <= 0) {
                    return Turn.NONE;
                }
                sleeper.sleep(Math.min(left, budget.isFirst(place) ? budget.untilNextWindow(now) : POLL));
            }
        } finally {
            budget.leave(place);
        }
    }

    /** Callers that queue for a lookup of a name not registered at its last lookup. */
    int unknownWaiters() {
        return unknownLookups.waiting();
    }
}
