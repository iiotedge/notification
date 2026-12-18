package com.iotmining.services.notification.push.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

class QuietHoursTest {

    private static final ZoneId KOLKATA = ZoneId.of("Asia/Kolkata");
    private static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");

    private static QuietHours quiet(String start, String end, ZoneId zone, boolean allowCritical) {
        return new QuietHours(LocalTime.parse(start), LocalTime.parse(end), zone, allowCritical);
    }

    private static Instant at(String time, ZoneId zone) {
        return LocalDateTime.parse("2026-06-10T" + time).atZone(zone).toInstant();
    }

    @ParameterizedTest
    @CsvSource({"12:59:59,false", "13:00,true", "14:59:59,true", "15:00,false"})
    void withinOneDay(String time, boolean suppressed) {
        assertThat(quiet("13:00", "15:00", KOLKATA, true).suppresses(at(time, KOLKATA), Severity.HIGH))
                .isEqualTo(suppressed);
    }

    @ParameterizedTest
    @CsvSource({"21:59:59,false", "22:00,true", "23:59:59,true", "00:00,true", "06:59:59,true", "07:00,false",
            "12:00,false"})
    void acrossMidnight(String time, boolean suppressed) {
        assertThat(quiet("22:00", "07:00", KOLKATA, true).suppresses(at(time, KOLKATA), Severity.HIGH))
                .isEqualTo(suppressed);
    }

    @Test
    void usesTheZoneOfTheUser() {
        Instant noonInKolkata = at("12:00", KOLKATA);
        assertThat(quiet("08:00", "09:00", BERLIN, true).suppresses(noonInKolkata, Severity.HIGH)).isTrue();
        assertThat(quiet("08:00", "09:00", KOLKATA, true).suppresses(noonInKolkata, Severity.HIGH)).isFalse();
    }

    /** Clocks go from 02:00 to 03:00 on 29 March 2026 and from 03:00 back to 02:00 on 25 October 2026. */
    @ParameterizedTest
    @CsvSource({
            "2026-03-28T20:59:59Z,false", "2026-03-28T21:00:00Z,true", "2026-03-29T04:59:59Z,true",
            "2026-03-29T05:00:00Z,false",
            "2026-10-24T19:59:59Z,false", "2026-10-24T20:00:00Z,true", "2026-10-25T05:59:59Z,true",
            "2026-10-25T06:00:00Z,false"})
    void followsDaylightSavingTime(Instant time, boolean suppressed) {
        assertThat(quiet("22:00", "07:00", BERLIN, true).suppresses(time, Severity.HIGH)).isEqualTo(suppressed);
    }

    @ParameterizedTest
    @EnumSource(Severity.class)
    void criticalAlertsPassIfAllowed(Severity severity) {
        Instant night = at("23:00", KOLKATA);
        assertThat(quiet("22:00", "07:00", KOLKATA, true).suppresses(night, severity))
                .isEqualTo(severity != Severity.CRITICAL);
        assertThat(quiet("22:00", "07:00", KOLKATA, false).suppresses(night, severity)).isTrue();
    }
}
