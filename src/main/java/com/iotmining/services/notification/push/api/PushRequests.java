package com.iotmining.services.notification.push.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.iotmining.services.notification.push.application.InvalidRequestException;
import com.iotmining.services.notification.push.application.PreferencesCodec;
import com.iotmining.services.notification.push.application.PushJson;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Pattern;

/** Reads requests without the web layer's converters, whose log and error messages can quote the body. */
final class PushRequests {

    private static final int MAX_BODY_BYTES = 64 * 1024;
    private static final Pattern EPOCH_MILLIS = Pattern.compile("[0-9]{1,19}");
    /** The database stores no later instant. */
    private static final Instant LATEST = Instant.parse("9999-12-31T23:59:59.999Z");

    private PushRequests() {
    }

    static JsonNode json(InputStream body) {
        byte[] bytes;
        try {
            bytes = body.readNBytes(MAX_BODY_BYTES + 1);
        } catch (IOException e) {
            throw InvalidRequestException.malformed("The body could not be read.");
        }
        if (bytes.length > MAX_BODY_BYTES) {
            throw InvalidRequestException.malformed("The body is larger than 64 KB.");
        }
        return PushJson.read(bytes)
                .orElseThrow(() -> InvalidRequestException.malformed("The body is not valid JSON."));
    }

    /**
     * @return the instant, or {@code null} without a value; an instant past the year 9999 counts as the end of 9999
     */
    static Instant epochMillis(String name, String value) {
        if (value == null) {
            return null;
        }
        if (!EPOCH_MILLIS.matcher(value).matches()) {
            throw InvalidRequestException.malformed(name + " must be a non-negative number of milliseconds.");
        }
        long millis;
        try {
            millis = Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw InvalidRequestException.malformed(name + " must be a non-negative number of milliseconds.");
        }
        return Instant.ofEpochMilli(Math.min(millis, LATEST.toEpochMilli()));
    }

    static UUID id(String name, String value) {
        return PreferencesCodec.uuid(value)
                .orElseThrow(() -> InvalidRequestException.malformed(name + " must be a UUID."));
    }
}
