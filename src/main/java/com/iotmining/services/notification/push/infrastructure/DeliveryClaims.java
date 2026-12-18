package com.iotmining.services.notification.push.infrastructure;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.OptionalInt;
import java.util.UUID;

/**
 * Makes sure that an alert is handed over at most once per phone, and counts the unread alerts of a user.
 *
 * <p>Uses its own connection with short timeouts, to the same Redis as the rest of the service.
 */
public class DeliveryClaims implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DeliveryClaims.class);
    private static final Duration TIMEOUT = Duration.ofMillis(500);
    private static final Duration CLAIM_TTL = Duration.ofHours(24);
    private static final Duration BADGE_TTL = Duration.ofDays(90);

    public enum Claim { GRANTED, DUPLICATE, UNAVAILABLE }

    private final LettuceConnectionFactory connections;
    private final StringRedisTemplate redis;

    /** @param shared the connection factory of the service; only its address and credentials are used */
    public DeliveryClaims(RedisConnectionFactory shared) {
        LettuceConnectionFactory source = (LettuceConnectionFactory) shared;
        LettuceClientConfiguration.LettuceClientConfigurationBuilder client = LettuceClientConfiguration.builder()
                .commandTimeout(TIMEOUT)
                .shutdownTimeout(Duration.ZERO)
                .clientOptions(ClientOptions.builder()
                        .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                        .socketOptions(SocketOptions.builder().connectTimeout(TIMEOUT).build())
                        .build());
        if (source.isUseSsl()) {
            client.useSsl();
        }
        this.connections = new LettuceConnectionFactory(source.getStandaloneConfiguration(), client.build());
        this.connections.afterPropertiesSet();
        this.connections.start();
        this.redis = new StringRedisTemplate(connections);
    }

    public Claim claim(String eventId, UUID installationId) {
        try {
            Boolean granted = redis.opsForValue()
                    .setIfAbsent("ntf:push:sent:" + eventId + ":" + installationId, "1", CLAIM_TTL);
            return Boolean.TRUE.equals(granted) ? Claim.GRANTED : Claim.DUPLICATE;
        } catch (DataAccessException e) {
            log.warn("Redis did not answer a claim ({})", e.getClass().getSimpleName());
            return Claim.UNAVAILABLE;
        }
    }

    /**
     * @return the unread alerts of the user including this one, or empty if Redis does not answer or holds a count
     * that is not a positive whole number within the range of a badge; the alert is then sent without a number
     */
    public OptionalInt incrementBadge(UUID userId) {
        try {
            String key = badgeKey(userId);
            Long unread = redis.opsForValue().increment(key);
            redis.expire(key, BADGE_TTL);
            return unread == null || unread < 1 || unread > Integer.MAX_VALUE ? OptionalInt.empty()
                    : OptionalInt.of(unread.intValue());
        } catch (DataAccessException e) {
            return OptionalInt.empty();
        }
    }

    /** @throws DataAccessException if Redis does not answer */
    public void resetBadge(UUID userId) {
        redis.delete(badgeKey(userId));
    }

    private static String badgeKey(UUID userId) {
        return "ntf:push:badge:" + userId;
    }

    @Override
    public void close() {
        connections.destroy();
    }
}
