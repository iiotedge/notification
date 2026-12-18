package com.iotmining.services.notification.push.api;

import com.iotmining.services.notification.push.application.InvalidRequestException.Violation;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Error bodies of the push API (RFC 9457). */
enum PushProblem {
    MALFORMED_REQUEST(HttpStatus.BAD_REQUEST, "malformed-request", "Request cannot be read"),
    VALIDATION_FAILED(HttpStatus.UNPROCESSABLE_CONTENT, "validation-failed", "Request validation failed"),
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "unauthenticated", "Authentication required"),
    FORBIDDEN(HttpStatus.FORBIDDEN, "forbidden", "Access denied"),
    UPSTREAM_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "upstream-unavailable", "Service temporarily unavailable"),
    INTERNAL(HttpStatus.INTERNAL_SERVER_ERROR, "internal", "Unexpected error");

    private static final String TYPE_BASE = "https://iiotedge.in/problems/";

    private final HttpStatus status;
    private final String type;
    private final String title;

    PushProblem(HttpStatus status, String type, String title) {
        this.status = status;
        this.type = type;
        this.title = title;
    }

    HttpStatus status() {
        return status;
    }

    Map<String, Object> body(String detail, List<Violation> violations) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", TYPE_BASE + type);
        body.put("title", title);
        body.put("status", status.value());
        body.put("detail", detail);
        body.put("code", name());
        String traceId = MDC.get("traceId");
        String correlationId = traceId == null ? MDC.get("correlationId") : traceId;
        if (correlationId != null) {
            body.put("correlationId", correlationId);
        }
        if (!violations.isEmpty()) {
            body.put("errors", violations);
        }
        return body;
    }
}
