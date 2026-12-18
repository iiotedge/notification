package com.iotmining.services.notification.push.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.domain.PushPreferences;
import com.iotmining.services.notification.push.domain.QuietHours;

import java.time.LocalTime;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/** The JSON form of {@link PushPreferences}, used by the API and in the database. */
public final class PreferencesCodec {

    private static final int MAX_CAMERAS = 500;
    private static final Pattern TIME = Pattern.compile("([01][0-9]|2[0-3]):[0-5][0-9]");
    private static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private PreferencesCodec() {
    }

    /** Parses a UUID in its full form only; {@link UUID#fromString} also accepts shortened groups. */
    public static Optional<UUID> uuid(String text) {
        return text != null && UUID_TEXT.matcher(text).matches()
                ? Optional.of(UUID.fromString(text)) : Optional.empty();
    }

    public static PushPreferences parse(JsonNode body) {
        RequestFields fields = RequestFields.of(body);
        Boolean enabled = fields.bool("enabled");
        if (enabled == null) {
            fields.reject("enabled", "is required");
        }
        Map<EventKind, Boolean> kinds = new EnumMap<>(EventKind.class);
        RequestFields kindFields = fields.object("kinds");
        if (kindFields != null) {
            for (EventKind kind : EventKind.values()) {
                Boolean wanted = kindFields.bool(kind.preference());
                if (wanted != null) {
                    kinds.put(kind, wanted);
                }
            }
        }
        Map<UUID, Boolean> cameras = cameras(fields);
        QuietHours quietHours = quietHours(fields.object("quietHours"));
        fields.throwIfInvalid();
        return new PushPreferences(enabled, kinds, cameras, quietHours);
    }

    private static Map<UUID, Boolean> cameras(RequestFields fields) {
        RequestFields cameraFields = fields.object("cameras");
        if (cameraFields == null) {
            return null;
        }
        if (cameraFields.node().size() > MAX_CAMERAS) {
            fields.reject("cameras", "must have at most " + MAX_CAMERAS + " entries");
            return null;
        }
        Map<UUID, Boolean> cameras = new HashMap<>();
        boolean valid = true;
        for (Map.Entry<String, JsonNode> entry : cameraFields.node().properties()) {
            Optional<UUID> deviceId = uuid(entry.getKey());
            valid &= deviceId.isPresent();
            if (!entry.getValue().isBoolean()) {
                throw InvalidRequestException.malformed("/cameras must map device ids to booleans.");
            }
            deviceId.ifPresent(id -> cameras.put(id, entry.getValue().booleanValue()));
        }
        if (!valid) {
            fields.reject("cameras", "keys must be device ids (UUID)");
        }
        return cameras;
    }

    private static QuietHours quietHours(RequestFields fields) {
        if (fields == null) {
            return null;
        }
        LocalTime start = time(fields, "start");
        LocalTime end = time(fields, "end");
        if (start != null && start.equals(end)) {
            fields.reject("end", "must differ from start");
        }
        String zone = fields.text("tz");
        boolean knownZone = zone != null && Registration.isZone(zone);
        if (!knownZone) {
            fields.reject("tz", "is not a known time zone");
        }
        Boolean allowCritical = fields.bool("allowCritical");
        if (start == null || end == null || !knownZone) {
            return null;
        }
        return new QuietHours(start, end, ZoneId.of(zone), allowCritical == null || allowCritical);
    }

    private static LocalTime time(RequestFields fields, String name) {
        String text = fields.text(name);
        if (text == null || !TIME.matcher(text).matches()) {
            fields.reject(name, "must be a time as HH:mm");
            return null;
        }
        return LocalTime.parse(text);
    }

    public static ObjectNode write(PushPreferences preferences) {
        ObjectNode document = PushJson.object();
        document.put("enabled", preferences.enabled());
        ObjectNode kinds = document.putObject("kinds");
        preferences.kinds().forEach((kind, wanted) -> kinds.put(kind.preference(), wanted));
        if (preferences.cameras() == null) {
            document.putNull("cameras");
        } else {
            ObjectNode cameras = document.putObject("cameras");
            new TreeMap<>(preferences.cameras()).forEach((id, wanted) -> cameras.put(id.toString(), wanted));
        }
        QuietHours quietHours = preferences.quietHours();
        if (quietHours == null) {
            document.putNull("quietHours");
        } else {
            document.putObject("quietHours")
                    .put("start", quietHours.start().toString())
                    .put("end", quietHours.end().toString())
                    .put("tz", quietHours.zone().getId())
                    .put("allowCritical", quietHours.allowCritical());
        }
        return document;
    }
}
