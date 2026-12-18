package com.iotmining.services.notification.push.support;

import com.iotmining.services.notification.push.application.EventParser;
import com.iotmining.services.notification.push.application.EventParser.MalformedEventException;
import com.iotmining.services.notification.push.domain.CameraEvent;
import com.iotmining.services.notification.push.domain.EventKind;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.stream.Collectors;

/** MQTT messages as a camera sends them. */
public final class CameraMessages {

    public static final String GROUP = "plant-7";
    public static final String NODE = "node-3";
    public static final String CAMERA = "cam-01";

    /** A time after 2025-01-01, when a camera clock counts as set. */
    public static final long TIME = 1_790_000_000_000L;

    public static final String TAMPER = """
            {"kind":"occlusion","active":true,"value":2.1,"threshold":1.5,"snapshot":"/data/snap/1.jpg"}""";
    public static final String AI = """
            {"label":"person","confidence":0.92,"bbox":[0.1,0.2,0.3,0.4],"frame_id":77}""";
    public static final String MOTION = """
            {"zone":"gate","active":true}""";
    public static final String RULE = """
            {"rule":"fence","mode":"line_cross","class":"person","confidence":0.88}""";
    public static final String CORRELATED = """
            {"rule":"press stopped","source_id":"plc/9","machine_payload":{"rpm":1480,"recipe":"secret-mix"}}""";
    public static final String HEALTH = """
            {"throttled":true,"soc_temp_c":84.2}""";

    private CameraMessages() {
    }

    /** A complete payload of the kind. */
    public static String payload(EventKind kind) {
        return switch (kind) {
            case TAMPER -> TAMPER;
            case AI -> AI;
            case MOTION -> MOTION;
            case RULE -> RULE;
            case CORRELATED -> CORRELATED;
            case HEALTH -> HEALTH;
        };
    }

    public static String topic(EventKind kind) {
        return topic(CAMERA, kind);
    }

    public static String topic(String camera, EventKind kind) {
        return "iiotedge/" + GROUP + "/" + NODE + "/camera/" + camera + "/" + kind.topic();
    }

    public static byte[] message(EventKind kind, long timestampMs, long sentAtMs, String... payloads) {
        return message(CAMERA, kind, timestampMs, sentAtMs, payloads);
    }

    public static byte[] message(String camera, EventKind kind, long timestampMs, long sentAtMs, String... payloads) {
        String events = Arrays.stream(payloads).map(payload -> """
                {"timestamp_ms":%d,"source_id":"camera/%s/%s","protocol":"host-app","content_type":"json","payload":%s}"""
                .formatted(timestampMs, camera, kind.topic(), payload)).collect(Collectors.joining(","));
        return """
                {"gde_version":1,"group_id":"%s","node_id":"%s","sent_at_ms":%d,"events":[%s]}"""
                .formatted(GROUP, NODE, sentAtMs, events).getBytes(StandardCharsets.UTF_8);
    }

    /** The parsed form of a message with one event that was sent at once. */
    public static CameraEvent event(EventKind kind, String payload) {
        return event(CAMERA, kind, payload);
    }

    public static CameraEvent event(String camera, EventKind kind, String payload) {
        try {
            return new EventParser().parse(topic(camera, kind), message(camera, kind, TIME, TIME, payload)).getFirst();
        } catch (MalformedEventException e) {
            throw new IllegalArgumentException(e);
        }
    }
}
