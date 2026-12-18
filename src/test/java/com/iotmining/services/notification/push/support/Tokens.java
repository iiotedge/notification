package com.iotmining.services.notification.push.support;

import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;

/** JWTs as auth-service issues them. */
public final class Tokens {

    private final String secret;

    public Tokens(String secret) {
        this.secret = secret;
    }

    /** A new signing key in the form of {@code jwt.secret}. */
    public static String newSecret() {
        byte[] key = new byte[48];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    /** The key written in the bundled development profile, which every service used so far. */
    public static String serviceSecret() {
        try {
            for (PropertySource<?> source : new YamlPropertySourceLoader()
                    .load("dev", new ClassPathResource("application-dev.yml"))) {
                Object value = source.getProperty("jwt.secret");
                if (value != null) {
                    return value.toString().trim();
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        throw new IllegalStateException("the development profile has no jwt.secret");
    }

    public String user(UUID userId, UUID tenantId) {
        return sign(builder().claim("userId", userId.toString()).claim("tenantId", tenantId.toString()));
    }

    /** A token of the mobile app (auth-service with {@code X-Client: mobile}), issued to one installation. */
    public String mobile(UUID userId, UUID tenantId, UUID installationId) {
        return sign(builder().claim("userId", userId.toString()).claim("tenantId", tenantId.toString())
                .claim("client", "mobile").claim("did", installationId.toString()));
    }

    public String internal() {
        return internal("notification-service");
    }

    public String internal(String audience) {
        return internal(audience, Duration.ofMinutes(5));
    }

    /** As auth-service issues it: issued now, valid for {@code lifetime}. */
    public String internal(String audience, Duration lifetime) {
        Instant now = Instant.now();
        return sign(Jwts.builder().subject("internal-" + UUID.randomUUID()).issuer("auth-service")
                .claim("scope", "internal").claim("aud", audience).claim("prospectId", UUID.randomUUID().toString())
                .issuedAt(Date.from(now)).expiration(Date.from(now.plus(lifetime))));
    }

    /** An internal token that never expires. */
    public String internalWithoutExpiry() {
        return sign(Jwts.builder().subject("internal-test").claim("scope", "internal")
                .claim("aud", "notification-service"));
    }

    public static JwtBuilder builder() {
        return Jwts.builder().subject("test").expiration(Date.from(Instant.now().plus(Duration.ofMinutes(5))));
    }

    public String sign(JwtBuilder token) {
        return token.signWith(Keys.hmacShaKeyFor(Base64.getDecoder().decode(secret))).compact();
    }
}
