package com.iotmining.services.notification.push.domain;

/**
 * One event of a camera, reduced to the fields an alert may show.
 *
 * @param timestampMs when it happened, on the camera's clock; {@code null} if the camera did not say
 * @param sentAtMs    when it was sent, on the same clock; {@code null} if the camera did not say
 * @param eventId     stable across resends of the same event
 */
public record CameraEvent(EventKind kind, CameraRef camera, Long timestampMs, Long sentAtMs, String eventId,
                          Details details) {

    /** How a camera identifies itself: the three variable parts of the topic. */
    public record CameraRef(String groupId, String nodeId, String firmwareId) {
    }

    /** Fields of the payload; each one is {@code null} if it was missing or had another type. */
    public record Details(String tamperKind, Boolean active, Double value, Double threshold, String label,
                          Double confidence, String zone, String rule, String mode, String objectClass,
                          Boolean throttled, Double socTempC) {
    }
}
