package com.iotmining.services.notification.push.application;

import com.iotmining.services.notification.push.PushProperties;
import com.iotmining.services.notification.push.domain.CameraEvent;
import com.iotmining.services.notification.push.domain.CameraEvent.CameraRef;
import com.iotmining.services.notification.push.domain.EventKind;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Turns a stream of events into alerts. The first event of an episode alerts; further events keep the episode quiet
 * until they stop for a while, or until it has gone on for long.
 *
 * <p>The state is in memory and bounded. Time is monotonic, in nanoseconds.
 */
public class SourceGate {

    private static final int MAX_KEYS = 50_000;
    private static final Duration MIN_IDLE = Duration.ofMinutes(15);
    private static final int MAX_SUBJECT_LENGTH = 64;
    private static final long MINUTE = Duration.ofMinutes(1).toNanos();

    public enum Decision { ALERT, GATE, CAP }

    private static final class State {
        private long lastUse;
        private Long lastSeen;
        private Long lastAlert;
        private Boolean throttled;
        private Deque<Long> recentAlerts;
    }

    private final PushProperties.Gate settings;
    private final LongSupplier clock;
    private final int maxKeys;
    private final long idle;
    private final Map<String, State> states = new LinkedHashMap<>(16, 0.75f, true);

    public SourceGate(PushProperties.Gate settings, LongSupplier clock) {
        this(settings, clock, MAX_KEYS);
    }

    SourceGate(PushProperties.Gate settings, LongSupplier clock, int maxKeys) {
        this.settings = settings;
        this.clock = clock;
        this.maxKeys = maxKeys;
        Duration longest = settings.health().compareTo(settings.maxSilence()) > 0
                ? settings.health() : settings.maxSilence();
        this.idle = Math.max(MIN_IDLE.toNanos(), longest.plusMinutes(5).toNanos());
    }

    /**
     * Records state that is not an alert by itself: the end of a motion and the health of a camera.
     *
     * @return whether the event can become an alert
     */
    public synchronized boolean observe(CameraEvent event) {
        CameraEvent.Details details = event.details();
        return switch (event.kind()) {
            case TAMPER -> Boolean.TRUE.equals(details.active());
            case AI, CORRELATED, RULE -> true;
            case MOTION -> {
                if (Boolean.FALSE.equals(details.active())) {
                    state(episodeKey(event)).lastSeen = clock.getAsLong();
                    yield false;
                }
                yield true;
            }
            case HEALTH -> {
                if (details.throttled() == null) {
                    yield false;
                }
                State state = state(episodeKey(event));
                Boolean before = state.throttled;
                state.throttled = details.throttled();
                yield Boolean.FALSE.equals(before) && details.throttled();
            }
        };
    }

    /** @param late whether the event is reported late; late and fresh tampers are counted apart */
    public synchronized Decision check(CameraEvent event, boolean late) {
        long now = clock.getAsLong();
        EventKind kind = event.kind();
        State last = state(cameraKey(event.camera()) + "|" + kind + (late ? "|late" : ""));
        if (kind == EventKind.TAMPER) {
            if (last.lastAlert != null && now - last.lastAlert < settings.tamper().toNanos()) {
                return Decision.GATE;
            }
            last.lastAlert = now;
            return Decision.ALERT;
        }

        State episode = state(episodeKey(event));
        boolean isNew = episode.lastSeen == null || now - episode.lastSeen >= gap(kind).toNanos()
                || episode.lastAlert == null;
        boolean overdue = kind != EventKind.HEALTH && episode.lastAlert != null
                && now - episode.lastAlert >= settings.maxSilence().toNanos();
        episode.lastSeen = now;
        if (!isNew && !overdue) {
            return Decision.GATE;
        }
        if (last.lastAlert != null && now - last.lastAlert < leastTime(kind).toNanos()) {
            episode.lastAlert = null;
            return Decision.GATE;
        }
        if (!belowCap(event.camera(), now)) {
            episode.lastAlert = null;
            return Decision.CAP;
        }
        episode.lastAlert = now;
        last.lastAlert = now;
        return Decision.ALERT;
    }

    private boolean belowCap(CameraRef camera, long now) {
        State state = state(cameraKey(camera) + "|cap");
        if (state.recentAlerts == null) {
            state.recentAlerts = new ArrayDeque<>();
        }
        while (!state.recentAlerts.isEmpty() && now - state.recentAlerts.peekFirst() >= MINUTE) {
            state.recentAlerts.removeFirst();
        }
        if (state.recentAlerts.size() >= settings.maxPerMinute()) {
            return false;
        }
        state.recentAlerts.addLast(now);
        return true;
    }

    private Duration gap(EventKind kind) {
        return switch (kind) {
            case AI -> settings.ai();
            case RULE -> settings.rule();
            case CORRELATED -> settings.correlated();
            case MOTION -> settings.motion();
            case HEALTH -> settings.health();
            case TAMPER -> Duration.ZERO;
        };
    }

    private Duration leastTime(EventKind kind) {
        return switch (kind) {
            case AI -> settings.ai();
            case MOTION -> settings.motion();
            case TAMPER -> settings.tamper();
            case RULE, CORRELATED, HEALTH -> Duration.ZERO;
        };
    }

    private static String episodeKey(CameraEvent event) {
        CameraEvent.Details details = event.details();
        String subject = switch (event.kind()) {
            case AI -> details.label();
            case RULE, CORRELATED -> details.rule();
            case MOTION -> details.zone();
            case TAMPER, HEALTH -> "";
        };
        if (subject == null) {
            subject = "";
        } else if (subject.length() > MAX_SUBJECT_LENGTH) {
            subject = subject.substring(0, MAX_SUBJECT_LENGTH);
        }
        return cameraKey(event.camera()) + "|" + event.kind() + "|episode|" + subject;
    }

    private static String cameraKey(CameraRef camera) {
        return camera.groupId() + "/" + camera.nodeId() + "/" + camera.firmwareId();
    }

    private State state(String key) {
        long now = clock.getAsLong();
        State state = states.computeIfAbsent(key, ignored -> new State());
        state.lastUse = now;
        Iterator<State> eldest = states.values().iterator();
        while (eldest.hasNext()) {
            State candidate = eldest.next();
            if (candidate == state || (states.size() <= maxKeys && now - candidate.lastUse < idle)) {
                break;
            }
            eldest.remove();
        }
        return state;
    }

    synchronized int size() {
        return states.size();
    }
}
