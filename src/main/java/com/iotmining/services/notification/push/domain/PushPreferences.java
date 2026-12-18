package com.iotmining.services.notification.push.domain;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;

/**
 * What a user wants to be alerted about.
 *
 * @param kinds      switched kinds; a missing kind has its default
 * @param cameras    switched cameras by platform device id; {@code null} or a missing camera means on
 * @param quietHours {@code null} if the user has none
 */
public record PushPreferences(boolean enabled, Map<EventKind, Boolean> kinds, Map<UUID, Boolean> cameras,
                              QuietHours quietHours) {

    public static final PushPreferences DEFAULTS = new PushPreferences(true, Map.of(), null, null);

    public PushPreferences {
        Map<EventKind, Boolean> complete = new EnumMap<>(EventKind.class);
        for (EventKind kind : EventKind.values()) {
            complete.put(kind, kind != EventKind.MOTION && kind != EventKind.HEALTH);
        }
        complete.putAll(kinds);
        kinds = Collections.unmodifiableMap(complete);
        cameras = cameras == null ? null : Map.copyOf(cameras);
    }

    /** @return whether the user wants alerts of this kind from this camera, quiet hours aside */
    public boolean wants(EventKind kind, UUID deviceId) {
        return enabled && kinds.get(kind) && (cameras == null || cameras.getOrDefault(deviceId, true));
    }
}
