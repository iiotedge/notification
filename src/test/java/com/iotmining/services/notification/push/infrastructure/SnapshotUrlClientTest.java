package com.iotmining.services.notification.push.infrastructure;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.iotmining.services.notification.push.PushProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.notFound;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

class SnapshotUrlClientTest {

    private static final UUID DEVICE = UUID.randomUUID();
    private static final String FOUND = "{\"url\":\"https://example.com/i.jpg?sig=1\",\"capturedAt\":0}";

    @RegisterExtension
    static final WireMockExtension MEDIA = WireMockExtension.newInstance().build();

    private static SnapshotUrlClient client(String url) {
        return client(url, "example.com");
    }

    private static SnapshotUrlClient client(String url, String snapshotHost) {
        return new SnapshotUrlClient(new PushProperties.Media(url, "service-token", snapshotHost),
                HttpClient.newHttpClient());
    }

    private static String found(String imageUrl) {
        return "{\"url\":\"" + imageUrl + "\",\"capturedAt\":0}";
    }

    @Test
    void returnsTheAddressOfARecentImage() throws Exception {
        MEDIA.stubFor(get(anyUrl()).willReturn(okJson(FOUND)));
        client(MEDIA.baseUrl()).find(DEVICE); // opens the connection
        assertThat(client(MEDIA.baseUrl()).find(DEVICE)).contains("https://example.com/i.jpg?sig=1");
        MEDIA.verify(getRequestedFor(
                urlEqualTo("/internal/cameras/" + DEVICE + "/snapshot-url?maxAgeSec=60&ttlSec=600"))
                .withHeader("X-Service-Token", equalTo("service-token")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "", "{\"url\":\"http://example.com/i.jpg\"}", "{\"url\":7}", "{\"url\":\"\"}",
            "{\"url\":\"https://example.com/a b\"}"})
    void ignoresUnusableAnswers(String body) throws Exception {
        MEDIA.stubFor(get(anyUrl()).willReturn(okJson(body)));
        assertThat(client(MEDIA.baseUrl()).find(DEVICE)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://example.org/i.jpg",
            "https://example.com.example.org/i.jpg",
            "https://images.example.com/i.jpg",
            "https://example.com:8443/i.jpg",
            "https://viewer@example.com/i.jpg",
            "https://example.org#@example.com/i.jpg",
            "ftp://example.com/i.jpg",
            "//example.com/i.jpg"})
    void passesOnOnlyImagesOnTheMediaHost(String imageUrl) throws Exception {
        MEDIA.stubFor(get(anyUrl()).willReturn(okJson(found(imageUrl))));
        assertThat(client(MEDIA.baseUrl()).find(DEVICE)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://example.com/i.jpg", "https://EXAMPLE.com:443/i.jpg?sig=1"})
    void theDefaultPortAndAnyCaseOfTheHostAreTheSameHost(String imageUrl) throws Exception {
        MEDIA.stubFor(get(anyUrl()).willReturn(okJson(found(imageUrl))));
        assertThat(client(MEDIA.baseUrl()).find(DEVICE)).contains(imageUrl);
    }

    @Test
    void aConfiguredPortMustMatch() throws Exception {
        MEDIA.stubFor(get(anyUrl()).willReturn(okJson(found("https://example.com:8443/i.jpg"))));
        assertThat(client(MEDIA.baseUrl(), "example.com:8443").find(DEVICE)).contains("https://example.com:8443/i.jpg");

        MEDIA.stubFor(get(anyUrl()).willReturn(okJson(found("https://example.com/i.jpg"))));
        assertThat(client(MEDIA.baseUrl(), "example.com:8443").find(DEVICE)).isEmpty();
    }

    @Test
    void makesNoCallWithoutAMediaHost() throws Exception {
        assertThat(client(MEDIA.baseUrl(), "").find(DEVICE)).isEmpty();
        MEDIA.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void doesNotWaitForASlowOrMissingService() throws Exception {
        MEDIA.stubFor(get(anyUrl()).willReturn(notFound()));
        assertThat(client(MEDIA.baseUrl()).find(DEVICE)).isEmpty();

        MEDIA.stubFor(get(anyUrl()).willReturn(okJson(FOUND).withFixedDelay(2_000)));
        long start = System.nanoTime();
        assertThat(client(MEDIA.baseUrl()).find(DEVICE)).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
    }

    @Test
    void makesNoCallWithoutAnAddress() throws Exception {
        assertThat(client("").find(DEVICE)).isEmpty();
        MEDIA.verify(0, anyRequestedFor(anyUrl()));
    }
}
