package com.iotmining.services.notification.push.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;

/**
 * The outcome of one delivery attempt.
 *
 * @param retryAfter   for a retryable result: the least wait before the next attempt, from the provider's answer and
 *                     its published rules; {@code null} if only our own steps apply
 * @param providerId   the provider's message id, or {@code null}
 * @param reason       short reason for the log, or {@code null}
 * @param invalidSince for {@link Outcome#INVALID_TOKEN}: when the provider saw the token become invalid, or
 *                     {@code null}
 */
public record SendResult(Outcome outcome, boolean retryable, Duration retryAfter, String providerId, String reason,
                         Instant invalidSince) {

    public enum Outcome {
        SENT, INVALID_TOKEN, REJECTED, AUTH_FAILED, FAILED, UNKNOWN, DRY_RUN;

        /** Label value in metrics and logs. */
        public String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public static SendResult sent(String providerId) {
        return new SendResult(Outcome.SENT, false, null, providerId, null, null);
    }

    public static SendResult invalidToken(String reason, Instant invalidSince) {
        return new SendResult(Outcome.INVALID_TOKEN, false, null, null, reason, invalidSince);
    }

    public static SendResult rejected(String reason) {
        return new SendResult(Outcome.REJECTED, false, null, null, reason, null);
    }

    public static SendResult authFailed(String reason) {
        return new SendResult(Outcome.AUTH_FAILED, false, null, null, reason, null);
    }

    /** The provider did not take the message; a retry cannot deliver it twice. */
    public static SendResult retryable(String reason, Duration retryAfter) {
        return new SendResult(Outcome.FAILED, true, retryAfter, null, reason, null);
    }

    public static SendResult failed(String reason) {
        return new SendResult(Outcome.FAILED, false, null, null, reason, null);
    }

    /** It is not known whether the provider took the message, so it must not be sent again. */
    public static SendResult unknown(String reason) {
        return new SendResult(Outcome.UNKNOWN, false, null, null, reason, null);
    }

    public static SendResult dryRun() {
        return new SendResult(Outcome.DRY_RUN, false, null, null, null, null);
    }
}
