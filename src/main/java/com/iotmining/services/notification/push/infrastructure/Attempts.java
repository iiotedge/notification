package com.iotmining.services.notification.push.infrastructure;

import com.iotmining.services.notification.push.domain.SendResult;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/** What both push services have in common when an attempt does not succeed. */
final class Attempts {

    private Attempts() {
    }

    /** Only a request that has certainly not left this host may be repeated. */
    static SendResult failure(IOException error) {
        if (HttpCalls.notSent(error)) {
            return SendResult.retryable("connection: " + error.getClass().getSimpleName(), null);
        }
        return SendResult.unknown(error instanceof HttpTimeoutException ? "timeout" : error.getClass().getSimpleName());
    }

    /** The service says that it did not take the message: 429, 500, 503. Other 5xx answers leave that open. */
    static boolean isTemporary(int status) {
        return status == 429 || status == 500 || status == 503;
    }

    /** @return the longer of the provider's wait and the least wait of its rules */
    static Duration atLeast(Duration retryAfter, Duration least) {
        return retryAfter == null || retryAfter.compareTo(least) < 0 ? least : retryAfter;
    }

    /**
     * @param expiresAt when the alert is of no use any more; a longer wait is cut to the time left until then
     * @return the wait from the {@code Retry-After} header, or {@code null}
     */
    static Duration retryAfter(HttpResponse<?> response, Clock clock, Instant expiresAt) {
        String value = response.headers().firstValue("retry-after").orElse("").trim();
        Instant now = Instant.now(clock);
        Duration wait;
        if (value.matches("\\d{1,6}")) {
            wait = Duration.ofSeconds(Long.parseLong(value));
        } else {
            try {
                wait = Duration.between(now, ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
            } catch (DateTimeParseException | ArithmeticException e) {
                return null;
            }
        }
        Duration left = Duration.between(now, expiresAt);
        if (wait.isNegative()) {
            wait = Duration.ZERO;
        }
        return left.isNegative() ? Duration.ZERO : wait.compareTo(left) > 0 ? left : wait;
    }
}
