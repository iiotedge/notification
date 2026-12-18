package com.iotmining.services.notification.utils;

import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** Compares signing keys given as base64 text, by their bytes where both can be read. */
public final class ShippedKey {

    private ShippedKey() {
    }

    public static boolean sameKey(String a, String b) {
        if (a == null || b == null || a.isBlank() || b.isBlank()) {
            return false;
        }
        byte[] left = bytes(a.trim());
        byte[] right = bytes(b.trim());
        return MessageDigest.isEqual(left, right);
    }

    private static byte[] bytes(String text) {
        try {
            return Base64.getDecoder().decode(text);
        } catch (IllegalArgumentException e) {
            return text.getBytes(StandardCharsets.UTF_8);
        }
    }
}
