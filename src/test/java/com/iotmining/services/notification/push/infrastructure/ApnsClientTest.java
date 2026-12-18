package com.iotmining.services.notification.push.infrastructure;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.iotmining.services.notification.push.PushProperties;
import com.iotmining.services.notification.push.application.PushJson;
import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.domain.PushMessage;
import com.iotmining.services.notification.push.domain.SendResult;
import com.iotmining.services.notification.push.domain.SendResult.Outcome;
import com.iotmining.services.notification.push.support.Alerts;
import com.iotmining.services.notification.push.support.MutableClock;
import com.iotmining.services.notification.push.support.TestKeys;
import com.iotmining.services.notification.push.support.TestTls;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.ServerSocket;
import java.security.KeyPair;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.OptionalInt;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static org.assertj.core.api.Assertions.assertThat;

class ApnsClientTest {

    private static final Instant NOW = Instant.parse("2026-12-17T08:35:00Z");
    private static final String KEY = TestKeys.p8(TestKeys.APNS);

    @RegisterExtension
    static final WireMockExtension APPLE = WireMockExtension.newInstance().options(TestTls.wireMock()).build();

    private final MutableClock clock = new MutableClock(NOW);
    private final ProviderHttp http = new ProviderHttp(TestTls.client(), Duration.ofMillis(700));

    private ApnsClient client;

    @BeforeEach
    void setUp() {
        client = client(KEY, APPLE.baseUrl());
        answer(aResponse().withHeader("apns-id", "EC1BF194-B3B2-424A-89A9-5A918A6E6B5C"));
    }

    private ApnsClient client(String key, String url) {
        return client(key, url, "", "");
    }

    private ApnsClient client(String key, String url, String sandboxKey, String sandboxKeyId) {
        return new ApnsClient(new PushProperties.Apns(key, "KEY1234567", "TEAM123456", "com.example.app",
                url + "/production", url + "/sandbox", sandboxKey, sandboxKeyId), http, clock);
    }

    private static Jws<Claims> providerToken(LoggedRequest request, KeyPair keys) {
        return Jwts.parser().verifyWith(keys.getPublic()).clock(() -> Date.from(NOW)).build()
                .parseSignedClaims(request.getHeader("authorization").substring("bearer ".length()));
    }

    private static void answer(ResponseDefinitionBuilder response) {
        APPLE.stubFor(post(anyUrl()).willReturn(response));
    }

    private SendResult send(EventKind kind) throws InterruptedException {
        return client.send(Alerts.iphone(false), Alerts.alert(kind), OptionalInt.of(3));
    }

    private static List<LoggedRequest> requests() {
        return APPLE.findAll(postRequestedFor(anyUrl()));
    }

    @ParameterizedTest
    @EnumSource(EventKind.class)
    void sendsTheDocumentedRequest(EventKind kind) throws Exception {
        SendResult result = send(kind);

        assertThat(result).isEqualTo(SendResult.sent("EC1BF194-B3B2-424A-89A9-5A918A6E6B5C"));
        assertThat(requests()).hasSize(1);
        LoggedRequest request = requests().getFirst();
        assertThat(request.getProtocol()).isEqualTo("HTTP/2.0");
        assertThat(request.getUrl()).isEqualTo("/production/3/device/" + Alerts.IOS_TOKEN);
        assertThat(request.getHeader("apns-topic")).isEqualTo("com.example.app");
        assertThat(request.getHeader("apns-push-type")).isEqualTo("alert");
        assertThat(request.getHeader("apns-collapse-id")).isEqualTo(Alerts.DEVICE + ":" + kind.topic());
        boolean urgent = kind != EventKind.MOTION && kind != EventKind.HEALTH;
        assertThat(request.getHeader("apns-priority")).isEqualTo(urgent ? "10" : "5");
        long minutes = kind == EventKind.TAMPER ? 60 : urgent ? 10 : 5;
        assertThat(request.getHeader("apns-expiration"))
                .isEqualTo(Long.toString(NOW.getEpochSecond() + minutes * 60));
        assertThat(PushJson.read(request.getBody())).contains(Alerts.golden("apns", kind));
    }

