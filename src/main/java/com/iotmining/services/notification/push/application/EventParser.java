package com.iotmining.services.notification.push.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.iotmining.services.notification.push.domain.CameraEvent;
import com.iotmining.services.notification.push.domain.CameraEvent.CameraRef;
import com.iotmining.services.notification.push.domain.CameraEvent.Details;
import com.iotmining.services.notification.push.domain.EventKind;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** Reads the events of one MQTT message. Unknown fields are ignored. */
public class EventParser {

    private static final int TOPIC_PARTS = 6;
    private static final int MAX_EVENTS = 100;
    private static final int MAX_ID_LENGTH = 128;

    /** The message cannot be used. */
    public static class MalformedEventException extends Exception {
        private final EventKind kind;

        MalformedEventException(EventKind kind, String reason) {
            super(reason);
            this.kind = kind;
        }

        /** @return the kind if the topic names one, otherwise {@code null} */
        public EventKind kind() {
            return kind;
        }
    }

    public List<CameraEvent> parse(String topic, byte[] payload) throws MalformedEventException {
        String[] parts = topic.split("/", -1);
        EventKind kind = parts.length == TOPIC_PARTS ? EventKind.fromTopic(parts[5]) : null;
        if (kind == null || !"camera".equals(parts[3])) {
            throw new MalformedEventException(kind, "topic");
        }
        CameraRef camera = new CameraRef(parts[1], parts[2], parts[4]);
        for (String id : List.of(camera.groupId(), camera.nodeId(), camera.firmwareId())) {
            if (id.isEmpty() || id.length() > MAX_ID_LENGTH) {
                throw new MalformedEventException(kind, "topic");
            }
        }

        JsonNode message = PushJson.read(payload)
                .filter(JsonNode::isObject)
                .orElseThrow(() -> new MalformedEventException(kind, "not a JSON object"));
        requireSame(kind, message, "group_id", camera.groupId());
        requireSame(kind, message, "node_id", camera.nodeId());
        JsonNode entries = message.path("events");
        if (!entries.isArray()) {
            throw new MalformedEventException(kind, "events");
        }

        String sourceId = "camera/" + camera.firmwareId() + "/" + kind.topic();
        Long sentAtMs = integer(message, "sent_at_ms");
        List<CameraEvent> events = new ArrayList<>();
        for (JsonNode entry : entries) {
            if (events.size() == MAX_EVENTS) {
                break;
            }
            requireSame(kind, entry, "source_id", sourceId);
            JsonNode body = entry.path("payload");
            if (!body.isObject()) {
                throw new MalformedEventException(kind, "payload");
            }
            Long timestampMs = integer(entry, "timestamp_ms");
            events.add(new CameraEvent(kind, camera, timestampMs, sentAtMs,
                    eventId(sourceId, timestampMs == null ? sentAtMs : timestampMs, body), details(body)));
        }
        return events;
    }

    private static Details details(JsonNode body) {
        return new Details(text(body, "kind"), bool(body, "active"), number(body, "value"), number(body, "threshold"),
                text(body, "label"), number(body, "confidence"), text(body, "zone"), text(body, "rule"),
                text(body, "mode"), text(body, "class"), bool(body, "throttled"), number(body, "soc_temp_c"));
    }

    /** The send time is part of the id only if the event has no time of its own. */
    private static String eventId(String sourceId, Long timeMs, JsonNode body) {
        String identity = sourceId + "\n" + (timeMs == null ? "" : timeMs) + "\n" + PushJson.canonical(body);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static void requireSame(EventKind kind, JsonNode node, String field, String expected)
            throws MalformedEventException {
        JsonNode value = node.path(field);
        if (!value.isMissingNode() && !value.isNull() && !expected.equals(value.asText())) {
            throw new MalformedEventException(kind, field);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() ? value.textValue() : null;
    }

    private static Boolean bool(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isBoolean() ? value.booleanValue() : null;
    }

    private static Double number(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isNumber() && Double.isFinite(value.doubleValue()) ? value.doubleValue() : null;
    }

    private static Long integer(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isNumber() && value.canConvertToLong() ? value.longValue() : null;
    }
}
