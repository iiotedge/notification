package com.iotmining.services.notification.push.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.iotmining.services.notification.push.application.PushJson;
import com.iotmining.services.notification.push.application.PushStatus;
import com.iotmining.services.notification.push.application.Registration;
import com.iotmining.services.notification.push.domain.DeviceToken;
import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.domain.Platform;
import com.iotmining.services.notification.push.domain.PushPreferences;
import com.iotmining.services.notification.push.infrastructure.DeliveryClaims;
import com.iotmining.services.notification.push.infrastructure.InstallationRepository;
import com.iotmining.services.notification.push.infrastructure.PreferenceRepository;
import com.iotmining.services.notification.push.support.LogCapture;
import com.iotmining.services.notification.push.support.Tokens;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The push endpoints over HTTP with the real access rules; storage is replaced. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "iiotedge.notification.push.enabled=true")
@ActiveProfiles("test")
class PushApiTest {

    /** Not the constant of the older endpoints: the push endpoints use the configured key. */
    private static final String SECRET = Tokens.newSecret();
    private static final Tokens TOKENS = new Tokens(SECRET);

    private static final UUID USER = UUID.randomUUID();
    private static final UUID TENANT = UUID.randomUUID();
    private static final UUID PHONE = UUID.randomUUID();
    private static final String PHONE_TOKEN = "0123456789abcdef".repeat(4); // gitleaks:allow

    private static final String DEVICE_PATH = "/api/notifications/push/devices/" + PHONE;
    private static final String PREFERENCES_PATH = "/api/notifications/push/preferences";
    private static final String READ_ALL_PATH = "/api/notifications/push/read-all";
    private static final String INTERNAL_PATH = "/api/notifications/internal/push/users/" + USER + "/installations";

    @LocalServerPort
    private int port;

    @Autowired
    private PushStatus status;

    @MockitoBean
    private InstallationRepository installations;

    @MockitoBean
    private PreferenceRepository preferences;

    @MockitoBean
    private DeliveryClaims claims;

