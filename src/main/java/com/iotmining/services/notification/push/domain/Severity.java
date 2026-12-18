package com.iotmining.services.notification.push.domain;

import java.time.Duration;

/** Urgency of an alert, with how long it stays useful. */
public enum Severity {
    CRITICAL("critical", true, Duration.ofHours(1)),
    HIGH("high", true, Duration.ofMinutes(10)),
    DEFAULT("default", false, Duration.ofMinutes(5)),
    LOW("low", false, Duration.ofMinutes(5));

    private final String value;
    private final boolean urgent;
    private final Duration timeToLive;

    Severity(String value, boolean urgent, Duration timeToLive) {
        this.value = value;
        this.urgent = urgent;
        this.timeToLive = timeToLive;
    }

    public String value() {
        return value;
    }

    /** Critical and high: shown at once, and retried when the provider did not take them. */
    public boolean urgent() {
        return urgent;
    }

    /** How long the alert stays useful after it was received: the provider keeps it that long for an offline phone. */
    public Duration timeToLive() {
        return timeToLive;
    }
}
