package com.iotmining.services.notification.push.application;

import com.iotmining.services.notification.push.application.EventAge.Verdict;
import com.iotmining.services.notification.push.domain.CameraEvent;
import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.support.CameraMessages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;

import static com.iotmining.services.notification.push.support.CameraMessages.TIME;
import static org.assertj.core.api.Assertions.assertThat;

class EventAgeTest {

    private static final Verdict FRESH = new Verdict(false, null);
    private static final Verdict STALE = new Verdict(true, null);

    private final EventAge age = new EventAge(Duration.ofSeconds(60), Duration.ofHours(12));

    private Verdict verdict(EventKind kind, Long timestampMs, Long sentAtMs) {
        CameraEvent event = CameraMessages.event(kind, CameraMessages.payload(kind));
        return age.of(new CameraEvent(kind, event.camera(), timestampMs, sentAtMs, event.eventId(), event.details()));
    }

    @ParameterizedTest
    @EnumSource(EventKind.class)
    void recentOrUndatedEventsAreFresh(EventKind kind) {
        assertThat(verdict(kind, TIME, TIME)).isEqualTo(FRESH);
        assertThat(verdict(kind, TIME, TIME + 60_000)).isEqualTo(FRESH);
        assertThat(verdict(kind, TIME, TIME - 500_000)).isEqualTo(FRESH);
        assertThat(verdict(kind, null, TIME)).isEqualTo(FRESH);
        assertThat(verdict(kind, TIME, null)).isEqualTo(FRESH);
        assertThat(verdict(kind, null, null)).isEqualTo(FRESH);
    }

    @ParameterizedTest
    @EnumSource(EventKind.class)
    void anEventFromAnOutageIsLateForTamperAndStaleOtherwise(EventKind kind) {
        boolean tamper = kind == EventKind.TAMPER;
        assertThat(verdict(kind, TIME, TIME + 60_001))
                .isEqualTo(tamper ? new Verdict(false, Duration.ofMillis(60_001)) : STALE);
        long twelveHours = Duration.ofHours(12).toMillis();
        assertThat(verdict(kind, TIME, TIME + twelveHours))
                .isEqualTo(tamper ? new Verdict(false, Duration.ofHours(12)) : STALE);
        assertThat(verdict(kind, TIME, TIME + twelveHours + 1)).isEqualTo(STALE);
    }

    @ParameterizedTest
    @EnumSource(EventKind.class)
    void anUnsetClockSendsTamperOnly(EventKind kind) {
        long unset = Instant.parse("2024-12-31T23:59:59Z").toEpochMilli();
        Verdict expected = kind == EventKind.TAMPER ? FRESH : STALE;
        assertThat(verdict(kind, 5_000L, 6_000L)).isEqualTo(expected);
        assertThat(verdict(kind, unset, unset)).isEqualTo(expected);
        assertThat(verdict(kind, unset, TIME)).as("clock set between event and sending").isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(longs = {-3, 3})
    void aWrongCameraClockDoesNotMatter(long hours) {
        long time = Instant.now().plus(Duration.ofHours(hours)).toEpochMilli();
        assertThat(verdict(EventKind.AI, time, time + 1_000)).isEqualTo(FRESH);
        assertThat(verdict(EventKind.AI, time, time + 61_000)).isEqualTo(STALE);
        assertThat(verdict(EventKind.TAMPER, time, time + 300_000))
                .isEqualTo(new Verdict(false, Duration.ofMinutes(5)));
    }

    @Test
    void extremeTimesDoNotFail() {
        assertThat(verdict(EventKind.TAMPER, TIME, Long.MAX_VALUE)).isEqualTo(STALE);
        assertThat(verdict(EventKind.AI, Long.MAX_VALUE, Long.MIN_VALUE)).isNotNull();
    }
}
