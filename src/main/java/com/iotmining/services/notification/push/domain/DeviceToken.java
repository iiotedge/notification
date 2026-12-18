package com.iotmining.services.notification.push.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/** A provider token. Its text form shows the last six characters only, so it is safe to log. */
public record DeviceToken(String value) {

    private static final int VISIBLE = 6;

    public DeviceToken {
        Objects.requireNonNull(value, "value");
    }

    /** SHA-256 as 64 hex characters. */
    public String hash() {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /** The only form of a token that may be written to a log. */
    public static String mask(String token) {
        if (token == null || token.length() <= VISIBLE * 2) {
            return "***";
        }
        return "***" + token.substring(token.length() - VISIBLE);
    }

    @Override
    public String toString() {
        return mask(value);
    }
}
