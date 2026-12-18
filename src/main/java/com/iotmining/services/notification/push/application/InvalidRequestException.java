package com.iotmining.services.notification.push.application;

import java.util.List;

/** A request body that cannot be accepted. Messages name fields, never their values. */
public class InvalidRequestException extends RuntimeException {

    /** @param pointer JSON pointer into the request body */
    public record Violation(String pointer, String detail) {
    }

    private final boolean malformed;
    private final List<Violation> violations;

    private InvalidRequestException(boolean malformed, String message, List<Violation> violations) {
        super(message);
        this.malformed = malformed;
        this.violations = violations;
    }

    /** Not JSON, or a value of the wrong type. */
    public static InvalidRequestException malformed(String message) {
        return new InvalidRequestException(true, message, List.of());
    }

    public static InvalidRequestException invalid(List<Violation> violations) {
        int count = violations.size();
        return new InvalidRequestException(false, count == 1 ? "1 field is invalid." : count + " fields are invalid.",
                List.copyOf(violations));
    }

    public boolean malformed() {
        return malformed;
    }

    public List<Violation> violations() {
        return violations;
    }
}
