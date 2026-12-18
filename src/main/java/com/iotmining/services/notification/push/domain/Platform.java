package com.iotmining.services.notification.push.domain;

public enum Platform {
    IOS("ios"),
    ANDROID("android");

    private final String value;

    Platform(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }

    /** @return the platform, or {@code null} if the value is unknown */
    public static Platform from(String value) {
        for (Platform platform : values()) {
            if (platform.value.equals(value)) {
                return platform;
            }
        }
        return null;
    }
}
