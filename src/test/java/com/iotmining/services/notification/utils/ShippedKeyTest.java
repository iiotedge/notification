package com.iotmining.services.notification.utils;

import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

class ShippedKeyTest {

    private static final String KEY = Base64.getEncoder().encodeToString(new byte[]{
            1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28,
            29, 30, 31, 32});

    @Test
    void comparesTheBytesOfTheKeys() {
        assertThat(ShippedKey.sameKey(KEY, KEY)).isTrue();
        assertThat(ShippedKey.sameKey(KEY, " " + KEY + "\n")).isTrue();
        assertThat(ShippedKey.sameKey(KEY, KEY.substring(1))).isFalse();
        assertThat(ShippedKey.sameKey(KEY, Base64.getEncoder().encodeToString(new byte[32]))).isFalse();
    }

    @Test
    void comparesTextThatIsNotBase64AsText() {
        assertThat(ShippedKey.sameKey("not base64!", "not base64!")).isTrue();
        assertThat(ShippedKey.sameKey("not base64!", "not base64?")).isFalse();
    }

    @Test
    void noKeyMatchesNothing() {
        assertThat(ShippedKey.sameKey(null, null)).isFalse();
        assertThat(ShippedKey.sameKey("", "")).isFalse();
        assertThat(ShippedKey.sameKey(" ", " ")).isFalse();
        assertThat(ShippedKey.sameKey(KEY, null)).isFalse();
    }
}
