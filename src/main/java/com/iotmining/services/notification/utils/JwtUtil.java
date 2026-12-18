package com.iotmining.services.notification.utils;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.UnsupportedJwtException;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import io.jsonwebtoken.security.SignatureException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;

/**
 * Verifies tokens with the signing key configured in {@code jwt.secret}. Every check of a token in this service goes
 * through here, so all of them read the key the same way.
 */
@Component
public class JwtUtil {

    private static final Logger log = LoggerFactory.getLogger(JwtUtil.class);

    /** {@code null} if {@code jwt.secret} is not a base64 key of at least 32 bytes; then no token is valid. */
    private final SecretKey signingKey;

    public JwtUtil(@Value("${jwt.secret}") String secret) {
        this.signingKey = signingKey(secret);
    }

    private static SecretKey signingKey(String secret) {
        try {
            return Keys.hmacShaKeyFor(Decoders.BASE64.decode(secret.trim()));
        } catch (RuntimeException e) {
            log.error("jwt.secret is not a base64 key of at least 32 bytes ({}); every token is refused",
                    e.getClass().getSimpleName());
            return null;
        }
    }

    /** Checks the signature, and the expiry when the token has one; nothing about what the token is for. */
    public Jws<Claims> verify(String token) throws JwtException {
        if (signingKey == null) {
            throw new SignatureException("No usable signing key is configured");
        }
        return Jwts.parser().verifyWith(signingKey).build().parseSignedClaims(token);
    }

    /**
     * Checks a user's access token: signed with the key, with an expiry, and without a {@code scope}, which only
     * tokens between services carry.
     */
    public Jws<Claims> validateUserToken(String token) throws JwtException {
        Jws<Claims> jws = verify(token);
        Claims claims = jws.getPayload();
        if (claims.getExpiration() == null) {
            throw new UnsupportedJwtException("A user token must expire");
        }
        if (claims.get("scope") != null) {
            throw new UnsupportedJwtException("Not a user token");
        }
        return jws;
    }
}
