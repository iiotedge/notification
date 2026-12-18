package com.iotmining.services.notification.push.application;

import com.iotmining.services.notification.push.domain.Installation;
import com.iotmining.services.notification.push.domain.PushMessage;
import com.iotmining.services.notification.push.domain.SendResult;

import java.util.OptionalInt;

/** Hands one alert for one phone to a push service. Makes one attempt; the caller decides about retries. */
public interface PushProvider {

    /** @param badge number for the app icon, empty to leave it unchanged */
    SendResult send(Installation installation, PushMessage message, OptionalInt badge) throws InterruptedException;
}
