package com.iotmining.services.notification.push.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.iotmining.services.notification.push.PushProperties;
import com.iotmining.services.notification.push.application.PushJson;
import com.iotmining.services.notification.push.application.PushProvider;
import com.iotmining.services.notification.push.domain.Installation;
import com.iotmining.services.notification.push.domain.PushMessage;
import com.iotmining.services.notification.push.domain.SendResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.OptionalInt;
import java.util.concurrent.Executor;

/** Sends alerts to Android phones through the FCM HTTP v1 API. */
public class FcmClient implements PushProvider {

    private static final Logger log = LoggerFactory.getLogger(FcmClient.class);
    private static final int MAX_PAYLOAD = 4096;
    /** Google: never retry sooner than 10 s. */
    static final Duration LEAST_WAIT = Duration.ofSeconds(10);
    /** Google: after a 429, back off from at least 60 s. */
    static final Duration QUOTA_WAIT = Duration.ofSeconds(60);

    private final ProviderHttp http;
    private final Clock clock;
    private final FcmAccessTokens tokens;
    private final URI endpoint;

    public FcmClient(PushProperties.Fcm settings, ProviderHttp http, Clock clock, Executor executor) {
        this.http = http;
        this.clock = clock;
        FcmAccessTokens accessTokens = readAccount(settings, executor);
        String projectId = settings.projectId().isBlank() && accessTokens != null
                ? accessTokens.projectId() : settings.projectId();
        boolean usable = accessTokens != null && projectId != null && projectId.matches("[a-z0-9:.-]{1,100}");
        if (accessTokens != null && !usable) {
            log.error("FCM_PROJECT_ID is not a project id; Android phones get no alerts");
        }
        this.tokens = usable ? accessTokens : null;
        this.endpoint = usable
                ? URI.create(settings.url() + "/v1/projects/" + projectId + "/messages:send") : null;
    }

    public boolean isConfigured() {
        return tokens != null;
    }

    @Override
    public SendResult send(Installation installation, PushMessage message, OptionalInt badge)
            throws InterruptedException {
        if (!isConfigured()) {
            return SendResult.failed("FCM is not configured");
        }
        byte[] body = payload(installation, message, clock.instant());
        String token;
        try {
            token = tokens.current();
        } catch (IOException e) {
            return SendResult.retryable("no access token", LEAST_WAIT);
        }
        try {
            HttpResponse<byte[]> response = http.send(request(body, token));
            if (response.statusCode() == 401) {
                String renewed;
                try {
                    renewed = tokens.renew(token);
                } catch (IOException e) {
                    return SendResult.authFailed("no access token");
                }
                if (renewed.equals(token)) {
                    // The same request with the same credential would be refused again.
                    return result(response, message);
                }
                response = http.send(request(body, renewed));
            }
            return result(response, message);
        } catch (IOException e) {
            SendResult failure = Attempts.failure(e);
            return failure.retryable() ? SendResult.retryable(failure.reason(), LEAST_WAIT) : failure;
        }
    }

    private HttpRequest request(byte[] body, String token) {
        return HttpRequest.newBuilder(endpoint)
                .header("authorization", "Bearer " + token)
                .header("content-type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
    }

    /** @param now the time of the attempt; the alert keeps its original expiry */
    static byte[] payload(Installation installation, PushMessage message, Instant now) {
        byte[] body = write(installation, message, now);
        return body.length - installation.token().value().length() <= MAX_PAYLOAD
                ? body : write(installation, message.withSnapshotUrl(null), now);
    }

    private static byte[] write(Installation installation, PushMessage message, Instant now) {
        ObjectNode root = PushJson.object();
        ObjectNode target = root.putObject("message");
        target.put("token", installation.token().value());
        target.putObject("notification")
                .put("title", message.title()).put("body", message.body(installation.timezone()));
        ObjectNode data = target.putObject("data");
        message.data().forEach(data::put);
        ObjectNode android = target.putObject("android");
        android.put("collapse_key", message.collapseId());
        android.put("priority", message.severity().urgent() ? "HIGH" : "NORMAL");
        android.put("ttl", Math.max(1, Duration.between(now, message.expiresAt()).toSeconds()) + "s");
        ObjectNode notification = android.putObject("notification");
        notification.put("channel_id", message.kind().channel());
        notification.put("tag", message.collapseId());
        if (message.snapshotUrl() != null) {
            notification.put("image", message.snapshotUrl());
        }
        return PushJson.bytes(root);
    }

    private SendResult result(HttpResponse<byte[]> response, PushMessage message) {
        int status = response.statusCode();
        JsonNode body = PushJson.read(response.body()).orElseGet(PushJson::object);
        if (status / 100 == 2) {
            String name = body.path("name").asText("");
            return SendResult.sent(name.substring(name.lastIndexOf('/') + 1));
        }
        String code = errorCode(body);
        String reason = code == null ? "status " + status : code;
        if ("UNREGISTERED".equals(code)) {
            return SendResult.invalidToken(reason, null);
        }
        if (status == 401 || (status == 403 && !"SENDER_ID_MISMATCH".equals(code))) {
            return SendResult.authFailed(reason);
        }
        if (Attempts.isTemporary(status)) {
            Duration least = status == 429 ? QUOTA_WAIT : LEAST_WAIT;
            return SendResult.retryable(reason, Attempts.atLeast(Attempts.retryAfter(response, clock, message.expiresAt()), least));
        }
        return status >= 500 ? SendResult.unknown(reason) : SendResult.rejected(reason);
    }

    /** The FCM code is in the details; the status of the error itself is a general one. */
    private static String errorCode(JsonNode body) {
        for (JsonNode detail : body.path("error").path("details")) {
            String code = detail.path("errorCode").asText("");
            if (code.matches("[A-Z_]{1,40}")) {
                return code;
            }
        }
        String status = body.path("error").path("status").asText("");
        return status.matches("[A-Z_]{1,40}") && !"UNREGISTERED".equals(status) ? status : null;
    }

    private static FcmAccessTokens readAccount(PushProperties.Fcm settings, Executor executor) {
        if (settings.serviceAccountB64().isBlank()) {
            return null;
        }
        try {
            return new FcmAccessTokens(Base64.getMimeDecoder().decode(settings.serviceAccountB64()), executor);
        } catch (IOException | RuntimeException e) {
            log.error("FCM_SERVICE_ACCOUNT_B64 is not a service account ({}); Android phones get no alerts",
                    e.getClass().getSimpleName());
            return null;
        }
    }
}
