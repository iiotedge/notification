package com.iotmining.services.notification.push.application;

import com.iotmining.services.notification.push.PushProperties;
import com.iotmining.services.notification.push.application.SourceGate.Decision;
import com.iotmining.services.notification.push.domain.CameraEvent;
import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.support.CameraMessages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static com.iotmining.services.notification.push.application.SourceGate.Decision.ALERT;
import static com.iotmining.services.notification.push.application.SourceGate.Decision.CAP;
import static com.iotmining.services.notification.push.application.SourceGate.Decision.GATE;
import static org.assertj.core.api.Assertions.assertThat;

class SourceGateTest {

    private static final PushProperties.Gate SETTINGS = settings(Duration.ofSeconds(10));

    /** Starts near the overflow of a long: only differences of the clock may be used. */
    private long now = Long.MAX_VALUE - Duration.ofMinutes(2).toNanos();

    private SourceGate gate = new SourceGate(SETTINGS, () -> now);

    private static PushProperties.Gate settings(Duration tamper) {
        return new PushProperties.Gate(tamper, Duration.ofSeconds(10), Duration.ofSeconds(10), Duration.ofSeconds(10),
                Duration.ofSeconds(30), Duration.ofMinutes(10), Duration.ofMinutes(10), 10);
    }

    private void advance(Duration time) {
        now += time.toNanos();
    }

    private void advanceSeconds(long seconds) {
        advance(Duration.ofSeconds(seconds));
    }

    /** @return the decision, or {@code null} if the event is not an alert by itself */
    private Decision pass(CameraEvent event) {
        return gate.observe(event) ? gate.check(event, false) : null;
    }

    private static CameraEvent ai(String label) {
        return CameraMessages.event(EventKind.AI, "{\"label\":\"" + label + "\"}");
    }

    private static CameraEvent rule(String rule) {
        return CameraMessages.event(EventKind.RULE, "{\"rule\":\"" + rule + "\"}");
    }

    private static CameraEvent motion(String zone, boolean active) {
        return CameraMessages.event(EventKind.MOTION, "{\"zone\":\"" + zone + "\",\"active\":" + active + "}");
    }

    private static CameraEvent tamper(String kind, boolean active) {
        return CameraMessages.event(EventKind.TAMPER, "{\"kind\":\"" + kind + "\",\"active\":" + active + "}");
    }

    private static CameraEvent health(boolean throttled) {
        return CameraMessages.event(EventKind.HEALTH, "{\"throttled\":" + throttled + "}");
    }

    @ParameterizedTest
    @EnumSource(value = EventKind.class, names = {"AI", "RULE", "CORRELATED"})
    void aContinuousStreamAlertsEveryTenMinutes(EventKind kind) {
        CameraEvent event = CameraMessages.event(kind, CameraMessages.payload(kind));
        List<Integer> alertedAt = new ArrayList<>();
        for (int tenth = 0; tenth < 25 * 60 * 10; tenth++) {
            if (pass(event) == ALERT) {
                alertedAt.add(tenth / 10);
            }
            advance(Duration.ofMillis(100));
        }
        assertThat(alertedAt).containsExactly(0, 600, 1200);
    }

    @Test
    void aShortPauseContinuesTheEpisodeAndALongOneEndsIt() {
        assertThat(pass(rule("fence"))).isEqualTo(ALERT);
        advanceSeconds(9);
        assertThat(pass(rule("fence"))).isEqualTo(GATE);
        advanceSeconds(9);
        assertThat(pass(rule("fence"))).isEqualTo(GATE);
        advanceSeconds(11);
        assertThat(pass(rule("fence"))).isEqualTo(ALERT);
    }

    @Test
    void aSecondLabelWaitsForTheLeastTimeAndThenAlerts() {
        assertThat(pass(ai("person"))).isEqualTo(ALERT);
        advanceSeconds(3);
        assertThat(pass(ai("car"))).isEqualTo(GATE);
        advanceSeconds(3);
        assertThat(pass(ai("car"))).isEqualTo(GATE);
        advanceSeconds(4);
        assertThat(pass(ai("car"))).isEqualTo(ALERT);
        advanceSeconds(1);
        assertThat(pass(ai("car"))).isEqualTo(GATE);
        assertThat(pass(ai("person"))).as("11 s after its only event").isEqualTo(GATE);
    }

    @Test
    void differentRulesAndCamerasDoNotDelayEachOther() {
        assertThat(pass(rule("fence"))).isEqualTo(ALERT);
        assertThat(pass(rule("door"))).isEqualTo(ALERT);
        assertThat(pass(CameraMessages.event("cam-02", EventKind.RULE, "{\"rule\":\"fence\"}"))).isEqualTo(ALERT);
        assertThat(pass(ai("person"))).isEqualTo(ALERT);
    }

