package com.iotmining.services.notification.push.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.iotmining.services.notification.push.domain.DeviceToken;
import com.iotmining.services.notification.push.domain.Platform;

import java.time.ZoneId;
import java.util.Locale;
import java.util.regex.Pattern;

/** The body of a device registration. A tenant or unknown fields in the body are ignored. */
public record Registration(Platform platform, boolean sandbox, DeviceToken token, String appVersion, String locale,
                           String timezone) {

    /** Hex of even length; Apple fixes no size. The bound only protects the service. */
    private static final Pattern IOS_TOKEN = Pattern.compile("([0-9A-Fa-f]{2}){1,512}");
    /** Opaque to us: a registration token or an installation id, visible ASCII only. */
    private static final Pattern ANDROID_TOKEN = Pattern.compile("[\\x21-\\x7E]{1,4096}");

    public static Registration parse(JsonNode body) {
        RequestFields fields = RequestFields.of(body);
        Platform platform = Platform.from(fields.text("platform"));
        if (platform == null) {
            fields.reject("platform", "must be ios or android");
        }
        String token = fields.text("token");
        if (token == null) {
            fields.reject("token", "is required");
        } else if (platform == Platform.IOS && !IOS_TOKEN.matcher(token).matches()) {
            fields.reject("token", "must be an even number of hexadecimal digits, at most 1024");
        } else if (platform == Platform.ANDROID && !ANDROID_TOKEN.matcher(token).matches()) {
            fields.reject("token", "must be 1 to 4096 visible characters");
        }
        String environment = fields.text("environment");
        boolean sandbox = platform == Platform.IOS && "dev".equals(environment);
        if (platform == Platform.IOS && environment != null && !sandbox && !"prod".equals(environment)) {
            fields.reject("environment", "must be dev or prod");
        }
        String appVersion = optional(fields, "appVersion", 32);
        String locale = optional(fields, "locale", 35);
        String timezone = fields.text("timezone");
        if (timezone != null && !isZone(timezone)) {
            fields.reject("timezone", "is not a known time zone");
        }
        fields.throwIfInvalid();
        return new Registration(platform, sandbox,
                new DeviceToken(platform == Platform.IOS ? token.toLowerCase(Locale.ROOT) : token),
                appVersion, locale, timezone);
    }

    static boolean isZone(String zone) {
        return zone.length() <= 64 && ZoneId.getAvailableZoneIds().contains(zone);
    }

    private static String optional(RequestFields fields, String name, int maxLength) {
        String value = fields.text(name);
        if (value != null && (value.length() > maxLength || value.chars().anyMatch(Character::isISOControl))) {
            fields.reject(name, "must be at most " + maxLength + " printable characters");
        }
        return value;
    }
}
