package com.iotmining.services.notification.push.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AddressRangesTest {

    private static final AddressRanges DEFAULTS = AddressRanges.of(List.of("127.0.0.0/8", "::1", "172.16.0.0/12"));

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "127.255.255.254", "::1", "0:0:0:0:0:0:0:1", "172.16.0.1", "172.17.0.2",
            "172.31.255.255", "::ffff:172.18.0.5", " 127.0.0.1 "})
    void theDefaultsCoverThisHostAndContainerNetworks(String address) {
        assertThat(DEFAULTS.contains(address)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"172.32.0.1", "172.15.255.255", "10.0.0.1", "192.168.1.10", "8.8.8.8", "::2", "fe80::1",
            "2001:db8::1", "128.0.0.1", "localhost", "example.com", "", "127.0.0.256", "127.1"})
    void otherAddressesAreNotCovered(String address) {
        assertThat(DEFAULTS.contains(address)).isFalse();
    }

    @Test
    void anUnknownAddressIsNotCovered() {
        assertThat(DEFAULTS.contains(null)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "localhost", "example.com", "10.0.0.0/33", "::1/129", "256.0.0.1", "10.0.0.0/-1",
            "10.0.0.0/", "10.0.0.0/8/8", "1.2.3", "fe80::1%eth0", "a:b:c", "g::1", "[::1]", "10.0.0.0/1000"})
    void anEntryIsALiteralAddressWithAnOptionalPrefixLength(String entry) {
        assertThat(AddressRanges.parse(entry)).isEmpty();
    }

    @Test
    void entriesThatCannotBeReadAreLeftOut() {
        AddressRanges ranges = AddressRanges.of(Arrays.asList("localhost", null, "10.0.0.0/8"));
        assertThat(ranges.contains("127.0.0.1")).isFalse();
        assertThat(ranges.contains("10.200.0.1")).isTrue();
    }

    @Test
    void readsPrefixLengthsOfAnySize() {
        assertThat(AddressRanges.of(List.of("0.0.0.0/0")).contains("203.0.113.9")).isTrue();
        assertThat(AddressRanges.of(List.of("0.0.0.0/0")).contains("2001:db8::1")).isFalse();
        assertThat(AddressRanges.of(List.of("::/0")).contains("2001:db8::1")).isTrue();
        assertThat(AddressRanges.of(List.of("192.168.1.128/25")).contains("192.168.1.200")).isTrue();
        assertThat(AddressRanges.of(List.of("192.168.1.128/25")).contains("192.168.1.127")).isFalse();
        assertThat(AddressRanges.of(List.of("fd00::/8")).contains("fd12:3456::1")).isTrue();
        assertThat(AddressRanges.of(List.of("10.1.2.3")).contains("10.1.2.3")).isTrue();
        assertThat(AddressRanges.of(List.of("10.1.2.3")).contains("10.1.2.4")).isFalse();
    }
}
