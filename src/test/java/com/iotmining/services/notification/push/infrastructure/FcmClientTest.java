package com.iotmining.services.notification.push.infrastructure;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.OptionalInt;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

class FcmClientTest {

    private static final String SEND = "/v1/projects/test-project/messages:send";
    private static final String TOKEN = "/token";

    @RegisterExtension
    static final WireMockExtension GOOGLE = WireMockExtension.newInstance().options(TestTls.wireMock()).build();

    /** The alerts of these tests were received at this instant. */
    private final MutableClock clock = new MutableClock(Alerts.RECEIVED);

    private FcmClient client;

    @BeforeEach
    void setUp() {
        client = client("test-project");
        GOOGLE.stubFor(post(TOKEN).inScenario("token").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(token("first")).willSetStateTo("renewed"));
        GOOGLE.stubFor(post(TOKEN).inScenario("token").whenScenarioStateIs("renewed").willReturn(token("second")));
        answer(okJson("{\"name\":\"projects/test-project/messages/0:17\"}"));
    }

    private FcmClient client(String projectId) {
        return client(serviceAccount(), projectId, GOOGLE.baseUrl());
    }

    private static String serviceAccount() {
        return TestKeys.serviceAccount("http://localhost:" + GOOGLE.getPort() + TOKEN);
    }

    private FcmClient client(String serviceAccount, String projectId, String url) {
        return new FcmClient(new PushProperties.Fcm(serviceAccount, projectId, url),
                new ProviderHttp(TestTls.client(), Duration.ofMillis(700)), clock, Thread.ofVirtual()::start);
    }

    private static ResponseDefinitionBuilder token(String value) {
        return okJson("{\"access_token\":\"" + value + "\",\"expires_in\":3600,\"token_type\":\"Bearer\"}");
    }

    private static void answer(ResponseDefinitionBuilder response) {
        GOOGLE.stubFor(post(SEND).willReturn(response));
    }

    private SendResult send(EventKind kind) throws InterruptedException {
        return client.send(Alerts.android(), Alerts.alert(kind), OptionalInt.of(3));
    }

    private static List<LoggedRequest> requests() {
        return GOOGLE.findAll(postRequestedFor(urlEqualTo(SEND)));
    }

    @ParameterizedTest
    @EnumSource(EventKind.class)
    void sendsTheDocumentedRequest(EventKind kind) throws Exception {
        assertThat(send(kind)).isEqualTo(SendResult.sent("0:17"));

        assertThat(requests()).hasSize(1);
        LoggedRequest request = requests().getFirst();
        assertThat(request.getProtocol()).isEqualTo("HTTP/2.0");
        assertThat(request.getHeader("authorization")).isEqualTo("Bearer first");
        assertThat(PushJson.read(request.getBody())).contains(Alerts.golden("fcm", kind));
    }

    @Test
    void aLateTamperShowsItsTime() throws Exception {
        client.send(Alerts.android(), Alerts.alert(EventKind.TAMPER, Instant.parse("2026-12-17T08:35:00Z")),
                OptionalInt.empty());
        assertThat(PushJson.read(requests().getFirst().getBody())).contains(Alerts.golden("fcm-tamper_event-late"));
    }

    @Test
    void anImageIsShownUnlessTheAlertWouldBeTooLarge() {
        PushMessage alert = Alerts.alert(EventKind.AI);
        var small = PushJson.read(FcmClient.payload(Alerts.android(),
                alert.withSnapshotUrl("https://example.com/i.jpg"), Alerts.RECEIVED)).orElseThrow().path("message");
        assertThat(small.path("android").path("notification").path("image").asText())
                .isEqualTo("https://example.com/i.jpg");
        assertThat(small.path("data").path("snapshotUrl").asText()).isEqualTo("https://example.com/i.jpg");

        var large = PushJson.read(FcmClient.payload(Alerts.android(),
                alert.withSnapshotUrl("https://example.com/" + "x".repeat(4_000)), Alerts.RECEIVED)).orElseThrow();
        assertThat(large).isEqualTo(Alerts.golden("fcm", EventKind.AI));
    }

    @ParameterizedTest
    @CsvSource({"PT0S, 600s", "PT7M, 180s", "PT9M59.5S, 1s", "PT10M, 1s", "PT2H, 1s"})
    void theTimeToLiveIsWhatIsLeftOfIt(Duration age, String ttl) {
        var payload = PushJson.read(FcmClient.payload(Alerts.android(), Alerts.alert(EventKind.AI),
                Alerts.RECEIVED.plus(age))).orElseThrow();
        assertThat(payload.path("message").path("android").path("ttl").asText()).isEqualTo(ttl);
    }

    @Test
    void aLaterAttemptKeepsTheExpiryOfTheAlert() throws Exception {
        clock.advance(Duration.ofMinutes(50));
        send(EventKind.TAMPER);
        assertThat(PushJson.read(requests().getFirst().getBody()).orElseThrow()
                .path("message").path("android").path("ttl").asText()).isEqualTo("600s");
    }

    @Test
    void theAccessTokenIsFetchedOnce() throws Exception {
        send(EventKind.AI);
        send(EventKind.AI);
        GOOGLE.verify(1, postRequestedFor(urlEqualTo(TOKEN)));
    }

