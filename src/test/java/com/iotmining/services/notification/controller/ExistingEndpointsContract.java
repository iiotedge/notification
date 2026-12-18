package com.iotmining.services.notification.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.iotmining.services.notification.push.application.PushJson;
import com.iotmining.services.notification.push.support.FakeSmtpServer;
import com.iotmining.services.notification.push.support.LogCapture;
import com.iotmining.services.notification.push.support.Tokens;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** What the callers of the endpoints outside the push module rely on, whether push is switched on or not. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
abstract class ExistingEndpointsContract {

    private static final String PHONE_TOKEN = "fcm:" + "0123456789abcdefghij".repeat(6);
    /** The configured signing key: a new one for every run, so nothing may rely on a key written in the code. */
    static final String KEY = Tokens.newSecret();
    private static final Tokens TOKENS = new Tokens(KEY);
    /** Signed with the key of the development profile, which the service used before its key became configurable. */
    private static final Tokens OLD_KEY = new Tokens(Tokens.serviceSecret());
    private static final FakeSmtpServer MAIL = new FakeSmtpServer();

    @LocalServerPort
    private int port;

    private final HttpClient http = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) {
        registry.add("jwt.secret", () -> KEY);
        registry.add("spring.mail.port", MAIL::port);
    }

    @BeforeEach
    void setUp() {
        MAIL.mails.clear();
    }

    private static String email(String code) {
        return """
                {"type":"EMAIL","sourceApp":"auth-service","priority":"HIGH",
                 "payload":{"to":"user@example.com","subject":"Your code","body":"Code: %s","html":false}}"""
                .formatted(code);
    }

    final HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postInternal(String token) throws Exception {
        return post("/api/notifications/internal/send", email("482913"), "Authorization", "Bearer " + token,
                "X-Prospect-ID", UUID.randomUUID().toString());
    }

    private static JsonNode json(HttpResponse<String> response) {
        return PushJson.read(response.body().getBytes(StandardCharsets.UTF_8)).orElseThrow();
    }

    @Test
    void internalSendDeliversALoginCode() throws Exception {
        HttpResponse<String> response = postInternal(TOKENS.internal());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(json(response).path("success").asBoolean()).isTrue();
        assertThat(json(response).path("data").path("delivered").asBoolean()).isTrue();
        assertThat(json(response).path("data").path("channel").asText()).isEqualTo("EMAIL");
        assertThat(MAIL.mails).singleElement().asString()
                .contains("To: user@example.com", "Subject: Your code", "Code: 482913");
    }

    @Test
    void internalSendRefusesOtherCallers() throws Exception {
        Tokens otherKey = new Tokens(Tokens.newSecret());
        assertThat(post("/api/notifications/internal/send", email("1")).statusCode()).isEqualTo(403);
        assertThat(postInternal(otherKey.internal()).statusCode()).isEqualTo(403);
        assertThat(postInternal(TOKENS.internal("tenant-service")).statusCode()).isEqualTo(403);
        assertThat(postInternal(TOKENS.user(UUID.randomUUID(), UUID.randomUUID())).statusCode()).isEqualTo(403);
        assertThat(MAIL.mails).isEmpty();
    }

    @Test
    void internalSendTakesTheTokensThatAuthServiceIssues() throws Exception {
        assertThat(postInternal(TOKENS.internal("notification-service", Duration.ofMinutes(10))).statusCode())
                .as("login codes: 10 minutes").isEqualTo(200);
        assertThat(postInternal(TOKENS.internalWithoutExpiry()).statusCode()).isEqualTo(403);
        assertThat(postInternal(TOKENS.internal("notification-service", Duration.ofHours(1))).statusCode())
                .isEqualTo(403);
        assertThat(MAIL.mails).hasSize(1);
    }

    @Test
    void tokensSignedWithTheOldKeyAreRefusedEverywhere() throws Exception {
        assertThat(postInternal(OLD_KEY.internal()).statusCode()).isEqualTo(403);

        String user = UUID.randomUUID().toString();
        HttpResponse<String> send = post("/api/notifications/send", email("1"),
                "Authorization", "Bearer " + OLD_KEY.user(UUID.fromString(user), UUID.randomUUID()));
        assertThat(send.statusCode()).isEqualTo(401);

        assertThat(socketRefuses(OLD_KEY.user(UUID.randomUUID(), UUID.randomUUID()))).isTrue();
        assertThat(MAIL.mails).isEmpty();
    }

    /**
     * @return whether the notification WebSocket closes a connection opened with this token, rather than answering
     */
    private boolean socketRefuses(String token) throws Exception {
        int answered = 0;
        CompletableFuture<Integer> outcome = new CompletableFuture<>();
        WebSocket socket = null;
        try {
            socket = http.newWebSocketBuilder().buildAsync(URI.create("ws://localhost:" + port
                            + "/ws/notifications?token=" + token),
                    new WebSocket.Listener() {
                        @Override
                        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                            outcome.complete(answered);
                            return null;
                        }

                        @Override
                        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                            outcome.complete(statusCode);
                            return null;
                        }
                    }).get(5, TimeUnit.SECONDS);
            socket.sendText("hello", true);
        } catch (ExecutionException e) {
            outcome.complete(-1);
        }
        int result = outcome.get(5, TimeUnit.SECONDS);
        if (socket != null) {
            socket.abort();
        }
        assertThat(result).as("closed as not acceptable, refused, or answered").isIn(1003, -1, answered);
        return result != answered;
    }

    /** Signed with the configured key and naming a user, but not a user's access token. */
    private static String internalTokenFor(String audience, UUID user) {
        return TOKENS.sign(Jwts.builder().subject("internal-test").issuer("auth-service").claim("scope", "internal")
                .claim("aud", audience).claim("userId", user.toString())
                .expiration(Date.from(Instant.now().plus(Duration.ofMinutes(5)))));
    }

    private static String userTokenWithoutExpiry(UUID user) {
        return TOKENS.sign(Jwts.builder().subject("someone").claim("userId", user.toString())
                .claim("tenantId", UUID.randomUUID().toString()));
    }

    @Test
    void theWebSocketTakesOnlyUsersAccessTokens() throws Exception {
        UUID user = UUID.randomUUID();
        assertThat(socketRefuses(internalTokenFor("tenant-management-service", user))).as("for another service")
                .isTrue();
        assertThat(socketRefuses(internalTokenFor("notification-service", user))).as("for this service").isTrue();
        assertThat(socketRefuses(userTokenWithoutExpiry(user))).as("without expiry").isTrue();
        assertThat(socketRefuses(TOKENS.mobile(user, UUID.randomUUID(), UUID.randomUUID()))).as("of the app")
                .isFalse();
    }

    /** Signed with the configured key, with an expiry and without a usable user. */
    private static String userTokenWithUserId(Object userId) {
        return TOKENS.sign(Tokens.builder().claim("tenantId", UUID.randomUUID().toString()).claim("userId", userId));
    }

    @Test
    void theWebSocketRefusesATokenWithoutAUsableUser() throws Exception {
        try (LogCapture log = new LogCapture()) {
            assertThat(socketRefuses(TOKENS.sign(Tokens.builder().claim("tenantId", UUID.randomUUID().toString()))))
                    .as("no userId").isTrue();
            assertThat(socketRefuses(userTokenWithUserId("user-from-the-token"))).as("not a UUID").isTrue();
            assertThat(socketRefuses(userTokenWithUserId(42))).as("not a text").isTrue();
            assertThat(log.text()).doesNotContain("user-from-the-token");
        }
    }

    @Test
    void sendTakesOnlyUsersAccessTokens() throws Exception {
        UUID user = UUID.randomUUID();
        String body = email("1").replace("{\"type\"", "{\"userId\":\"" + user + "\",\"type\"");
        for (String token : List.of(internalTokenFor("tenant-management-service", user),
                internalTokenFor("notification-service", user), userTokenWithoutExpiry(user))) {
            HttpResponse<String> response = post("/api/notifications/send", body, "Authorization", "Bearer " + token);
            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(json(response).path("error").asText()).isEqualTo("Invalid JWT");
        }
        assertThat(MAIL.mails).isEmpty();
    }

    /** The server drops the spaces after {@code Bearer}, so these requests carry no token at all. */
    @Test
    void anEmptyBearerTokenIsAClientError() throws Exception {
        for (String header : List.of("Bearer ", "Bearer    ", "Bearer \t ")) {
            HttpResponse<String> send = post("/api/notifications/send", email("1"), "Authorization", header);
            assertThat(send.statusCode()).as("send, %s", header.length()).isEqualTo(400);
            assertThat(json(send).path("error").asText())
                    .isEqualTo("Missing X-User-ID header or valid Bearer token");

            HttpResponse<String> internal = post("/api/notifications/internal/send", email("1"),
                    "Authorization", header, "X-Prospect-ID", UUID.randomUUID().toString());
            assertThat(internal.statusCode()).as("internal send, as without a token, %s", header.length())
                    .isEqualTo(403);
        }
        assertThat(MAIL.mails).isEmpty();
    }

    @Test
    void refusalsOfSendAreJsonWithAFixedMessage() throws Exception {
        String caller = "x\", \"admin\": true, \"y\": \"<b>";
        HttpResponse<String> badUser = post("/api/notifications/send", email("1"), "X-User-ID", caller);
        assertThat(badUser.statusCode()).isEqualTo(400);
        assertThat(json(badUser).properties()).singleElement()
                .satisfies(error -> assertThat(error.getKey()).isEqualTo("error"));
        assertThat(json(badUser).path("error").asText()).isEqualTo("Invalid UUID format for userId");
        assertThat(badUser.body()).doesNotContain("admin", "<b>");

        HttpResponse<String> badToken = post("/api/notifications/send", email("1"),
                "Authorization", "Bearer eyJhbGciOiJIUzI1NiJ9.eyJ1c2VySWQiOiJ4In0.c2ln\"admin");
        assertThat(badToken.statusCode()).isEqualTo(401);
        assertThat(json(badToken).path("error").asText()).isEqualTo("Invalid JWT");
        assertThat(badToken.body()).doesNotContain("admin", "signature", "JWT signature");
        assertThat(MAIL.mails).isEmpty();
    }

    @Test
    void sendTakesTheUserFromATokenSignedWithTheConfiguredKey() throws Exception {
        UUID user = UUID.randomUUID();
        HttpResponse<String> response = post("/api/notifications/send",
                email("1").replace("{\"type\"", "{\"userId\":\"" + user + "\",\"type\""),
                "Authorization", "Bearer " + TOKENS.user(user, UUID.randomUUID()));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(json(response).path("data").path("delivered").asBoolean()).isTrue();
    }

    @Test
    void sendDeliversAnEmail() throws Exception {
        String user = UUID.randomUUID().toString();
        HttpResponse<String> response = post("/api/notifications/send",
                email("1").replace("{\"type\"", "{\"userId\":\"" + user + "\",\"type\""), "X-User-ID", user);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(json(response).path("data").path("delivered").asBoolean()).isTrue();
        assertThat(MAIL.mails).hasSize(1);
    }

    @Test
    void sendNeedsAUserAndAType() throws Exception {
        assertThat(post("/api/notifications/send", "{}").statusCode()).isEqualTo(400);

        HttpResponse<String> response = post("/api/notifications/send", "{\"payload\":{\"deviceToken\":\""
                + PHONE_TOKEN + "\"}}", "X-User-ID", UUID.randomUUID().toString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(json(response).path("success").asBoolean()).isFalse();
    }

    @Test
    void sendDoesNotClaimToHaveDeliveredAPushAndDoesNotShowItsToken() throws Exception {
        String user = UUID.randomUUID().toString();
        String payload = "\"payload\":{\"deviceToken\":\"" + PHONE_TOKEN + "\",\"title\":\"t\",\"message\":\"m\"}}";
        try (LogCapture log = new LogCapture()) {
            HttpResponse<String> response = post("/api/notifications/send",
                    "{\"type\":\"PUSH\",\"userId\":\"" + user + "\"," + payload, "X-User-ID", user);
            post("/api/notifications/send", "{" + payload, "X-User-ID", user);

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(json(response).path("data").path("delivered").asBoolean()).isFalse();
            assertThat(json(response).path("data").path("channel").asText()).isEqualTo("PUSH");
            String ours = log.text().lines().filter(line -> line.contains("com.iotmining"))
                    .reduce("", (all, line) -> all + line + "\n");
            assertThat(ours).contains("***efghij", "Request body", "Missing 'type'").doesNotContain("defghij");
        }
    }

    @Test
    void theNotificationWebSocketAnswers() throws Exception {
        CompletableFuture<String> answer = new CompletableFuture<>();
        WebSocket socket = http.newWebSocketBuilder().buildAsync(URI.create("ws://localhost:" + port
                + "/ws/notifications?token=" + TOKENS.user(UUID.randomUUID(), UUID.randomUUID())),
                new WebSocket.Listener() {
                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        answer.complete(data.toString());
                        return null;
                    }
                }).get(5, TimeUnit.SECONDS);
        socket.sendText("hello", true);
        assertThat(answer.get(5, TimeUnit.SECONDS)).isEqualTo("Echo: hello");
        socket.abort();
    }

    @Test
    void theHealthEndpointAnswersWithoutTheDatabase() throws Exception {
        assertThat(get("/actuator/health/liveness").statusCode()).isEqualTo(200);
        assertThat(get("/actuator/health").body()).doesNotContain("\"db\"");
    }
}
