package com.iotmining.services.notification.push.application;

/** Whether the module has started. Until then its API answers 503. */
public class PushStatus {

    private volatile boolean started;

    public boolean isStarted() {
        return started;
    }

    public void setStarted(boolean started) {
        this.started = started;
    }

    public void requireStarted() {
        if (!started) {
            throw new PushUnavailableException("Push is starting.");
        }
    }
}
