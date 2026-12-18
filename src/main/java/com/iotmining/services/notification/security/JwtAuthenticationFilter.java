package com.iotmining.services.notification.security;

import com.iotmining.services.notification.utils.JwtUtil;
import com.iotmining.services.notification.utils.LogThrottle;
import io.jsonwebtoken.Claims;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Validates the internal service-to-service JWT minted by
 * JwtTokenProvider.issueInternalToken (auth-service) for callers of
 * /api/notifications/internal/send. Same signing key, scope/aud claim
 * shape, and raw-claim-plus-instanceof-Collection reading pattern (JJWT
 * throws instead of converting for some claim shapes via the typed
 * claims.get(key, Class) getter) already used by telemetry-stream-service's
 * filter of the same name.
 *
 * The expected audience is NOT derived from spring.application.name here -
 * this service's spring.application.name is "IoTMining-Notification-Service"
 * (mixed case, a naming-convention outlier on this platform), but
 * issueInternalToken's default overload mints tokens with aud="notification-service"
 * literally. Deriving from spring.application.name would reject every
 * legitimate internal token.
 */
@Component
@Slf4j
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    /**
     * How long an internal token may be valid: the longest that auth-service issues (10 minutes, for login codes)
     * plus one minute for clock differences. A token without an expiry, or valid for longer, is not accepted.
     */
    static final Duration MAX_INTERNAL_LIFETIME = Duration.ofMinutes(11);

    /** Why an internal token was not accepted; the label of {@code notification_internal_token_refused_total}. */
    enum Refusal {
        NO_EXPIRY, TOO_LONG, AUDIENCE, INVALID;

        String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private static final String INTERNAL_PATHS = "/api/notifications/internal/";

    private final JwtUtil jwt;
    private final Map<Refusal, Counter> refused = new EnumMap<>(Refusal.class);

    @Value("${internal.jwt.audience:notification-service}")
    private String expectedAudience = "notification-service";

    /** Every request with an unusable bearer token would otherwise write one warning. */
    private final LogThrottle invalidTokenWarnings = new LogThrottle(Duration.ofSeconds(10));

    @Autowired
    public JwtAuthenticationFilter(JwtUtil jwt, ObjectProvider<MeterRegistry> registry) {
        this(jwt, registry.getIfAvailable(SimpleMeterRegistry::new));
    }

    JwtAuthenticationFilter(JwtUtil jwt, MeterRegistry registry) {
        this.jwt = jwt;
        for (Refusal reason : Refusal.values()) {
            refused.put(reason, Counter.builder("notification.internal.token.refused")
                    .description("Internal tokens that were not accepted").tag("reason", reason.label())
                    .register(registry));
        }
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain) throws ServletException, IOException {

        final String authHeader = request.getHeader("Authorization");

        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            filterChain.doFilter(request, response);
            return;
        }

        final String token = authHeader.substring(7);
        // Refusals are counted only where an internal token is expected.
        final boolean internalPath = request.getRequestURI().startsWith(INTERNAL_PATHS);

        try {
            Claims claims = jwt.verify(token).getPayload();

            // "aud" is a registered JWT claim the spec allows as either a single
            // string or an array of strings - JJWT represents it internally as a
            // Set regardless of cardinality, so claims.get("aud", String.class)
            // throws rather than converts. Read the raw claim and check its
            // runtime type instead.
            Object scopeClaim = claims.get("scope");
            Object audienceClaim = claims.get("aud");
            boolean isInternalScope = "internal".equals(scopeClaim);
            boolean audienceMatches = audienceClaim instanceof java.util.Collection<?> audiences
                    ? audiences.contains(expectedAudience)
                    : expectedAudience.equals(audienceClaim);

            Refusal refusal = !isInternalScope ? null
                    : !audienceMatches ? Refusal.AUDIENCE
                    : claims.getExpiration() == null ? Refusal.NO_EXPIRY
                    : !hasLimitedLifetime(claims) ? Refusal.TOO_LONG
                    : null;
            if (refusal != null) {
                if (internalPath) {
                    refused.get(refusal).increment();
                }
                if (refusal != Refusal.AUDIENCE && invalidTokenWarnings.admit() != LogThrottle.HOLD) {
                    log.warn("Internal token without an expiry, or valid for longer than {}, refused",
                            MAX_INTERNAL_LIFETIME);
                }
            } else if (isInternalScope) {
                UsernamePasswordAuthenticationToken authToken = new UsernamePasswordAuthenticationToken(
                        claims, null, List.of(new SimpleGrantedAuthority("SCOPE_INTERNAL"))
                );
                authToken.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                SecurityContextHolder.getContext().setAuthentication(authToken);
            }

        } catch (Exception e) {
            if (internalPath) {
                refused.get(Refusal.INVALID).increment();
            }
            if (invalidTokenWarnings.admit() != LogThrottle.HOLD) {
                log.warn("Invalid JWT in notification-service: {}", e.getClass().getSimpleName());
            }
        }

        filterChain.doFilter(request, response);
    }

    /** Whether the token expires, and no later than {@link #MAX_INTERNAL_LIFETIME} after now and after its issue. */
    static boolean hasLimitedLifetime(Claims claims) {
        Date expiration = claims.getExpiration();
        if (expiration == null) {
            return false;
        }
        Instant expires = expiration.toInstant();
        if (expires.isAfter(Instant.now().plus(MAX_INTERNAL_LIFETIME))) {
            return false;
        }
        Date issuedAt = claims.getIssuedAt();
        return issuedAt == null || !expires.isAfter(issuedAt.toInstant().plus(MAX_INTERNAL_LIFETIME));
    }
}