    @ParameterizedTest
    @CsvSource({
            "400, INVALID_ARGUMENT,       REJECTED,      false",
            "403, SENDER_ID_MISMATCH,     REJECTED,      false",
            "404, UNREGISTERED,           INVALID_TOKEN, false",
            "429, QUOTA_EXCEEDED,         FAILED,        true",
            "500, INTERNAL,               FAILED,        true",
            "503, UNAVAILABLE,            FAILED,        true"})
    void readsTheAnswer(int status, String code, Outcome outcome, boolean retryable) throws Exception {
        answer(aResponse().withStatus(status).withBody("""
                {"error":{"code":%d,"message":"Some text","status":"ANY","details":[
                  {"@type":"type.googleapis.com/google.rpc.BadRequest"},
                  {"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError","errorCode":"%s"}]}}"""
                .formatted(status, code)));

        SendResult result = send(EventKind.TAMPER);

        assertThat(result.outcome()).isEqualTo(outcome);
        assertThat(result.retryable()).isEqualTo(retryable);
        assertThat(result.reason()).isEqualTo(code);
        assertThat(requests()).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({
            "403, PERMISSION_DENIED, AUTH_FAILED",
            "404, NOT_FOUND,         REJECTED",
            "404, UNREGISTERED,      REJECTED",
            "502, UNAVAILABLE,       UNKNOWN"})
    void anErrorWithoutACodeSaysNothingAboutTheToken(int status, String general, Outcome outcome) throws Exception {
        answer(aResponse().withStatus(status).withBody("{\"error\":{\"status\":\"" + general + "\"}}"));
        assertThat(send(EventKind.TAMPER).outcome()).isEqualTo(outcome);
    }

    @ParameterizedTest
    @CsvSource({
            "429, 120, PT2M",
            "429, 60,  PT1M",
            "429, 5,   PT1M",
            "429,    , PT1M",
            "503, 30,  PT30S",
            "503, 3,   PT10S",
            "503,    , PT10S",
            "500,    , PT10S",
            "503, 'Fri, 31 Dec 9999 23:59:59 GMT', PT10M",
            "503, 'Thu, 17 Dec 2026 08:35:40 GMT', PT40S",
            "503, 999999, PT10M",
            "503, 99999999999999999999, PT10S"})
    void waitsAsLongAsGoogleAsksButNoLessThanItsRules(int status, String retryAfter, Duration wait)
            throws Exception {
        ResponseDefinitionBuilder response = aResponse().withStatus(status);
        answer(retryAfter == null ? response : response.withHeader("Retry-After", retryAfter));
        SendResult result = send(EventKind.AI);
        assertThat(result.retryable()).isTrue();
        assertThat(result.retryAfter()).isEqualTo(wait);
    }

    @Test
    void aRequestThatDidNotLeaveMayBeRepeatedAfterTenSeconds() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        client = client(serviceAccount(), "test-project", "https://localhost:" + closedPort);
        SendResult result = send(EventKind.TAMPER);
        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(result.retryable()).isTrue();
        assertThat(result.retryAfter()).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void aRefusedAccessTokenIsRenewedOnce() throws Exception {
        GOOGLE.stubFor(post(SEND).inScenario("send").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withStatus(401)).willSetStateTo("accepts"));
        GOOGLE.stubFor(post(SEND).inScenario("send").whenScenarioStateIs("accepts")
                .willReturn(okJson("{\"name\":\"projects/p/messages/1\"}")));

        assertThat(send(EventKind.AI)).isEqualTo(SendResult.sent("1"));
        assertThat(requests()).extracting(request -> request.getHeader("authorization"))
                .containsExactly("Bearer first", "Bearer second");
    }

    @Test
    void aRefusedTokenIsNotTriedAgainWhenRenewingItGivesTheSameOne() throws Exception {
        GOOGLE.stubFor(post(TOKEN).willReturn(token("first")));
        answer(aResponse().withStatus(401).withBody("{\"error\":{\"status\":\"UNAUTHENTICATED\"}}"));

        assertThat(send(EventKind.AI)).isEqualTo(SendResult.authFailed("UNAUTHENTICATED"));
        assertThat(requests()).hasSize(1);
        GOOGLE.verify(2, postRequestedFor(urlEqualTo(TOKEN)));
    }

    @Test
    void aTokenThatStaysRefusedIsAnAccessFailure() throws Exception {
        answer(aResponse().withStatus(401).withBody("{\"error\":{\"status\":\"UNAUTHENTICATED\"}}"));
        assertThat(send(EventKind.AI)).isEqualTo(SendResult.authFailed("UNAUTHENTICATED"));
        assertThat(requests()).hasSize(2);
    }

    @Test
    void withoutAnAccessTokenNothingIsSentAndTheAttemptMayBeRepeated() throws Exception {
        GOOGLE.resetScenarios();
        GOOGLE.stubFor(post(TOKEN).inScenario("token").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withStatus(400)));
        assertThat(send(EventKind.TAMPER)).isEqualTo(SendResult.retryable("no access token", Duration.ofSeconds(10)));
        assertThat(requests()).isEmpty();
    }

    @Test
    void aRequestThatMayHaveArrivedIsNotSentAgain() throws Exception {
        answer(aResponse().withFixedDelay(1_500));
        assertThat(send(EventKind.TAMPER)).isEqualTo(SendResult.unknown("timeout"));
        assertThat(requests()).hasSize(1);
    }

    @Test
    void theProjectComesFromTheServiceAccountUnlessItIsSet() throws Exception {
        client = client("");
        assertThat(client.isConfigured()).isTrue();
        assertThat(send(EventKind.AI).outcome()).isEqualTo(Outcome.SENT);
        assertThat(client("../other").isConfigured()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "!", "bm90IGpzb24=", "e30="})
    void withoutAUsableServiceAccountNothingIsSent(String serviceAccount) throws Exception {
        client = client(serviceAccount, "test-project", GOOGLE.baseUrl());
        assertThat(client.isConfigured()).isFalse();
        assertThat(send(EventKind.AI)).isEqualTo(SendResult.failed("FCM is not configured"));
        assertThat(requests()).isEmpty();
    }
}