    private final HttpClient http = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) {
        registry.add("jwt.secret", () -> SECRET);
    }

    @BeforeEach
    void setUp() {
        status.setStarted(true);
    }

    private static String registration(String extra) {
        return "{\"platform\":\"ios\",\"token\":\"" + PHONE_TOKEN + "\"" + extra + "}";
    }

    private HttpResponse<String> call(String method, String path, String token, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** As the app does on the phone, after its user signed in. */
    private HttpResponse<String> asUser(String method, String path, String body) throws Exception {
        return call(method, path, TOKENS.mobile(USER, TENANT, PHONE), body);
    }

    private static String tokenFor(String path) {
        return path.contains("/internal/") ? TOKENS.internal() : TOKENS.mobile(USER, TENANT, PHONE);
    }

    private static JsonNode json(HttpResponse<String> response) {
        return PushJson.read(response.body().getBytes(StandardCharsets.UTF_8)).orElseThrow();
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("content-type")).hasValueSatisfying(type ->
                assertThat(type).startsWith("application/problem+json"));
        JsonNode problem = json(response);
        assertThat(problem.path("status").asInt()).isEqualTo(status);
        assertThat(problem.path("code").asText()).isEqualTo(code);
        assertThat(problem.path("type").asText()).startsWith("https://");
        assertThat(problem.path("title").asText()).isNotEmpty();
        assertThat(problem.path("detail").asText()).isNotEmpty();
        assertThat(problem.path("correlationId").asText()).isNotEmpty();
    }

    @Test
    void registersThePhoneForTheUserOfTheToken() throws Exception {
        HttpResponse<String> response = asUser("PUT",
                "/api/notifications/push/devices/" + PHONE.toString().toUpperCase(),
                registration(",\"tenantId\":\"" + UUID.randomUUID() + "\",\"userId\":\"" + UUID.randomUUID()
                        + "\",\"environment\":\"dev\",\"timezone\":\"Asia/Kolkata\""));

        assertThat(response.statusCode()).isEqualTo(204);
        assertThat(response.body()).isEmpty();
        verify(installations).register(PHONE, USER, TENANT, new Registration(Platform.IOS, true,
                new DeviceToken(PHONE_TOKEN), null, null, "Asia/Kolkata"), 20);
    }

    @Test
    void aConflictWithAnotherRegistrationIsTriedOnceMore() throws Exception {
        doThrow(new DuplicateKeyException("token")).doNothing()
                .when(installations).register(any(), any(), any(), any(), anyInt());
        assertThat(asUser("PUT", DEVICE_PATH, registration("")).statusCode()).isEqualTo(204);
        verify(installations, times(2)).register(eq(PHONE), any(), any(), any(), anyInt());
    }

    @Test
    void onlyTheAppSignedInOnThatPhoneRegistersIt() throws Exception {
        String user = USER.toString();
        String tenant = TENANT.toString();
        String phone = PHONE.toString();
        for (String token : new String[]{
                TOKENS.user(USER, TENANT),
                TOKENS.mobile(USER, TENANT, UUID.randomUUID()),
                TOKENS.sign(Tokens.builder().claim("userId", user).claim("tenantId", tenant).claim("client", "mobile")),
                TOKENS.sign(Tokens.builder().claim("userId", user).claim("tenantId", tenant).claim("did", phone)),
                TOKENS.sign(Tokens.builder().claim("userId", user).claim("tenantId", tenant).claim("client", "web")
                        .claim("did", phone)),
                TOKENS.sign(Tokens.builder().claim("userId", user).claim("tenantId", tenant).claim("client", "mobile")
                        .claim("did", "phone-1")),
                TOKENS.sign(Tokens.builder().claim("userId", user).claim("tenantId", tenant).claim("client", "mobile")
                        .claim("did", 7))}) {
            assertProblem(call("PUT", DEVICE_PATH, token, registration("")), 403, "FORBIDDEN");
        }
        verifyNoInteractions(installations);
    }

    @Test
    void anotherUserSigningInOnTheSamePhoneTakesItOver() throws Exception {
        UUID nextUser = UUID.randomUUID();
        UUID nextTenant = UUID.randomUUID();
        assertThat(call("PUT", DEVICE_PATH, TOKENS.mobile(nextUser, nextTenant, PHONE), registration(""))
                .statusCode()).isEqualTo(204);
        verify(installations).register(eq(PHONE), eq(nextUser), eq(nextTenant), any(), eq(20));
    }

    @Test
    void anySignInOfTheUserRemovesAPhoneOfThatUser() throws Exception {
        assertThat(asUser("DELETE", DEVICE_PATH, "").statusCode()).isEqualTo(204);
        assertThat(call("DELETE", DEVICE_PATH, TOKENS.user(USER, TENANT), "").statusCode()).isEqualTo(204);
        assertThat(call("DELETE", DEVICE_PATH, TOKENS.mobile(USER, TENANT, UUID.randomUUID()), "").statusCode())
                .isEqualTo(204);
        verify(installations, times(3)).delete(USER, PHONE, null);
    }

    @Test
    void theOtherEndpointsTakeAnySignInOfTheUser() throws Exception {
        when(preferences.find(USER)).thenReturn(PushPreferences.DEFAULTS);
        assertThat(call("GET", PREFERENCES_PATH, TOKENS.user(USER, TENANT), "").statusCode()).isEqualTo(200);
        assertThat(call("POST", READ_ALL_PATH, TOKENS.user(USER, TENANT), "").statusCode()).isEqualTo(204);
        verify(claims).resetBadge(USER);
    }

    @Test
    void metricsAreServedToDirectConnectionsFromTheConfiguredAddresses() throws Exception {
        assertThat(call("GET", "/actuator/prometheus", null, "").body()).contains("push_ready");
        assertThat(call("GET", "/actuator/info", null, "").statusCode()).isEqualTo(200);
    }

    @ParameterizedTest
    @CsvSource({
            "/actuator/prometheus, X-Forwarded-For, 127.0.0.1",
            "/actuator/info,       X-Forwarded-For, 127.0.0.1",
            "/actuator/prometheus, Forwarded,       for=127.0.0.1",
            "/actuator/prometheus, X-Real-IP,       127.0.0.1",
            "/actuator/prometheus, X-Forwarded-Host, localhost"})
    void metricsAreNotServedThroughAProxy(String path, String header, String value) throws Exception {
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header(header, value).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertProblem(response, 403, "FORBIDDEN");
        assertThat(response.body()).doesNotContain("push_ready");
    }

    @Test
    void healthStaysAsItWas() throws Exception {
        int direct = call("GET", "/actuator/health", null, "").statusCode();
        HttpResponse<String> proxied = http.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/actuator/health"))
                .header("X-Forwarded-For", "203.0.113.9").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(direct).isIn(200, 503);
        assertThat(proxied.statusCode()).isEqualTo(direct);
    }

    @Test
    void returnsAndReplacesThePreferences() throws Exception {
        when(preferences.find(USER)).thenReturn(PushPreferences.DEFAULTS);
        HttpResponse<String> defaults = asUser("GET", PREFERENCES_PATH, "");
        assertThat(defaults.statusCode()).isEqualTo(200);
        assertThat(defaults.headers().firstValue("content-type")).contains("application/json");
        assertThat(json(defaults).path("enabled").asBoolean()).isTrue();
        assertThat(json(defaults).path("kinds").path("motion").asBoolean(true)).isFalse();
        assertThat(json(defaults).path("quietHours").isNull()).isTrue();

        HttpResponse<String> stored = asUser("PUT", PREFERENCES_PATH, """
                {"enabled":false,"kinds":{"motion":true},"quietHours":{"start":"22:00","end":"07:00","tz":"UTC"},
                 "tenantId":"%s"}""".formatted(UUID.randomUUID()));
        assertThat(stored.statusCode()).isEqualTo(200);
        assertThat(json(stored).path("quietHours").path("allowCritical").asBoolean()).isTrue();
        ArgumentCaptor<PushPreferences> saved = ArgumentCaptor.captor();
        verify(preferences).save(eq(USER), eq(TENANT), saved.capture());
        assertThat(saved.getValue().enabled()).isFalse();
        assertThat(saved.getValue().kinds()).containsEntry(EventKind.MOTION, true).containsEntry(EventKind.AI, true);
    }

    @Test
    void setsTheBadgeToZero() throws Exception {
        assertThat(asUser("POST", READ_ALL_PATH, "").statusCode()).isEqualTo(204);
        verify(claims).resetBadge(USER);
    }

    @Test
    void otherServicesRemovePhones() throws Exception {
        assertThat(call("DELETE", INTERNAL_PATH + "/" + PHONE, TOKENS.internal(), "").statusCode()).isEqualTo(204);
        verify(installations).delete(USER, PHONE, null);
        assertThat(call("DELETE", INTERNAL_PATH, TOKENS.internal(), "").statusCode()).isEqualTo(204);
        verify(installations).deleteAll(USER, null);
        assertProblem(call("DELETE", INTERNAL_PATH.replace(USER.toString(), "me"), TOKENS.internal(), ""), 400,
                "MALFORMED_REQUEST");
    }

    @Test
    void otherServicesNeedATokenThatExpiresSoon() throws Exception {
        assertProblem(call("DELETE", INTERNAL_PATH, TOKENS.internalWithoutExpiry(), ""), 401, "UNAUTHENTICATED");
        assertProblem(call("DELETE", INTERNAL_PATH, TOKENS.internal("notification-service", Duration.ofHours(1)), ""),
                403, "FORBIDDEN");
        verifyNoInteractions(installations);
        assertThat(call("DELETE", INTERNAL_PATH, TOKENS.internal("notification-service", Duration.ofMinutes(10)), "")
                .statusCode()).isEqualTo(204);
    }

    @Test
    void otherServicesRemoveOnlyPhonesRegisteredBeforeAnInstant() throws Exception {
        Instant before = Instant.ofEpochMilli(1_790_000_000_123L);
        assertThat(call("DELETE", INTERNAL_PATH + "/" + PHONE + "?registeredBefore=1790000000123", TOKENS.internal(),
                "").statusCode()).isEqualTo(204);
        verify(installations).delete(USER, PHONE, before);
        assertThat(call("DELETE", INTERNAL_PATH + "?registeredBefore=1790000000123", TOKENS.internal(), "")
                .statusCode()).isEqualTo(204);
        verify(installations).deleteAll(USER, before);

        assertThat(call("DELETE", INTERNAL_PATH + "?registeredBefore=0", TOKENS.internal(), "").statusCode())
                .isEqualTo(204);
        verify(installations).deleteAll(USER, Instant.EPOCH);
        assertThat(call("DELETE", INTERNAL_PATH + "?registeredBefore=" + Long.MAX_VALUE, TOKENS.internal(), "")
                .statusCode()).isEqualTo(204);
        verify(installations).deleteAll(USER, Instant.parse("9999-12-31T23:59:59.999Z"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "-1", "''", "abc", "1.5", "+1", "1e3", "0x10", "%201", "1%20", "9223372036854775808",
            "99999999999999999999", "1&registeredBefore=2"})
    void anInstantThatIsNotANonNegativeNumberOfMillisecondsIsRefused(String value) throws Exception {
        for (String path : new String[]{INTERNAL_PATH, INTERNAL_PATH + "/" + PHONE}) {
            assertProblem(call("DELETE", path + "?registeredBefore=" + value, TOKENS.internal(), ""), 400,
                    "MALFORMED_REQUEST");
        }
        verifyNoInteractions(installations);
    }

    static Stream<Arguments> endpoints() {
        return Stream.of(
                Arguments.of("PUT", DEVICE_PATH, registration("")),
                Arguments.of("DELETE", DEVICE_PATH, ""),
                Arguments.of("GET", PREFERENCES_PATH, ""),
                Arguments.of("PUT", PREFERENCES_PATH, "{\"enabled\":true}"),
                Arguments.of("POST", READ_ALL_PATH, ""),
                Arguments.of("DELETE", INTERNAL_PATH, ""),
                Arguments.of("DELETE", INTERNAL_PATH + "/" + PHONE, ""));
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    void withoutAValidTokenNothingIsDone(String method, String path, String body) throws Exception {
        Tokens otherKey = new Tokens(Tokens.newSecret());
        Tokens olderKey = new Tokens(Tokens.serviceSecret());
        String expired = TOKENS.sign(Tokens.builder().claim("userId", USER.toString())
                .claim("tenantId", TENANT.toString()).expiration(Date.from(Instant.now().minusSeconds(5))));
        String endless = TOKENS.sign(Tokens.builder().claim("userId", USER.toString())
                .claim("tenantId", TENANT.toString()).expiration(null));
        String unsigned = Tokens.builder().claim("userId", USER.toString())
                .claim("tenantId", TENANT.toString()).compact();

        for (String token : new String[]{null, "", "x.y.z", expired, endless, unsigned, otherKey.user(USER, TENANT),
                otherKey.internal(), olderKey.user(USER, TENANT), olderKey.internal()}) {
            assertProblem(call(method, path, token, body), 401, "UNAUTHENTICATED");
        }
        verifyNoInteractions(installations, preferences, claims);
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    void aTokenOfTheOtherKindIsRefused(String method, String path, String body) throws Exception {
        String other = path.contains("/internal/") ? TOKENS.user(USER, TENANT) : TOKENS.internal();
        String internalWithUser = TOKENS.sign(Tokens.builder().claim("scope", "internal")
                .claim("userId", USER.toString()).claim("tenantId", TENANT.toString()));
        String withoutTenant = TOKENS.sign(Tokens.builder().claim("userId", USER.toString()));
        String wrongTenant = TOKENS.sign(Tokens.builder().claim("userId", USER.toString()).claim("tenantId", "acme"));

        for (String token : new String[]{other, internalWithUser, withoutTenant, wrongTenant,
                TOKENS.internal("tenant-service")}) {
            assertProblem(call(method, path, token, body), 403, "FORBIDDEN");
        }
        verifyNoInteractions(installations, preferences, claims);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "/api/notifications/push/devices/1-1-1-1-1 | {}",
            "DEVICE                                    | not json",
            "DEVICE                                    | ''",
            "DEVICE                                    | []",
            "DEVICE                                    | {\"platform\":{}}",
            "/api/notifications/push/preferences       | {\"enabled\":1}",
            "/api/notifications/push/preferences       | {\"enabled\":true} {}"})
    void aRequestThatCannotBeReadIsRefused(String path, String body) throws Exception {
        assertProblem(asUser("PUT", path.replace("DEVICE", DEVICE_PATH), body), 400, "MALFORMED_REQUEST");
        verifyNoInteractions(installations, preferences);
    }

    @Test
    void aVeryLargeRequestIsRefused() throws Exception {
        assertProblem(asUser("PUT", DEVICE_PATH, registration(",\"x\":\"" + "x".repeat(70_000) + "\"")), 400,
                "MALFORMED_REQUEST");
        verifyNoInteractions(installations);
    }

    @Test
    void namesInvalidFields() throws Exception {
        HttpResponse<String> response = asUser("PUT", DEVICE_PATH,
                "{\"platform\":\"ios\",\"token\":\"short\",\"timezone\":\"Nowhere\"}");
        assertProblem(response, 422, "VALIDATION_FAILED");
        assertThat(json(response).path("errors").findValuesAsText("pointer")).containsExactly("/token", "/timezone");

        HttpResponse<String> quiet = asUser("PUT", PREFERENCES_PATH,
                "{\"enabled\":true,\"quietHours\":{\"start\":\"22:00\",\"end\":\"22:00\",\"tz\":\"UTC\"}}");
        assertProblem(quiet, 422, "VALIDATION_FAILED");
        assertThat(json(quiet).path("errors").findValuesAsText("pointer")).containsExactly("/quietHours/end");
        verifyNoInteractions(installations, preferences);
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    void answers503WhileItStarts(String method, String path, String body) throws Exception {
        status.setStarted(false);
        HttpResponse<String> response = call(method, path, tokenFor(path), body);
        assertProblem(response, 503, "UPSTREAM_UNAVAILABLE");
        assertThat(response.headers().firstValue("retry-after")).contains("30");
        verifyNoInteractions(installations, preferences, claims);
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    void answers503WithoutStorage(String method, String path, String body) throws Exception {
        DataAccessResourceFailureException down = new DataAccessResourceFailureException("host db.example.com is down");
        doThrow(down).when(installations).register(any(), any(), any(), any(), anyInt());
        doThrow(down).when(installations).delete(any(), any(), any());
        doThrow(down).when(installations).deleteAll(any(), any());
        doThrow(down).when(preferences).find(any());
        doThrow(down).when(preferences).save(any(), any(), any());
        doThrow(down).when(claims).resetBadge(any());

        HttpResponse<String> response = call(method, path, tokenFor(path), body);

        assertProblem(response, 503, "UPSTREAM_UNAVAILABLE");
        assertThat(response.body()).doesNotContain("example.com");
    }

    @Test
    void anUnexpectedErrorShowsNoDetails() throws Exception {
        when(preferences.find(any())).thenThrow(new IllegalStateException("db.example.com"));
        HttpResponse<String> response = asUser("GET", PREFERENCES_PATH, "");
        assertProblem(response, 500, "INTERNAL");
        assertThat(response.body()).doesNotContain("example.com", "IllegalState");
    }

    @Test
    void noLogShowsAPhoneToken() throws Exception {
        String text;
        try (LogCapture log = new LogCapture()) {
            asUser("PUT", DEVICE_PATH, registration(""));
            asUser("PUT", DEVICE_PATH, registration(",\"timezone\":\"Nowhere\""));
            asUser("PUT", DEVICE_PATH, registration(",\"timezone\":7"));
            asUser("PUT", DEVICE_PATH, registration("").replace("}", ""));
            asUser("PUT", PREFERENCES_PATH, registration(""));
            call("PUT", DEVICE_PATH, null, registration(""));
            doThrow(new DataIntegrityViolationException("Failing row contains (" + PHONE_TOKEN + ")"))
                    .when(installations).register(any(), any(), any(), any(), anyInt());
            assertProblem(asUser("PUT", DEVICE_PATH, registration("")), 503, "UPSTREAM_UNAVAILABLE");
            text = log.text();
        }
        assertThat(text).contains("token=***abcdef", "Push storage failed: DataIntegrityViolationException");
        assertThat(text.lines().filter(line -> line.contains("9abcdef"))).as("lines that show more of the token")
                .isEmpty();
    }
}
