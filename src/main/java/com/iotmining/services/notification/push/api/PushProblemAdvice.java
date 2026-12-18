package com.iotmining.services.notification.push.api;

import com.iotmining.services.notification.push.ConditionalOnPush;
import com.iotmining.services.notification.push.application.InvalidRequestException;
import com.iotmining.services.notification.push.application.InvalidRequestException.Violation;
import com.iotmining.services.notification.push.application.PushUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.List;
import java.util.Map;

/** Answers errors of the push controllers; the other controllers keep their own error format. */
@RestControllerAdvice(basePackageClasses = PushProblemAdvice.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
@ConditionalOnPush
public class PushProblemAdvice {

    private static final Logger log = LoggerFactory.getLogger(PushProblemAdvice.class);
    private static final String RETRY_AFTER_SECONDS = "30";

    @ExceptionHandler
    ResponseEntity<Map<String, Object>> invalid(InvalidRequestException e) {
        return answer(e.malformed() ? PushProblem.MALFORMED_REQUEST : PushProblem.VALIDATION_FAILED, e.getMessage(),
                e.violations());
    }

    @ExceptionHandler
    ResponseEntity<Map<String, Object>> forbidden(ForbiddenRequestException e) {
        return answer(PushProblem.FORBIDDEN, e.getMessage(), List.of());
    }

    @ExceptionHandler
    ResponseEntity<Map<String, Object>> unavailable(PushUnavailableException e) {
        return answer(PushProblem.UPSTREAM_UNAVAILABLE, e.getMessage(), List.of());
    }

    @ExceptionHandler
    ResponseEntity<Map<String, Object>> unexpected(Exception e) {
        log.error("Push request failed: {}", e.getClass().getName());
        return answer(PushProblem.INTERNAL, "The request could not be processed.", List.of());
    }

    private static ResponseEntity<Map<String, Object>> answer(PushProblem problem, String detail,
                                                              List<Violation> violations) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(problem.status())
                .contentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (problem == PushProblem.UPSTREAM_UNAVAILABLE) {
            response.header(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS);
        }
        return response.body(problem.body(detail, violations));
    }
}
