package com.iotmining.services.notification.push.support;

import com.iotmining.services.notification.push.application.MessageFormatter;
import com.iotmining.services.notification.push.application.PushJson;
import com.iotmining.services.notification.push.domain.Camera;
import com.iotmining.services.notification.push.domain.DeviceToken;
import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.domain.Installation;
import com.iotmining.services.notification.push.domain.Platform;
import com.iotmining.services.notification.push.domain.PushMessage;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/** Alerts and phones for the provider tests, with the request bodies that belong to them. */
public final class Alerts {

    public static final UUID DEVICE = UUID.fromString("0b9f6f0e-3a51-4c8e-9d6b-2f1f5f0f7a11");
    /** When the alerts of these tests were received; their expiry counts from here. */
    public static final Instant RECEIVED = Instant.parse("2026-12-17T08:35:00Z");
    public static final String IOS_TOKEN = "0123456789abcdef".repeat(4); // gitleaks:allow
    public static final String ANDROID_TOKEN = "inst_1:APA91b-" + "token".repeat(10);

    private Alerts() {
    }

    public static PushMessage alert(EventKind kind) {
        return alert(kind, null);
    }

    public static PushMessage alert(EventKind kind, Instant lateSince) {
        return alert(kind, lateSince, RECEIVED);
    }

    public static PushMessage alert(EventKind kind, Instant lateSince, Instant receivedAt) {
        return new MessageFormatter().format(CameraMessages.event(kind, CameraMessages.payload(kind)),
                new Camera(DEVICE, UUID.randomUUID(), "Gate 2", Set.of()), lateSince, receivedAt);
    }

    public static Installation iphone(boolean sandbox) {
        return phone(Platform.IOS, sandbox, IOS_TOKEN);
    }

    public static Installation android() {
        return phone(Platform.ANDROID, false, ANDROID_TOKEN);
    }

    private static Installation phone(Platform platform, boolean sandbox, String token) {
        return new Installation(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), platform, sandbox,
                new DeviceToken(token), "Asia/Kolkata");
    }

    /** @param provider {@code apns} or {@code fcm} */
    public static JsonNode golden(String provider, EventKind kind) {
        return golden(provider + "-" + kind.topic());
    }

    public static JsonNode golden(String name) {
        try (InputStream file = Alerts.class.getResourceAsStream("/push/golden/" + name + ".json")) {
            return PushJson.read(file.readAllBytes()).orElseThrow();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
