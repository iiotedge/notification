package com.iotmining.services.notification.push.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MetricsClientsTest {

    private final MetricsClients clients =
            new MetricsClients(AddressRanges.of(List.of("127.0.0.0/8", "::1", "172.16.0.0/12")));

    private static MockHttpServletRequest from(Object socketAddress) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/actuator/prometheus");
        request.setRemoteAddr("127.0.0.1");
        if (socketAddress != null) {
            request.setAttribute(MetricsClients.SOCKET_ADDRESS, socketAddress);
        }
        return request;
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "::1", "0:0:0:0:0:0:0:1", "172.18.0.4"})
    void servesDirectConnectionsFromTheConfiguredAddresses(String address) {
        assertThat(clients.allows(from(address))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"10.0.0.7", "203.0.113.9", "172.32.0.1", "unknown"})
    void refusesOtherAddresses(String address) {
        assertThat(clients.allows(from(address))).isFalse();
    }

    @Test
    void goesByTheConnectionAndNotByWhatTheRequestReports() {
        assertThat(clients.allows(from(null))).as("no recorded connection address").isFalse();
        assertThat(clients.allows(from(7))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Forwarded", "X-Forwarded-For", "x-forwarded-for", "X-Forwarded-Host", "X-Forwarded-Proto",
            "X-Real-IP"})
    void refusesRequestsThatCameThroughAProxy(String header) {
        MockHttpServletRequest request = from("127.0.0.1");
        request.addHeader(header, "127.0.0.1");
        assertThat(clients.allows(request)).isFalse();
    }
}
