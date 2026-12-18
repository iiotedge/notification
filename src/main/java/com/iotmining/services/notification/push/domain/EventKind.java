package com.iotmining.services.notification.push.domain;

/** The camera event topics, with their preference key, severity and Android channel. */
public enum EventKind {
    TAMPER("tamper_event", "tamper", Severity.CRITICAL, "tamper_alerts"),
    AI("ai_event", "ai", Severity.HIGH, "ai_alerts"),
    MOTION("motion_event", "motion", Severity.DEFAULT, "motion_alerts"),
    CORRELATED("correlated_event", "correlated", Severity.HIGH, "correlated_alerts"),
    RULE("rule_event", "rule", Severity.HIGH, "device_events"),
    HEALTH("health", "health", Severity.LOW, "device_events");

    private final String topic;
    private final String preference;
    private final Severity severity;
    private final String channel;

    EventKind(String topic, String preference, Severity severity, String channel) {
        this.topic = topic;
        this.preference = preference;
        this.severity = severity;
        this.channel = channel;
    }

    /** Last part of the MQTT topic, also the {@code kind} of the push payload. */
    public String topic() {
        return topic;
    }

    /** Key in the preferences document. */
    public String preference() {
        return preference;
    }

    public Severity severity() {
        return severity;
    }

    public String channel() {
        return channel;
    }

    /** @return the kind, or {@code null} if the topic part is unknown */
    public static EventKind fromTopic(String topic) {
        for (EventKind kind : values()) {
            if (kind.topic.equals(topic)) {
                return kind;
            }
        }
        return null;
    }
}
