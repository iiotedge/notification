package com.iotmining.services.notification.push.api;

/** The token is valid, but it does not allow this request. Answered with 403. */
class ForbiddenRequestException extends RuntimeException {

    ForbiddenRequestException(String detail) {
        super(detail, null, false, false);
    }
}
