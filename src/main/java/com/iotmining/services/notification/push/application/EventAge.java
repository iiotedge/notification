package com.iotmining.services.notification.push.application;

import com.iotmining.services.notification.push.domain.CameraEvent;
import com.iotmining.services.notification.push.domain.EventKind;

import java.time.Duration;
import java.time.Instant;

/**
 * Decides how old an event is. The age is the difference of two times of the same camera clock, so a clock that is
 * wrong by a constant does not matter.
 */
public class EventAge {

    /** A camera reports times before this day while its clock is not set. */
    private static final long CLOCK_SET_MS = Instant.parse("2025-01-01T00:00:00Z").toEpochMilli();

    private final Duration maxAge;
    private final Duration tamperMaxAge;

    public EventAge(Duration maxAge, Duration tamperMaxAge) {
        this.maxAge = maxAge;
        this.tamperMaxAge = tamperMaxAge;
    }

    /**
     * @param stale whether the event is too old for an alert
     * @param late  age of an event that is reported although the camera was offline, otherwise {@code null}
     */
    public record Verdict(boolean stale, Duration late) {
        private static final Verdict FRESH = new Verdict(false, null);
        private static final Verdict STALE = new Verdict(true, null);
    }

    public Verdict of(CameraEvent event) {
        boolean tamper = event.kind() == EventKind.TAMPER;
        if (event.timestampMs() != null && event.timestampMs() < CLOCK_SET_MS) {
            return tamper ? Verdict.FRESH : Verdict.STALE;
        }
        if (event.timestampMs() == null || event.sentAtMs() == null) {
            return Verdict.FRESH;
        }
        Duration age = Duration.ofMillis(event.sentAtMs() - event.timestampMs());
        if (age.compareTo(maxAge) <= 0) {
            return Verdict.FRESH;
        }
        return tamper && age.compareTo(tamperMaxAge) <= 0 ? new Verdict(false, age) : Verdict.STALE;
    }
}
