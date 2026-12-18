package com.iotmining.services.notification.push.domain;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;

/** A daily quiet period in the user's wall-clock time. The start is included, the end is not. */
public record QuietHours(LocalTime start, LocalTime end, ZoneId zone, boolean allowCritical) {

    public boolean suppresses(Instant at, Severity severity) {
        return contains(at) && !(severity == Severity.CRITICAL && allowCritical);
    }

    private boolean contains(Instant at) {
        LocalTime time = at.atZone(zone).toLocalTime();
        if (start.isBefore(end)) {
            return !time.isBefore(start) && time.isBefore(end);
        }
        return !time.isBefore(start) || time.isBefore(end);
    }
}
