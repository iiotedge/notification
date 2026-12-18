package com.iotmining.services.notification.push.application;

import com.iotmining.services.notification.push.domain.Camera;
import com.iotmining.services.notification.push.domain.CameraEvent;
import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.domain.PushMessage;
import com.iotmining.services.notification.push.support.CameraMessages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

class MessageFormatterTest {

    private static final UUID DEVICE = UUID.fromString("0b9f6f0e-3a51-4c8e-9d6b-2f1f5f0f7a11");
    private static final UUID TENANT = UUID.randomUUID();
    private static final Instant RECEIVED = Instant.parse("2026-12-17T08:35:20Z");

    private static PushMessage format(CameraEvent event, String cameraName, Instant lateSince) {
        return new MessageFormatter().format(event, new Camera(DEVICE, TENANT, cameraName, Set.of()), lateSince,
                RECEIVED);
    }

    private static String text(EventKind kind, String payload) {
        return format(CameraMessages.event(kind, payload), "Gate 2", null).body(null);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "TAMPER     | {\"active\":true,\"kind\":\"occlusion\",\"value\":2.1,\"threshold\":1.5} | Tamper: occlusion · value 2.1 / threshold 1.5",
            "TAMPER     | {\"active\":true,\"kind\":\"scene_change\",\"value\":0.12345}            | Tamper: scene change · value 0.12",
            "TAMPER     | {\"active\":true,\"kind\":\"freeze\",\"threshold\":30}                    | Tamper: freeze · threshold 30",
            "TAMPER     | {\"active\":true}                                                        | Tamper detected",
            "AI         | {\"label\":\"person\",\"confidence\":0.92}                               | Person detected · confidence 92 %",
            "AI         | {\"label\":\"person\",\"confidence\":92.4}                               | Person detected · confidence 92 %",
            "AI         | {\"label\":\"person\",\"confidence\":1}                                  | Person detected · confidence 100 %",
            "AI         | {\"label\":\"élan\"}                                                     | Élan detected",
            "AI         | {\"confidence\":-1}                                                      | Object detected",
            "MOTION     | {\"zone\":\"gate\"}                                                      | Motion detected · zone gate",
            "MOTION     | {\"zone\":\"frame\"}                                                     | Motion detected",
            "MOTION     | {}                                                                       | Motion detected",
            "RULE       | {\"rule\":\"fence\",\"mode\":\"presence\",\"class\":\"person\",\"confidence\":0.88} | Rule: fence · person present · confidence 88 %",
            "RULE       | {\"rule\":\"fence\",\"mode\":\"line_cross\",\"class\":\"car\"}           | Rule: fence · car crossed the line",
            "RULE       | {\"rule\":\"fence\",\"mode\":\"loiter\"}                                 | Rule: fence · loitering",
            "RULE       | {\"rule\":\"fence\",\"mode\":\"other\",\"class\":\"car\"}                | Rule: fence · car",
            "RULE       | {}                                                                       | Rule triggered",
            "CORRELATED | {\"rule\":\"press stopped\"}                                             | Correlated event: press stopped",
            "CORRELATED | {}                                                                       | Correlated event",
            "HEALTH     | {\"throttled\":true,\"soc_temp_c\":84.2}                                 | Camera throttled · 84 °C",
            "HEALTH     | {\"throttled\":true,\"soc_temp_c\":null}                                 | Camera throttled"})
    void writesTheTextOfEveryKind(EventKind kind, String payload, String expected) {
        assertThat(text(kind, payload)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"see example.com", "http://example.com", "a/b", "two\\nlines", "<b>", " ", "",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void leavesOutTextThatIsNotPlainWords(String words) {
        assertThat(text(EventKind.AI, "{\"label\":\"" + words + "\"}")).isEqualTo("Object detected");
        assertThat(text(EventKind.MOTION, "{\"zone\":\"" + words + "\"}")).isEqualTo("Motion detected");
        assertThat(text(EventKind.CORRELATED, "{\"rule\":\"" + words + "\"}")).isEqualTo("Correlated event");
        assertThat(text(EventKind.TAMPER, "{\"active\":true,\"kind\":\"" + words + "\"}")).isEqualTo("Tamper detected");
        assertThat(text(EventKind.RULE, "{\"rule\":\"" + words + "\",\"class\":\"" + words + "\"}"))
                .isEqualTo("Rule triggered");
    }

    @Test
    void extremeNumbersStayShort() {
        assertThat(text(EventKind.TAMPER, "{\"active\":true,\"value\":1e300,\"threshold\":1e-300}"))
                .isEqualTo("Tamper detected · value 1E+300 / threshold 0");
    }

    @Test
    void theTitleIsTheCameraNameOrItsFirmwareId() {
        CameraEvent event = CameraMessages.event(EventKind.AI, CameraMessages.AI);
        assertThat(format(event, "Gate 2", null).title()).isEqualTo("Gate 2");
        assertThat(format(event, " ", null).title()).isEqualTo(CameraMessages.CAMERA);
        assertThat(format(event, null, null).title()).isEqualTo(CameraMessages.CAMERA);
        assertThat(format(event, "Gate\n2", null).title()).isEqualTo("Gate 2");
        assertThat(format(event, "😀".repeat(150), null).title()).isEqualTo("😀".repeat(100));
    }

    @Test
    void aLateAlertEndsWithTheLocalTimeOfTheEvent() {
        Instant time = Instant.parse("2026-12-17T08:35:00Z");
        PushMessage message = format(CameraMessages.event(EventKind.TAMPER, "{\"active\":true,\"kind\":\"freeze\"}"),
                "Gate 2", time);

        assertThat(message.late()).isTrue();
        assertThat(message.body("Asia/Kolkata")).isEqualTo("Tamper: freeze · at 14:05");
        assertThat(message.body(null)).isEqualTo("Tamper: freeze · at 08:35 UTC");
    }

    @ParameterizedTest
    @CsvSource({"TAMPER, PT1H", "AI, PT10M", "CORRELATED, PT10M", "RULE, PT10M", "MOTION, PT5M", "HEALTH, PT5M"})
    void anAlertExpiresATimeToLiveAfterItWasReceived(EventKind kind, Duration timeToLive) {
        PushMessage message = format(CameraMessages.event(kind, CameraMessages.payload(kind)), "Gate 2", null);

        assertThat(message.receivedAt()).isEqualTo(RECEIVED);
        assertThat(message.expiresAt()).isEqualTo(RECEIVED.plus(timeToLive));
        assertThat(message.asLate().lateSince()).isEqualTo(RECEIVED);
        assertThat(message.asLate().expiresAt()).isEqualTo(message.expiresAt());
        assertThat(message.withSnapshotUrl("https://example.com/i.jpg").receivedAt()).isEqualTo(RECEIVED);
    }

    @Test
    void theDataHoldsStringsForTheApp() {
        CameraEvent event = CameraMessages.event(EventKind.TAMPER, CameraMessages.TAMPER);
        PushMessage message = format(event, "Gate 2", null);

        assertThat(message.data()).containsExactly(
                entry("v", "1"),
                entry("kind", "tamper_event"),
                entry("deviceId", DEVICE.toString()),
                entry("cameraName", "Gate 2"),
                entry("severity", "critical"),
                entry("eventId", event.eventId()),
                entry("timestampMs", Long.toString(CameraMessages.TIME)),
                entry("link", "iiotedge://liveplay/" + DEVICE + "?event=" + event.eventId()));
        assertThat(message.collapseId()).isEqualTo(DEVICE + ":tamper_event");
        assertThat(message.withSnapshotUrl("https://example.com/i.jpg").data())
                .containsEntry("snapshotUrl", "https://example.com/i.jpg");
    }

    @Test
    void machineDataAndCameraPathsAreNeverPartOfAnAlert() {
        for (EventKind kind : EventKind.values()) {
            PushMessage message = format(CameraMessages.event(kind, CameraMessages.payload(kind)), "Gate 2", null);
            assertThat(message.toString()).doesNotContain("recipe", "secret-mix", "1480", "plc/9", "/data/snap",
                    "bbox", "frame_id");
            assertThat(message.collapseId().length()).isLessThanOrEqualTo(64);
        }
    }
}
