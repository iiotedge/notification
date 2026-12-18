package com.iotmining.services.notification.security;

import com.iotmining.services.notification.push.support.LogCapture;
import com.iotmining.services.notification.push.support.Tokens;
import com.iotmining.services.notification.utils.JwtUtil;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class JwtAuthenticationFilterTest {

    private static final String SECRET = Tokens.newSecret();
    private static final Tokens TOKENS = new Tokens(SECRET);

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private JwtAuthenticationFilter filter(String secret) {
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(new JwtUtil(secret), registry);
        ReflectionTestUtils.setField(filter, "expectedAudience", "notification-service");
        return filter;
    }

    /** @return whether the request went on as an internal caller */
    private boolean acceptsAsInternal(String token) throws Exception {
        return acceptsAsInternal(token, "/api/notifications/internal/send");
    }

    private boolean acceptsAsInternal(String token, String path) throws Exception {
        SecurityContextHolder.clearContext();
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        request.setRequestURI(path);
        request.addHeader("Authorization", "Bearer " + token);
        filter(SECRET).doFilter(request, new MockHttpServletResponse(), mock(FilterChain.class));
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.getAuthorities().stream()
                .anyMatch(authority -> authority.getAuthority().equals("SCOPE_INTERNAL"));
    }

    @Test
    void acceptsInternalTokensAsAuthServiceIssuesThem() throws Exception {
        assertThat(acceptsAsInternal(TOKENS.internal())).as("5 minutes").isTrue();
        assertThat(acceptsAsInternal(TOKENS.internal("notification-service", Duration.ofMinutes(10))))
                .as("10 minutes, as for login codes").isTrue();
        assertThat(acceptsAsInternal(TOKENS.internal("tenant-management-service"))).as("other audience").isFalse();
        assertThat(acceptsAsInternal(new Tokens(Tokens.newSecret()).internal())).as("other key").isFalse();
    }

    @Test
    void refusesInternalTokensWithoutAnExpiryOrValidForLonger() throws Exception {
        Instant now = Instant.now();
        assertThat(acceptsAsInternal(TOKENS.internalWithoutExpiry())).isFalse();
        assertThat(acceptsAsInternal(TOKENS.internal("notification-service", Duration.ofMinutes(12)))).isFalse();
        assertThat(acceptsAsInternal(TOKENS.internal("notification-service", Duration.ofDays(365)))).isFalse();
        assertThat(acceptsAsInternal(TOKENS.sign(Jwts.builder().claim("scope", "internal")
                .claim("aud", "notification-service").issuedAt(Date.from(now.minus(Duration.ofHours(1))))
                .expiration(Date.from(now.plus(Duration.ofMinutes(5)))))))
                .as("issued an hour before, 65 minutes in all").isFalse();
        assertThat(acceptsAsInternal(TOKENS.sign(Jwts.builder().claim("scope", "internal")
                .claim("aud", "notification-service").expiration(Date.from(now.plus(Duration.ofMinutes(10)))))))
                .as("without issue time").isTrue();
    }

    @Test
    void theLogNamesTheErrorButQuotesNothingOfTheToken() throws Exception {
        String text;
        try (LogCapture log = new LogCapture()) {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/notifications/internal/send");
            request.addHeader("Authorization", "Bearer eyJhbGciOiJIUzI1NiJ9.text-from-the-caller.c2ln");
            filter(SECRET).doFilter(request, new MockHttpServletResponse(), mock(FilterChain.class));
            text = log.text();
        }
        assertThat(text).contains("Invalid JWT in notification-service: ").doesNotContain("text-from-the-caller");
    }

    /** @return the refused internal tokens by reason */
    private Map<String, Double> refused() {
        Map<String, Double> counts = new TreeMap<>();
        registry.find("notification.internal.token.refused").counters()
                .forEach(counter -> counts.put(counter.getId().getTag("reason"), counter.count()));
        return counts;
    }

    @Test
    void countsEveryReasonFromZero() {
        filter(SECRET);
        assertThat(refused()).isEqualTo(Map.of("audience", 0.0, "invalid", 0.0, "no_expiry", 0.0, "too_long", 0.0));
    }

    @Test
    void countsRefusedInternalTokensByReason() throws Exception {
        acceptsAsInternal(TOKENS.internal());
        acceptsAsInternal(TOKENS.internalWithoutExpiry());
        acceptsAsInternal(TOKENS.internal("notification-service", Duration.ofHours(1)));
        acceptsAsInternal(TOKENS.internal("tenant-management-service"));
        acceptsAsInternal(new Tokens(Tokens.newSecret()).internal());
        acceptsAsInternal("not.a.token");

        assertThat(refused()).isEqualTo(Map.of("audience", 1.0, "invalid", 2.0, "no_expiry", 1.0, "too_long", 1.0));
    }

    @Test
    void userTokensAndBadTokensOnOtherPathsAreNotCountedAsInternal() throws Exception {
        assertThat(acceptsAsInternal(TOKENS.user(UUID.randomUUID(), UUID.randomUUID()))).isFalse();
        assertThat(acceptsAsInternal("not.a.token", "/api/notifications/push/installations")).isFalse();
        assertThat(acceptsAsInternal(new Tokens(Tokens.newSecret()).user(UUID.randomUUID(), UUID.randomUUID()),
                "/api/notifications/send")).isFalse();

        assertThat(refused().values()).containsOnly(0.0);
    }

    @Test
    void internalTokensOnOtherPathsAreNotCounted() throws Exception {
        assertThat(acceptsAsInternal(TOKENS.internal("tenant-management-service"), "/api/notifications/send"))
                .isFalse();
        assertThat(acceptsAsInternal(TOKENS.internalWithoutExpiry(), "/ws/notifications")).isFalse();
        assertThat(acceptsAsInternal(TOKENS.internal("notification-service", Duration.ofHours(1)),
                "/api/notifications/push/preferences")).isFalse();

        assertThat(refused().values()).containsOnly(0.0);
    }

    @Test
    void readsTheKeyAsTheOtherChecksDo() throws Exception {
        assertThat(acceptsAsInternal(TOKENS.internal())).isTrue();
        SecurityContextHolder.clearContext();
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/notifications/internal/send");
        request.addHeader("Authorization", "Bearer " + TOKENS.internal());
        filter(" " + SECRET + "\n").doFilter(request, new MockHttpServletResponse(), mock(FilterChain.class));
        assertThat(SecurityContextHolder.getContext().getAuthentication()).as("key with surrounding space").isNotNull();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void reportsInvalidTokensAtMostEveryTenSecondsAndLetsTheRequestsContinue() throws Exception {
        JwtAuthenticationFilter filter = filter(SECRET);
        FilterChain chain = mock(FilterChain.class);

        String text;
        try (LogCapture log = new LogCapture()) {
            for (int i = 0; i < 20; i++) {
                MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/notifications/internal/send");
                request.addHeader("Authorization", "Bearer not.a.token" + i);
                filter.doFilter(request, new MockHttpServletResponse(), chain);
            }
            text = log.text();
        }

        assertThat(text.lines().filter(line -> line.startsWith(JwtAuthenticationFilter.class.getName()
                + " Invalid JWT in notification-service"))).hasSize(1);
        verify(chain, times(20)).doFilter(any(), any());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }
}
