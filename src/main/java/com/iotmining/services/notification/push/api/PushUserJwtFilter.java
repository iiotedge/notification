package com.iotmining.services.notification.push.api;

import com.iotmining.services.notification.push.application.PreferencesCodec;
import com.iotmining.services.notification.utils.JwtUtil;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Accepts access tokens of users for the push API. A valid token of another kind is authenticated without any
 * authority, so it is answered with 403 and not with 401. A token of the mobile app ({@code client=mobile}) also names
 * the installation it was issued to ({@code did}).
 *
 * <p>Part of the push security chain only; it is not a bean, because every filter bean runs for all requests.
 */
class PushUserJwtFilter extends OncePerRequestFilter {

    static final String AUTHORITY = "PUSH_USER";

    private static final String BEARER = "Bearer ";
    private static final String CLIENT = "client";
    private static final String MOBILE = "mobile";
    private static final String INSTALLATION = "did";

    private final JwtUtil jwt;

    /** @param jwt verifies tokens with the configured signing key; without a usable key no token is accepted */
    PushUserJwtFilter(JwtUtil jwt) {
        this.jwt = jwt;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith(BEARER)
                && SecurityContextHolder.getContext().getAuthentication() == null) {
            authenticate(header.substring(BEARER.length()));
        }
        chain.doFilter(request, response);
    }

    private void authenticate(String token) {
        Claims claims;
        try {
            claims = jwt.verify(token).getPayload();
        } catch (JwtException | IllegalArgumentException e) {
            return;
        }
        if (claims.getExpiration() == null) {
            return;
        }
        Optional<PushUser> user = user(claims);
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(user.orElse(null), null,
                user.isPresent() ? List.of(new SimpleGrantedAuthority(AUTHORITY)) : List.of()));
        SecurityContextHolder.setContext(context);
    }

    private static Optional<PushUser> user(Claims claims) {
        if (claims.get("scope") != null) {
            return Optional.empty();
        }
        Optional<UUID> userId = uuid(claims.get("userId"));
        Optional<UUID> tenantId = uuid(claims.get("tenantId"));
        return userId.isPresent() && tenantId.isPresent()
                ? Optional.of(new PushUser(userId.get(), tenantId.get(), installation(claims))) : Optional.empty();
    }

    /** @return the installation of a mobile session, or {@code null} if the token was not issued to the app */
    private static UUID installation(Claims claims) {
        Object client = claims.get(CLIENT);
        if (!(client instanceof String text) || !MOBILE.equalsIgnoreCase(text)) {
            return null;
        }
        return uuid(claims.get(INSTALLATION)).orElse(null);
    }

    private static Optional<UUID> uuid(Object claim) {
        return claim instanceof String text ? PreferencesCodec.uuid(text) : Optional.empty();
    }
}
