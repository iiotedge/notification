package com.iotmining.services.notification.push.application;

import com.iotmining.services.notification.push.application.InvalidRequestException.Violation;
import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.domain.PushPreferences;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

class PreferencesCodecTest {

    private static final String CAMERA = "0b9f6f0e-3a51-4c8e-9d6b-2f1f5f0f7a11";

    private static PushPreferences parse(String json) {
        return PreferencesCodec.parse(PushJson.read(json.getBytes(StandardCharsets.UTF_8)).orElseThrow());
    }

    @Test
    void theDefaults() {
        assertThat(PreferencesCodec.write(PushPreferences.DEFAULTS).toString()).isEqualTo("""
                {"enabled":true,"kinds":{"tamper":true,"ai":true,"motion":false,"correlated":true,"rule":true,\
                "health":false},"cameras":null,"quietHours":null}""");
        assertThat(parse("{\"enabled\":true}")).isEqualTo(PushPreferences.DEFAULTS);
    }

    @Test
    void aDocumentSurvivesWritingAndReading() {
        String document = """
                {"enabled":true,"kinds":{"tamper":false,"ai":true,"motion":true,"correlated":true,"rule":true,\
                "health":false},"cameras":{"%s":false},"quietHours":{"start":"22:00","end":"07:00",\
                "tz":"Asia/Kolkata","allowCritical":false}}""".formatted(CAMERA);
        PushPreferences preferences = parse(document);

        assertThat(PreferencesCodec.write(preferences).toString()).isEqualTo(document);
        assertThat(parse(PreferencesCodec.write(preferences).toString())).isEqualTo(preferences);
    }

    @Test
    void aMissingKindKeepsItsDefaultAndUnknownFieldsAreIgnored() {
        PushPreferences preferences = parse("""
                {"enabled":true,"kinds":{"motion":true,"smoke":true},"theme":"dark"}""");
        assertThat(preferences.kinds()).containsEntry(EventKind.MOTION, true).containsEntry(EventKind.AI, true)
                .containsEntry(EventKind.HEALTH, false).hasSize(6);
    }

    @Test
    void cameraIdsAreReadInAnyCaseAndKeptInLowerCase() {
        assertThat(parse("{\"enabled\":true,\"cameras\":{\"" + CAMERA.toUpperCase() + "\":false}}").cameras())
                .containsExactly(entry(UUID.fromString(CAMERA), false));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "/enabled          | {}",
            "/cameras          | {\"enabled\":true,\"cameras\":{\"cam-01\":false}}",
            "/cameras          | {\"enabled\":true,\"cameras\":{\"1-1-1-1-1\":false}}",
            "/quietHours/start | {\"enabled\":true,\"quietHours\":{\"start\":\"24:00\",\"end\":\"07:00\",\"tz\":\"UTC\"}}",
            "/quietHours/end   | {\"enabled\":true,\"quietHours\":{\"start\":\"22:00\",\"tz\":\"UTC\"}}",
            "/quietHours/end   | {\"enabled\":true,\"quietHours\":{\"start\":\"22:00\",\"end\":\"22:00\",\"tz\":\"UTC\"}}",
            "/quietHours/tz    | {\"enabled\":true,\"quietHours\":{\"start\":\"22:00\",\"end\":\"07:00\"}}",
            "/quietHours/tz    | {\"enabled\":true,\"quietHours\":{\"start\":\"22:00\",\"end\":\"07:00\",\"tz\":\"IST5\"}}"})
    void namesTheInvalidField(String pointer, String body) {
        assertThatThrownBy(() -> parse(body)).isInstanceOfSatisfying(InvalidRequestException.class, e -> {
            assertThat(e.malformed()).isFalse();
            assertThat(e.violations()).extracting(Violation::pointer).containsExactly(pointer);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "{\"enabled\":\"yes\"}", "{\"enabled\":true,\"kinds\":[]}",
            "{\"enabled\":true,\"kinds\":{\"ai\":1}}", "{\"enabled\":true,\"cameras\":{\"x\":\"off\"}}",
            "{\"enabled\":true,\"quietHours\":\"night\"}"})
    void refusesAnotherShape(String body) {
        assertThatThrownBy(() -> parse(body)).isInstanceOfSatisfying(InvalidRequestException.class,
                e -> assertThat(e.malformed()).isTrue());
    }

    @Test
    void atMostFiveHundredCameras() {
        assertThat(parse(cameras(500)).cameras()).hasSize(500);
        assertThatThrownBy(() -> parse(cameras(501))).isInstanceOf(InvalidRequestException.class);
    }

    private static String cameras(int count) {
        return "{\"enabled\":true,\"cameras\":{" + IntStream.range(0, count)
                .mapToObj(i -> "\"" + UUID.randomUUID() + "\":false").collect(Collectors.joining(",")) + "}}";
    }
}
