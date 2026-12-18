package com.iotmining.services.notification.push.domain;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class DeviceTokenTest {

    private static final String TOKEN = "0123456789abcdefghijklmnopqrstuvwxyz";

    @Test
    void itsTextShowsTheLastSixCharactersOnly() {
        DeviceToken token = new DeviceToken(TOKEN);
        assertThat(token).hasToString("***uvwxyz");
        assertThat(new Installation(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Platform.IOS, false,
                token, null).toString()).contains("***uvwxyz").doesNotContain("tuvwxyz");
    }

    @Test
    void aShortOrMissingTokenIsNotShownAtAll() {
        assertThat(DeviceToken.mask("abcdef")).isEqualTo("***");
        assertThat(DeviceToken.mask("abcdefghijkl")).isEqualTo("***");
        assertThat(DeviceToken.mask(null)).isEqualTo("***");
    }

    @Test
    void theHashIsSha256InHex() {
        assertThat(new DeviceToken("abc").hash())
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }
}
