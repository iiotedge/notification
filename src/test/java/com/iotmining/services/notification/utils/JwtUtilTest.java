package com.iotmining.services.notification.utils;

import com.iotmining.services.notification.push.support.LogCapture;
import com.iotmining.services.notification.push.support.Tokens;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtUtilTest {

    private static final UUID USER = UUID.randomUUID();

    @Test
    void acceptsTokensSignedWithTheConfiguredKey() {
        String secret = Tokens.newSecret();
        JwtUtil jwt = new JwtUtil(secret);

        assertThat(jwt.validateUserToken(new Tokens(secret).user(USER, UUID.randomUUID())).getPayload()
                .get("userId", String.class)).isEqualTo(USER.toString());
    }

    @Test
    void refusesTokensSignedWithAnyOtherKey() {
        JwtUtil jwt = new JwtUtil(Tokens.newSecret());

        assertThatThrownBy(() -> jwt.verify(new Tokens(Tokens.newSecret()).user(USER, USER)))
                .isInstanceOf(JwtException.class);
        assertThatThrownBy(() -> jwt.validateUserToken(new Tokens(Tokens.serviceSecret()).user(USER, USER)))
                .as("the key of the development profile").isInstanceOf(JwtException.class);
    }

    @Test
    void theKeyOfTheDevelopmentProfileWorksOnlyWhereItIsConfigured() {
        JwtUtil jwt = new JwtUtil(Tokens.serviceSecret());
        assertThat(jwt.verify(new Tokens(Tokens.serviceSecret()).internal()).getPayload().get("scope"))
                .isEqualTo("internal");
    }

    @Test
    void acceptsUserTokensAsAuthServiceIssuesThem() {
        String secret = Tokens.newSecret();
        JwtUtil jwt = new JwtUtil(secret);
        Instant now = Instant.now();
        String token = new Tokens(secret).sign(Jwts.builder().subject("someone").claim("userId", USER.toString())
                .claim("role", "USER").claim("username", "someone").claim("userFullName", "Some One")
                .claim("tenantType", "CUSTOMER").claim("tenantId", UUID.randomUUID().toString())
                .claim("accessLevel", "FULL").claim("superAdmin", false).claim("client", "mobile")
                .claim("did", UUID.randomUUID().toString())
                .issuedAt(Date.from(now)).expiration(Date.from(now.plus(Duration.ofMinutes(15)))));

        assertThat(jwt.validateUserToken(token).getPayload().get("userId")).isEqualTo(USER.toString());
    }

    @Test
    void aUserTokenMustExpire() {
        String secret = Tokens.newSecret();
        JwtUtil jwt = new JwtUtil(secret);
        String token = new Tokens(secret).sign(Jwts.builder().subject("someone").claim("userId", USER.toString()));

        assertThat(jwt.verify(token).getPayload().get("userId")).as("signed with the key").isEqualTo(USER.toString());
        assertThatThrownBy(() -> jwt.validateUserToken(token)).isInstanceOf(JwtException.class);
    }

    @Test
    void tokensBetweenServicesAreNoUserTokens() {
        String secret = Tokens.newSecret();
        Tokens tokens = new Tokens(secret);
        JwtUtil jwt = new JwtUtil(secret);
        String forAnotherService = tokens.sign(Jwts.builder().subject("internal-test").claim("scope", "internal")
                .claim("aud", "tenant-management-service").claim("userId", USER.toString())
                .expiration(Date.from(Instant.now().plus(Duration.ofMinutes(5)))));

        assertThatThrownBy(() -> jwt.validateUserToken(forAnotherService)).isInstanceOf(JwtException.class);
        assertThatThrownBy(() -> jwt.validateUserToken(tokens.internal())).isInstanceOf(JwtException.class);
        assertThatThrownBy(() -> jwt.validateUserToken(tokens.sign(Tokens.builder()
                .claim("userId", USER.toString()).claim("scope", "profile")))).as("any scope")
                .isInstanceOf(JwtException.class);
    }

    @Test
    void anExpiredUserTokenIsRefused() {
        String secret = Tokens.newSecret();
        JwtUtil jwt = new JwtUtil(secret);
        String token = new Tokens(secret).sign(Jwts.builder().subject("someone").claim("userId", USER.toString())
                .expiration(Date.from(Instant.now().minus(Duration.ofMinutes(1)))));

        assertThatThrownBy(() -> jwt.validateUserToken(token)).isInstanceOf(JwtException.class);
    }

    @Test
    void theKeyIsReadWithoutSurroundingSpace() {
        String secret = Tokens.newSecret();
        JwtUtil jwt = new JwtUtil("  " + secret + "\n");

        assertThat(jwt.validateUserToken(new Tokens(secret).user(USER, USER)).getPayload().get("userId"))
                .isEqualTo(USER.toString());
    }

    @Test
    void anUnusableKeyRefusesEveryTokenAndIsNotShown() {
        String text;
        try (LogCapture log = new LogCapture()) {
            for (String secret : new String[]{"", "c2hvcnQ=", "not base64 at all!"}) {
                JwtUtil jwt = new JwtUtil(secret);
                assertThatThrownBy(() -> jwt.verify(new Tokens(Tokens.newSecret()).user(USER, USER)))
                        .isInstanceOf(JwtException.class);
            }
            text = log.text();
        }
        assertThat(text).contains("jwt.secret is not a base64 key of at least 32 bytes")
                .doesNotContain("c2hvcnQ=", "not base64 at all!");
    }
}
