package com.iotmining.services.notification.push.application;

/** The module or its storage is not available at the moment. */
public class PushUnavailableException extends RuntimeException {

    public PushUnavailableException(String message) {
        super(message);
    }
}