    @Test
    void aLateTamperDoesNotInterruptAndShowsItsTime() throws Exception {
        client.send(Alerts.iphone(false), Alerts.alert(EventKind.TAMPER, NOW), OptionalInt.of(3));
        assertThat(PushJson.read(requests().getFirst().getBody())).contains(Alerts.golden("apns-tamper_event-late"));
    }

    @Test
    void aPhoneWithADevelopmentBuildUsesTheSandbox() throws Exception {
        client.send(Alerts.iphone(true), Alerts.alert(EventKind.AI), OptionalInt.empty());
        assertThat(requests()).singleElement().satisfies(request -> {
            assertThat(request.getUrl()).startsWith("/sandbox/3/device/");
            assertThat(PushJson.read(request.getBody()).orElseThrow().path("aps").has("badge")).isFalse();
        });
    }

    @Test
    void anImageMakesTheContentMutable() {
        PushMessage message = Alerts.alert(EventKind.AI).withSnapshotUrl("https://example.com/i.jpg");
        var payload = PushJson.read(ApnsClient.payload(Alerts.iphone(false), message, OptionalInt.empty()))
                .orElseThrow();
        assertThat(payload.path("snapshotUrl").asText()).isEqualTo("https://example.com/i.jpg");
        assertThat(payload.path("aps").path("mutable-content").asInt()).isEqualTo(1);
    }

    @Test
    void anAlertThatWouldBeTooLargeGoesWithoutTheImage() {
        PushMessage message = Alerts.alert(EventKind.AI).withSnapshotUrl("https://example.com/" + "x".repeat(4_000));
        byte[] payload = ApnsClient.payload(Alerts.iphone(false), message, OptionalInt.empty());
        assertThat(payload.length).isLessThan(4_096);
        assertThat(PushJson.read(payload).orElseThrow().has("snapshotUrl")).isFalse();
    }

    @Test
    void theProviderTokenIsSignedWithTheKeyAndReusedFor45Minutes() throws Exception {
        send(EventKind.AI);
        clock.advance(Duration.ofMinutes(44));
        send(EventKind.AI);
        clock.advance(Duration.ofMinutes(1));
        send(EventKind.AI);

        List<String> tokens = requests().stream()
                .map(request -> request.getHeader("authorization").substring("bearer ".length())).toList();
        assertThat(tokens.get(1)).isEqualTo(tokens.get(0));
        assertThat(tokens.get(2)).isNotEqualTo(tokens.get(0));
        Jws<Claims> token = Jwts.parser().verifyWith(TestKeys.APNS.getPublic()).clock(() -> Date.from(NOW)).build()
                .parseSignedClaims(tokens.getFirst());
        assertThat(token.getHeader().getAlgorithm()).isEqualTo("ES256");
        assertThat(token.getHeader().getKeyId()).isEqualTo("KEY1234567");
        assertThat(token.getPayload().getIssuer()).isEqualTo("TEAM123456");
        assertThat(token.getPayload().getIssuedAt()).isEqualTo(Date.from(NOW));
    }

    @ParameterizedTest
    @CsvSource({
            "400, BadDeviceToken,              REJECTED,      false",
            "400, DeviceTokenNotForTopic,      REJECTED,      false",
            "400, BadCollapseId,               REJECTED,      false",
            "403, BadEnvironmentKeyIdInToken,  AUTH_FAILED,   false",
            "403, ExpiredProviderToken,        AUTH_FAILED,   false",
            "404, BadPath,                     REJECTED,      false",
            "410, Unregistered,                INVALID_TOKEN, false",
            "410, ExpiredToken,                INVALID_TOKEN, false",
            "413, PayloadTooLarge,             REJECTED,      false",
            "429, TooManyRequests,             FAILED,        true",
            "429, TooManyProviderTokenUpdates, AUTH_FAILED,   false",
            "500, InternalServerError,         FAILED,        true",
            "503, ServiceUnavailable,          FAILED,        true",
            "504, GatewayTimeout,              UNKNOWN,       false"})
    void readsTheAnswer(int status, String reason, Outcome outcome, boolean retryable) throws Exception {
        answer(aResponse().withStatus(status).withBody("{\"reason\":\"" + reason + "\"}"));

        SendResult result = send(EventKind.TAMPER);

        assertThat(result.outcome()).isEqualTo(outcome);
        assertThat(result.retryable()).isEqualTo(retryable);
        assertThat(result.reason()).isEqualTo(reason);
        assertThat(requests()).hasSize(1);
    }