    @Test
    void theGapOfAMotionCountsFromItsEnd() {
        assertThat(pass(motion("gate", true))).isEqualTo(ALERT);
        advanceSeconds(100);
        assertThat(pass(motion("gate", false))).as("the end is not an alert").isNull();
        advanceSeconds(29);
        assertThat(pass(motion("gate", true))).isEqualTo(GATE);
        advanceSeconds(1);
        assertThat(pass(motion("gate", false))).isNull();
        advanceSeconds(30);
        assertThat(pass(motion("gate", true))).isEqualTo(ALERT);
    }

    @Test
    void aMotionWithoutStateAlerts() {
        assertThat(pass(CameraMessages.event(EventKind.MOTION, "{}"))).isEqualTo(ALERT);
    }

    @Test
    void tampersOfOneCameraWithinTenSecondsAreOneAlert() {
        assertThat(pass(tamper("occlusion", true))).isEqualTo(ALERT);
        assertThat(pass(tamper("blackout", true))).isEqualTo(GATE);
        advanceSeconds(9);
        assertThat(pass(tamper("freeze", true))).isEqualTo(GATE);
        advanceSeconds(1);
        assertThat(pass(tamper("freeze", true))).as("the window does not slide").isEqualTo(ALERT);
        assertThat(pass(tamper("freeze", false))).isNull();
        assertThat(pass(CameraMessages.event(EventKind.TAMPER, "{\"kind\":\"freeze\"}")))
                .as("without a state").isNull();
    }

    @Test
    void lateTampersAreCountedApart() {
        assertThat(gate.check(tamper("occlusion", true), true)).isEqualTo(ALERT);
        assertThat(gate.check(tamper("occlusion", true), false)).isEqualTo(ALERT);
        assertThat(gate.check(tamper("occlusion", true), true)).isEqualTo(GATE);
    }

    @Test
    void aTamperWindowOfZeroLetsEveryTamperThrough() {
        gate = new SourceGate(settings(Duration.ZERO), () -> now);
        assertThat(pass(tamper("occlusion", true))).isEqualTo(ALERT);
        assertThat(pass(tamper("blackout", true))).isEqualTo(ALERT);
    }

    @Test
    void healthAlertsOnlyWhenThrottlingBegins() {
        assertThat(pass(health(true))).as("the first value after a start is only stored").isNull();
        advanceSeconds(60);
        assertThat(pass(health(true))).isNull();
        advanceSeconds(60);
        assertThat(pass(health(false))).isNull();
        advanceSeconds(60);
        assertThat(pass(health(true))).isEqualTo(ALERT);
        advanceSeconds(60);
        assertThat(pass(health(false))).isNull();
        advanceSeconds(60);
        assertThat(pass(health(true))).as("flapping within 10 min").isEqualTo(GATE);
        assertThat(pass(CameraMessages.event(EventKind.HEALTH, "{\"soc_temp_c\":50}"))).isNull();
    }

    @Test
    void atMostTenAlertsPerMinuteApartFromTamper() {
        for (int i = 0; i < 10; i++) {
            assertThat(pass(rule("rule " + i))).isEqualTo(ALERT);
        }
        assertThat(pass(rule("rule 10"))).isEqualTo(CAP);
        assertThat(pass(tamper("occlusion", true))).isEqualTo(ALERT);
        assertThat(pass(CameraMessages.event("cam-02", EventKind.RULE, "{\"rule\":\"x\"}"))).isEqualTo(ALERT);
        advanceSeconds(5);
        assertThat(pass(rule("rule 10"))).isEqualTo(CAP);
        advanceSeconds(55);
        assertThat(pass(rule("rule 10"))).as("the episode is still pending").isEqualTo(ALERT);
    }

    @Test
    void aRestartMayRepeatTheAlertOfARunningEpisode() {
        assertThat(pass(ai("person"))).isEqualTo(ALERT);
        gate = new SourceGate(SETTINGS, () -> now);
        assertThat(pass(ai("person"))).isEqualTo(ALERT);
    }

    @Test
    void theStateIsBounded() {
        gate = new SourceGate(SETTINGS, () -> now, 100);
        for (int i = 0; i < 1_000; i++) {
            pass(CameraMessages.event("cam-" + i, EventKind.AI, "{\"label\":\"label " + i + "\"}"));
        }
        assertThat(gate.size()).isLessThanOrEqualTo(100);

        advance(Duration.ofMinutes(16));
        pass(ai("person"));
        assertThat(gate.size()).as("idle entries are dropped").isLessThan(10);
    }
}
