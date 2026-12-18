package com.iotmining.services.notification.push.domain;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * The content of an alert, the same for every phone except for the time zone of a late alert.
 *
 * @param lateSince   when the event happened, if the alert is late; otherwise {@code null}
 * @param timestampMs the camera's own timestamp, or {@code null}
 * @param snapshotUrl an image of the event, or {@code null}
 * @param receivedAt  when the event arrived; the alert expires a time to live later
 */
public record PushMessage(EventKind kind, UUID deviceId, UUID tenantId, String title, String text, Instant lateSince,
                          String eventId, Long timestampMs, String snapshotUrl, Instant receivedAt) {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);

    public Severity severity() {
        return kind.severity();
    }

    public boolean late() {
        return lateSince != null;
    }

    /** After this instant the alert is of no use: no attempt starts later, and providers drop it. */
    public Instant expiresAt() {
        return receivedAt.plus(severity().timeToLive());
    }

    /** The same alert in the late form, which shows when the event arrived; a late alert stays as it is. */
    public PushMessage asLate() {
        return late() ? this
                : new PushMessage(kind, deviceId, tenantId, title, text, receivedAt, eventId, timestampMs, snapshotUrl,
                receivedAt);
    }

    /** The text of the alert; a late one ends with the time of the event in the phone's zone. */
    public String body(String timezone) {
        if (lateSince == null) {
            return text;
        }
        String time = TIME.format(lateSince.atZone(ZoneId.of(timezone == null ? "UTC" : timezone)));
        return text + " · at " + time + (timezone == null ? " UTC" : "");
    }

    public String link() {
        return "iiotedge://liveplay/" + deviceId + "?event=" + eventId;
    }

    /** A newer alert with the same id replaces the older one on the phone. */
    public String collapseId() {
        return deviceId + ":" + kind.topic();
    }

    /** The values the app reads, all of them strings. */
    public Map<String, String> data() {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("v", "1");
        data.put("kind", kind.topic());
        data.put("deviceId", deviceId.toString());
        data.put("cameraName", title);
        data.put("severity", severity().value());
        data.put("eventId", eventId);
        if (timestampMs != null) {
            data.put("timestampMs", timestampMs.toString());
        }
        data.put("link", link());
        if (snapshotUrl != null) {
            data.put("snapshotUrl", snapshotUrl);
        }
        return data;
    }

    public PushMessage withSnapshotUrl(String url) {
        return new PushMessage(kind, deviceId, tenantId, title, text, lateSince, eventId, timestampMs, url, receivedAt);
    }
}
