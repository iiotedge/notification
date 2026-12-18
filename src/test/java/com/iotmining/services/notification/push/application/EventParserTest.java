package com.iotmining.services.notification.push.application;

import com.iotmining.services.notification.push.application.EventParser.MalformedEventException;
import com.iotmining.services.notification.push.domain.CameraEvent;
import com.iotmining.services.notification.push.domain.CameraEvent.CameraRef;
import com.iotmining.services.notification.push.domain.CameraEvent.Details;
import com.iotmining.services.notification.push.domain.EventKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;

import static com.iotmining.services.notification.push.support.CameraMessages.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EventParserTest {

    private final EventParser parser = new EventParser();

    @ParameterizedTest
    @EnumSource(EventKind.class)
    void readsEveryKind(EventKind kind) throws Exception {
        List<CameraEvent> events = parser.parse(topic(kind), message(kind, TIME, TIME + 40, payload(kind)));

        assertThat(events).hasSize(1);
        CameraEvent event = events.getFirst();
        assertThat(event.kind()).isEqualTo(kind);
        assertThat(event.camera()).isEqualTo(new CameraRef(GROUP, NODE, CAMERA));
        assertThat(event.timestampMs()).isEqualTo(TIME);
        assertThat(event.sentAtMs()).isEqualTo(TIME + 40);
        assertThat(event.eventId()).matches("[0-9a-f]{32}");
        assertThat(event.details()).isEqualTo(switch (kind) {
            case TAMPER -> new Details("occlusion", true, 2.1, 1.5, null, null, null, null, null, null, null, null);
            case AI -> new Details(null, null, null, null, "person", 0.92, null, null, null, null, null, null);
            case MOTION -> new Details(null, true, null, null, null, null, "gate", null, null, null, null, null);
            case RULE -> new Details(null, null, null, null, null, 0.88, null, "fence", "line_cross", "person", null,
                    null);
            case CORRELATED -> new Details(null, null, null, null, null, null, null, "press stopped", null, null, null,
                    null);
            case HEALTH -> new Details(null, null, null, null, null, null, null, null, null, null, true, 84.2);
        });
    }

    @Test
    void missingOrMistypedFieldsAreAbsent() throws Exception {
        CameraEvent event = parser.parse(topic(EventKind.HEALTH), """
                {"events":[{"extra":1,"payload":{"throttled":"yes","soc_temp_c":null,"new_field":{"a":[1]}}}]}"""
                .getBytes(StandardCharsets.UTF_8)).getFirst();

        assertThat(event.timestampMs()).isNull();
        assertThat(event.sentAtMs()).isNull();
        assertThat(event.details())
                .isEqualTo(new Details(null, null, null, null, null, null, null, null, null, null, null, null));
    }

    @Test
    void readsAllEventsUpToTheLimit() throws Exception {
        assertThat(parser.parse(topic(EventKind.AI),
                message(EventKind.AI, TIME, TIME, "{\"label\":\"person\"}", "{\"label\":\"car\"}")))
                .extracting(event -> event.details().label()).containsExactly("person", "car");

        String[] many = Collections.nCopies(150, AI).toArray(String[]::new);
        assertThat(parser.parse(topic(EventKind.AI), message(EventKind.AI, TIME, TIME, many))).hasSize(100);
        assertThat(parser.parse(topic(EventKind.AI), message(EventKind.AI, TIME, TIME))).isEmpty();
    }

    @Test
    void aResendKeepsItsEventId() throws Exception {
        String first = id(message(EventKind.TAMPER, TIME, TIME, "{\"kind\":\"freeze\",\"active\":true,\"value\":2}"));

        assertThat(id(message(EventKind.TAMPER, TIME, TIME + 90_000,
                "{ \"value\":2, \"active\":true, \"kind\":\"freeze\" }"))).isEqualTo(first);
        assertThat(id(message(EventKind.TAMPER, TIME + 1, TIME, "{\"kind\":\"freeze\",\"active\":true,\"value\":2}")))
                .isNotEqualTo(first);
        assertThat(id(message(EventKind.TAMPER, TIME, TIME, "{\"kind\":\"freeze\",\"active\":true,\"value\":3}")))
                .isNotEqualTo(first);

        byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                ("camera/" + CAMERA + "/tamper_event\n" + TIME + "\n{\"active\":true,\"kind\":\"freeze\",\"value\":2}")
                        .getBytes(StandardCharsets.UTF_8));
        assertThat(first).isEqualTo(HexFormat.of().formatHex(digest).substring(0, 32));
    }

    private String id(byte[] message) throws MalformedEventException {
        return parser.parse(topic(EventKind.TAMPER), message).getFirst().eventId();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "iiotedge/plant-7/node-3/camera/cam-01",
            "iiotedge/plant-7/node-3/camera/cam-01/ai_event/extra",
            "iiotedge/plant-7/node-3/camera/cam-01/unknown_event",
            "iiotedge/plant-7/node-3/sensor/cam-01/ai_event",
            "iiotedge/plant-7/node-3/camera//ai_event"})
    void refusesOtherTopics(String topic) {
        assertThatThrownBy(() -> parser.parse(topic, message(EventKind.AI, TIME, TIME, AI)))
                .isInstanceOf(MalformedEventException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"group_id\":\"other\",\"events\":[]}",
            "{\"node_id\":\"other\",\"events\":[]}",
            "{\"events\":[{\"source_id\":\"camera/other/ai_event\",\"payload\":{}}]}",
            "{\"events\":[{\"source_id\":\"camera/cam-01/tamper_event\",\"payload\":{}}]}",
            "{\"events\":[{\"payload\":\"text\"}]}",
            "{\"events\":[{}]}",
            "{\"events\":{}}",
            "{}",
            "[]",
            "null",
            "",
            "{\"events\":[",
            "{\"events\":[]} trailing"})
    void refusesMessagesThatDoNotFitTheTopicOrTheFormat(String payload) {
        assertThatThrownBy(() -> parser.parse(topic(EventKind.AI), payload.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOfSatisfying(MalformedEventException.class,
                        e -> assertThat(e.kind()).isEqualTo(EventKind.AI));
    }

    @Test
    void survivesExtremeValues() throws Exception {
        String nested = "[".repeat(5_000) + "]".repeat(5_000);
        assertThatThrownBy(() -> parser.parse(topic(EventKind.AI), message(EventKind.AI, TIME, TIME,
                "{\"x\":" + nested + "}"))).isInstanceOf(MalformedEventException.class);

        CameraEvent event = parser.parse(topic(EventKind.TAMPER), message(EventKind.TAMPER, TIME, TIME,
                "{\"active\":true,\"value\":1e999,\"threshold\":123456789012345678901234567890}")).getFirst();
        assertThat(event.details().value()).isNull();
        assertThat(event.details().threshold()).isEqualTo(1.2345678901234568e29);

        CameraEvent time = parser.parse(topic(EventKind.TAMPER), """
                {"events":[{"timestamp_ms":99999999999999999999,"payload":{}}]}""".getBytes(StandardCharsets.UTF_8))
                .getFirst();
        assertThat(time.timestampMs()).isNull();
    }
}
