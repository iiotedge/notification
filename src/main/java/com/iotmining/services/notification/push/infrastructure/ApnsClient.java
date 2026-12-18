package com.iotmining.services.notification.push.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.iotmining.services.notification.push.PushProperties;
import com.iotmining.services.notification.push.application.PushJson;
import com.iotmining.services.notification.push.application.PushProvider;
import com.iotmining.services.notification.push.domain.Installation;
import com.iotmining.services.notification.push.domain.PushMessage;
import com.iotmining.services.notification.push.domain.SendResult;
import io.jsonwebtoken.Jwts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.interfaces.ECKey;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.OptionalInt;
import java.util.Set;

/** Sends alerts to iPhones through the APNs provider API. */
public class ApnsClient implements PushProvider {

    private static final Logger log = LoggerFactory.getLogger(ApnsClient.class);
    private static final int MAX_PAYLOAD = 4096;
    private static final Duration TOKEN_LIFETIME = Duration.ofMinutes(45);
    /** APNs refuses provider tokens that are renewed more often. */
    private static final Duration TOKEN_MIN_AGE = Duration.ofMinutes(20);
    /** Answers that a new provider token can change. */
    private static final Set<String> RENEWABLE = Set.of("ExpiredProviderToken", "InvalidProviderToken",
            "MissingProviderToken");

    /** Apple asks for a delay without naming one; the same as Google's minimum for its {@code 429}. */
    static final Duration TOO_MANY_REQUESTS_WAIT = Duration.ofSeconds(60);
    /** Apple: answers with a 5xx status may be retried after 15 minutes. */
    static final Duration SERVER_ERROR_WAIT = Duration.ofMinutes(15);

    /** Which key signs the provider tokens of development builds. */
    public enum SandboxKey { OWN, PRODUCTION, NONE }

    private record ProviderToken(String value, Instant issuedAt) {
    }

    /** One key with its provider token. APNs accepts a single key per connection, so each host has one signer. */
    private final class Signer {
        private final PrivateKey key;
        private final String keyId;
        private ProviderToken providerToken;

        private Signer(PrivateKey key, String keyId) {
            this.key = key;
            this.keyId = keyId;
        }

        /**
         * @param refused a token that APNs did not accept, or {@code null}
         * @return the current token, renewed if it is old; {@code refused} itself if it is too young to be renewed
         */
        private synchronized ProviderToken token(ProviderToken refused) {
            Instant now = clock.instant();
            if (providerToken != null) {
                Duration age = Duration.between(providerToken.issuedAt(), now);
                boolean keep = providerToken == refused
                        ? age.compareTo(TOKEN_MIN_AGE) < 0 : age.compareTo(TOKEN_LIFETIME) < 0;
                if (keep) {
                    return providerToken;
                }
            }
            String jwt = Jwts.builder().header().keyId(keyId).and()
                    .issuer(settings.teamId()).issuedAt(Date.from(now)).signWith(key, Jwts.SIG.ES256).compact();
            providerToken = new ProviderToken(jwt, now);
            return providerToken;
        }
    }

    private final PushProperties.Apns settings;
    private final ProviderHttp http;
    private final Clock clock;
    private final Signer production;
    private final Signer sandbox;
    private final SandboxKey sandboxKey;

    public ApnsClient(PushProperties.Apns settings, ProviderHttp http, Clock clock) {
        this.settings = settings;
        this.http = http;
        this.clock = clock;
        PrivateKey productionKey = readKey(settings.keyP8B64(), settings.keyId(), settings.teamId(),
                "APNS_KEY_P8_B64");
        this.production = productionKey == null ? null : new Signer(productionKey, settings.keyId());
        boolean noSandboxKey = settings.sandboxKeyP8B64().isBlank() && settings.sandboxKeyId().isBlank();
        if (noSandboxKey) {
            this.sandbox = production;
            this.sandboxKey = SandboxKey.PRODUCTION;
        } else {
            PrivateKey key = null;
            if (settings.sandboxKeyP8B64().isBlank() || settings.sandboxKeyId().isBlank()) {
                log.error("APNS_SANDBOX_KEY_P8_B64 and APNS_SANDBOX_KEY_ID are needed together; "
                        + "development builds get no alerts");
            } else {
                key = readKey(settings.sandboxKeyP8B64(), settings.sandboxKeyId(), settings.teamId(),
                        "APNS_SANDBOX_KEY_P8_B64");
            }
            this.sandbox = key == null ? null : new Signer(key, settings.sandboxKeyId());
            this.sandboxKey = key == null ? SandboxKey.NONE : SandboxKey.OWN;
        }
    }

    /** @return whether release builds can get alerts */
    public boolean isConfigured() {
        return production != null;
    }

    public SandboxKey sandboxKey() {
        return sandboxKey;
    }