    @Test
    void anAnswerWithoutAReasonIsNamedByItsStatus() throws Exception {
        answer(aResponse().withStatus(400).withBody("<html>" + Alerts.IOS_TOKEN + "</html>"));
        assertThat(send(EventKind.AI).reason()).isEqualTo("status 400");
        answer(aResponse().withStatus(400).withBody("{\"reason\":\"token " + Alerts.IOS_TOKEN + "\"}"));
        assertThat(send(EventKind.AI).reason()).isEqualTo("status 400");
    }

    @Test
    void anInvalidTokenCarriesTheTimeItBecameInvalid() throws Exception {
        answer(aResponse().withStatus(410).withBody("{\"reason\":\"Unregistered\",\"timestamp\":1790000000123}"));
        assertThat(send(EventKind.AI).invalidSince()).isEqualTo(Instant.ofEpochMilli(1_790_000_000_123L));
    }

    @ParameterizedTest
    @CsvSource({
            "429, 7,                             PT1M",
            "429, 120,                           PT2M",
            "429,                              , PT1M",
            "500,                              , PT15M",
            "503, 'Thu, 17 Dec 2026 08:35:20 GMT', PT15M",
            "503, 'Thu, 17 Dec 2026 09:35:00 GMT', PT1H",
            "503, 'Fri, 31 Dec 9999 23:59:59 GMT', PT1H",
            "503, 'Thu, 01 Jan 1970 00:00:00 GMT', PT15M",
            "429, 999999,                        PT1H",
            "429, 99999999999999999999,          PT1M",
            "429, soon,                          PT1M"})
    void waitsAsLongAsAppleAsksButNoLessThanItsRules(int status, String retryAfter, Duration wait)
            throws Exception {
        ResponseDefinitionBuilder response = aResponse().withStatus(status)
                .withBody("{\"reason\":\"" + (status == 429 ? "TooManyRequests" : "ServiceUnavailable") + "\"}");
        answer(retryAfter == null ? response : response.withHeader("Retry-After", retryAfter));
        SendResult result = send(EventKind.TAMPER);
        assertThat(result.retryable()).isTrue();
        assertThat(result.retryAfter()).isEqualTo(wait);
    }

    @Test
    void aLaterAttemptKeepsTheExpiryOfTheAlert() throws Exception {
        clock.advance(Duration.ofMinutes(7));
        send(EventKind.AI);
        assertThat(requests().getFirst().getHeader("apns-expiration"))
                .isEqualTo(Long.toString(NOW.getEpochSecond() + 600));
    }

    @Test
    void withoutASandboxKeyTheProductionKeySignsForBothEnvironments() throws Exception {
        assertThat(client.sandboxKey()).isEqualTo(ApnsClient.SandboxKey.PRODUCTION);
        client.send(Alerts.iphone(true), Alerts.alert(EventKind.AI), OptionalInt.empty());

        LoggedRequest request = requests().getFirst();
        assertThat(request.getUrl()).startsWith("/sandbox/");
        assertThat(providerToken(request, TestKeys.APNS).getHeader().getKeyId()).isEqualTo("KEY1234567");
    }

    @Test
    void aSandboxKeySignsOnlyForPhonesWithDevelopmentBuilds() throws Exception {
        KeyPair sandbox = TestKeys.keyPair("EC", 256);
        client = client(KEY, APPLE.baseUrl(), TestKeys.p8(sandbox), "SANDBOX123");
        assertThat(client.sandboxKey()).isEqualTo(ApnsClient.SandboxKey.OWN);

        client.send(Alerts.iphone(true), Alerts.alert(EventKind.AI), OptionalInt.empty());
        client.send(Alerts.iphone(false), Alerts.alert(EventKind.AI), OptionalInt.empty());

        assertThat(requests()).hasSize(2);
        LoggedRequest development = requests().stream().filter(r -> r.getUrl().startsWith("/sandbox/"))
                .findFirst().orElseThrow();
        LoggedRequest release = requests().stream().filter(r -> r.getUrl().startsWith("/production/"))
                .findFirst().orElseThrow();
        Jws<Claims> developmentToken = providerToken(development, sandbox);
        assertThat(developmentToken.getHeader().getKeyId()).isEqualTo("SANDBOX123");
        assertThat(developmentToken.getPayload().getIssuer()).isEqualTo("TEAM123456");
        assertThat(providerToken(release, TestKeys.APNS).getHeader().getKeyId()).isEqualTo("KEY1234567");
    }

