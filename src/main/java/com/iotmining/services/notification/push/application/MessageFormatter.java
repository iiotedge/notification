package com.iotmining.services.notification.push.application;

import com.iotmining.services.notification.push.domain.Camera;
import com.iotmining.services.notification.push.domain.CameraEvent;
import com.iotmining.services.notification.push.domain.CameraEvent.Details;
import com.iotmining.services.notification.push.domain.PushMessage;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Locale;
import java.util.regex.Pattern;

/** Writes the text of an alert. Words that come from the camera are shown only if they are plain words. */
public class MessageFormatter {

    private static final Pattern PLAIN_WORDS = Pattern.compile("[\\p{L}\\p{N} _-]{1,40}");
    private static final Pattern CONTROL = Pattern.compile("\\p{Cntrl}+");
    private static final int MAX_TITLE_LENGTH = 100;
    private static final String SEPARATOR = " · ";

    /**
     * @param lateSince  when the event happened if the alert is late, otherwise {@code null}
     * @param receivedAt when the event arrived
     */
    public PushMessage format(CameraEvent event, Camera camera, Instant lateSince, Instant receivedAt) {
        return new PushMessage(event.kind(), camera.deviceId(), camera.tenantId(), title(event, camera), text(event),
                lateSince, event.eventId(), event.timestampMs(), null, receivedAt);
    }

    private static String title(CameraEvent event, Camera camera) {
        String name = camera.name() == null ? "" : CONTROL.matcher(camera.name()).replaceAll(" ").strip();
        String title = name.isEmpty() ? event.camera().firmwareId() : name;
        if (title.codePointCount(0, title.length()) <= MAX_TITLE_LENGTH) {
            return title;
        }
        return title.substring(0, title.offsetByCodePoints(0, MAX_TITLE_LENGTH));
    }

    private static String text(CameraEvent event) {
        Details details = event.details();
        return switch (event.kind()) {
            case TAMPER -> tamper(details);
            case AI -> {
                String label = plain(details.label());
                yield (label == null ? "Object" : capitalize(label)) + " detected" + confidence(details.confidence());
            }
            case MOTION -> {
                String zone = plain(details.zone());
                yield "Motion detected" + (zone == null || "frame".equals(zone) ? "" : SEPARATOR + "zone " + zone);
            }
            case RULE -> rule(details);
            case CORRELATED -> {
                String rule = plain(details.rule());
                yield "Correlated event" + (rule == null ? "" : ": " + rule);
            }
            case HEALTH -> "Camera throttled"
                    + (details.socTempC() == null ? "" : SEPARATOR + decimal(details.socTempC(), 0) + " °C");
        };
    }

    private static String tamper(Details details) {
        String kind = plain(details.tamperKind());
        StringBuilder text = new StringBuilder(kind == null ? "Tamper detected" : "Tamper: " + kind.replace('_', ' '));
        if (details.value() != null) {
            text.append(SEPARATOR).append("value ").append(decimal(details.value(), 2));
        }
        if (details.threshold() != null) {
            text.append(details.value() == null ? SEPARATOR : " / ")
                    .append("threshold ").append(decimal(details.threshold(), 2));
        }
        return text.toString();
    }

    private static String rule(Details details) {
        String rule = plain(details.rule());
        String objectClass = plain(details.objectClass());
        String action = details.mode() == null ? null : switch (details.mode()) {
            case "presence" -> "present";
            case "line_cross" -> "crossed the line";
            case "loiter" -> "loitering";
            default -> null;
        };
        StringBuilder text = new StringBuilder(rule == null ? "Rule triggered" : "Rule: " + rule);
        if (objectClass != null || action != null) {
            text.append(SEPARATOR)
                    .append(objectClass == null ? "" : objectClass)
                    .append(objectClass == null || action == null ? "" : " ")
                    .append(action == null ? "" : action);
        }
        return text.append(confidence(details.confidence())).toString();
    }

    /** A value up to 1 is a fraction, above that a percentage. */
    private static String confidence(Double confidence) {
        if (confidence == null || confidence < 0 || confidence > 100) {
            return "";
        }
        double percent = confidence <= 1 ? confidence * 100 : confidence;
        return SEPARATOR + "confidence " + decimal(percent, 0) + " %";
    }

    private static String decimal(double value, int scale) {
        BigDecimal rounded = BigDecimal.valueOf(value).setScale(scale, RoundingMode.HALF_UP).stripTrailingZeros();
        return rounded.precision() - rounded.scale() > 15 ? rounded.toString() : rounded.toPlainString();
    }

    private static String plain(String words) {
        return words != null && PLAIN_WORDS.matcher(words).matches() && !words.isBlank() ? words.strip() : null;
    }

    private static String capitalize(String words) {
        int first = words.offsetByCodePoints(0, 1);
        return words.substring(0, first).toUpperCase(Locale.ROOT) + words.substring(first);
    }
}