    @Override
    public SendResult send(Installation installation, PushMessage message, OptionalInt badge)
            throws InterruptedException {
        Signer signer = installation.sandbox() ? sandbox : production;
        if (signer == null) {
            return SendResult.failed(installation.sandbox() && sandboxKey == SandboxKey.NONE
                    ? "APNs sandbox is not configured" : "APNs is not configured");
        }
        byte[] body = payload(installation, message, badge);
        ProviderToken token = signer.token(null);
        try {
            HttpResponse<byte[]> response = http.send(request(installation, message, body, token));
            if (response.statusCode() == 403 && RENEWABLE.contains(reason(response))) {
                ProviderToken renewed = signer.token(token);
                if (renewed != token) {
                    response = http.send(request(installation, message, body, renewed));
                }
            }
            return result(response, message);
        } catch (IOException e) {
            return Attempts.failure(e);
        }
    }

    private HttpRequest request(Installation installation, PushMessage message, byte[] body, ProviderToken token) {
        String host = installation.sandbox() ? settings.sandboxUrl() : settings.productionUrl();
        // The original expiry on every attempt: a retry does not make the alert live longer.
        Instant expiration = message.expiresAt();
        return HttpRequest.newBuilder(URI.create(host + "/3/device/" + installation.token().value()))
                .header("authorization", "bearer " + token.value())
                .header("apns-topic", settings.topic())
                .header("apns-push-type", "alert")
                .header("apns-priority", message.severity().urgent() ? "10" : "5")
                .header("apns-expiration", Long.toString(expiration.getEpochSecond()))
                .header("apns-collapse-id", message.collapseId())
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
    }

    static byte[] payload(Installation installation, PushMessage message, OptionalInt badge) {
        byte[] body = write(installation, message, badge);
        return body.length <= MAX_PAYLOAD ? body : write(installation, message.withSnapshotUrl(null), badge);
    }

    private static byte[] write(Installation installation, PushMessage message, OptionalInt badge) {
        ObjectNode root = PushJson.object();
        ObjectNode aps = root.putObject("aps");
        aps.putObject("alert").put("title", message.title()).put("body", message.body(installation.timezone()));
        badge.ifPresent(unread -> aps.put("badge", unread));
        aps.put("sound", "default");
        aps.put("thread-id", message.deviceId().toString());
        aps.put("interruption-level", message.severity().urgent() && !message.late() ? "time-sensitive" : "active");
        if (message.snapshotUrl() != null) {
            aps.put("mutable-content", 1);
        }
        message.data().forEach(root::put);
        return PushJson.bytes(root);
    }

    private SendResult result(HttpResponse<byte[]> response, PushMessage message) {
        int status = response.statusCode();
        String providerId = response.headers().firstValue("apns-id").orElse(null);
        if (status / 100 == 2) {
            return SendResult.sent(providerId);
        }
        String reason = reason(response);
        if (status == 410) {
            JsonNode timestamp = PushJson.read(response.body()).map(body -> body.path("timestamp"))
                    .filter(JsonNode::canConvertToLong).orElse(null);
            return SendResult.invalidToken(reason,
                    timestamp == null ? clock.instant() : Instant.ofEpochMilli(timestamp.longValue()));
        }
        if (status == 403 || (status == 429 && "TooManyProviderTokenUpdates".equals(reason))) {
            // Something renews the tokens of this key too often; waiting does not change that.
            return SendResult.authFailed(reason);
        }
        if (Attempts.isTemporary(status)) {
            Duration least = status == 429 ? TOO_MANY_REQUESTS_WAIT : SERVER_ERROR_WAIT;
            return SendResult.retryable(reason, Attempts.atLeast(Attempts.retryAfter(response, clock, message.expiresAt()), least));
        }
        return status >= 500 ? SendResult.unknown(reason) : SendResult.rejected(reason);
    }

    /** @return the reason APNs gives, or the status; only a plain word is taken over */
    private static String reason(HttpResponse<byte[]> response) {
        return PushJson.read(response.body()).map(body -> body.path("reason").asText(""))
                .filter(reason -> reason.matches("[A-Za-z]{1,40}"))
                .orElse("status " + response.statusCode());
    }

    private static PrivateKey readKey(String keyP8B64, String keyId, String teamId, String name) {
        if (keyP8B64.isBlank() || keyId.isBlank() || teamId.isBlank()) {
            return null;
        }
        try {
            byte[] decoded = Base64.getMimeDecoder().decode(keyP8B64);
            String text = new String(decoded, StandardCharsets.ISO_8859_1);
            if (text.contains("-----BEGIN")) {
                decoded = Base64.getMimeDecoder().decode(text.replaceAll("-----[A-Z ]+-----", ""));
            }
            PrivateKey key = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(decoded));
            if (((ECKey) key).getParams().getOrder().bitLength() != 256) {
                throw new InvalidKeySpecException("not a P-256 key");
            }
            return key;
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            log.error("{} is not a private key ({}); the iPhones it serves get no alerts", name,
                    e.getClass().getSimpleName());
            return null;
        }
    }
}