    @ParameterizedTest
    @CsvSource({"KEY, ''", "'', SANDBOX123", "bm90IGEga2V5, SANDBOX123", "RSA, SANDBOX123"})
    void anIncompleteSandboxKeyLeavesDevelopmentBuildsWithoutAlerts(String key, String keyId) throws Exception {
        String sandboxKey = switch (key) {
            case "KEY" -> TestKeys.p8(TestKeys.keyPair("EC", 256));
            case "RSA" -> TestKeys.p8(TestKeys.keyPair("RSA", 2048));
            default -> key;
        };
        client = client(KEY, APPLE.baseUrl(), sandboxKey, keyId);

        assertThat(client.isConfigured()).isTrue();
        assertThat(client.sandboxKey()).isEqualTo(ApnsClient.SandboxKey.NONE);
        assertThat(client.send(Alerts.iphone(true), Alerts.alert(EventKind.AI), OptionalInt.empty()))
                .isEqualTo(SendResult.failed("APNs sandbox is not configured"));
        assertThat(requests()).isEmpty();
        assertThat(send(EventKind.AI).outcome()).isEqualTo(Outcome.SENT);
    }

    @Test
    void aRefusedProviderTokenIsRenewedOnceAndOnlyAfterTwentyMinutes() throws Exception {
        answer(aResponse().withStatus(403).withBody("{\"reason\":\"ExpiredProviderToken\"}"));
        assertThat(send(EventKind.AI).outcome()).isEqualTo(Outcome.AUTH_FAILED);
        assertThat(requests()).hasSize(1);

        clock.advance(Duration.ofMinutes(20));
        assertThat(send(EventKind.AI).outcome()).isEqualTo(Outcome.AUTH_FAILED);
        assertThat(requests()).hasSize(3);
        assertThat(requests().get(2).getHeader("authorization"))
                .isNotEqualTo(requests().get(1).getHeader("authorization"));
    }

    @Test
    void aRequestThatMayHaveArrivedIsNotSentAgain() throws Exception {
        answer(aResponse().withFixedDelay(1_500));
        assertThat(send(EventKind.TAMPER)).isEqualTo(SendResult.unknown("timeout"));
        assertThat(requests()).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(value = Fault.class, names = {"EMPTY_RESPONSE", "CONNECTION_RESET_BY_PEER"})
    void aBrokenConnectionLeavesTheOutcomeOpen(Fault fault) throws Exception {
        client = client(KEY, "http://localhost:" + APPLE.getPort());
        answer(aResponse().withFault(fault));
        SendResult result = send(EventKind.TAMPER);
        assertThat(result.outcome()).isEqualTo(Outcome.UNKNOWN);
        assertThat(result.retryable()).isFalse();
        assertThat(requests()).hasSize(1);
    }

    @Test
    void aRequestThatDidNotLeaveMayBeRepeated() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        client = client(KEY, "https://localhost:" + closedPort);
        SendResult result = send(EventKind.TAMPER);
        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(result.retryable()).isTrue();
    }

    @Test
    void readsAKeyWithoutItsFrame() {
        String bare = java.util.Base64.getEncoder().encodeToString(TestKeys.APNS.getPrivate().getEncoded());
        assertThat(client(bare, APPLE.baseUrl()).isConfigured()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "!", "bm90IGEga2V5", "RSA", "P-384"})
    void withoutAUsableKeyNothingIsSent(String key) throws Exception {
        KeyPair other = switch (key) {
            case "RSA" -> TestKeys.keyPair("RSA", 2048);
            case "P-384" -> TestKeys.keyPair("EC", 384);
            default -> null;
        };
        client = client(other == null ? key : TestKeys.p8(other), APPLE.baseUrl());

        assertThat(client.isConfigured()).isFalse();
        assertThat(send(EventKind.AI)).isEqualTo(SendResult.failed("APNs is not configured"));
        assertThat(requests()).isEmpty();
    }
}
