package com.iotmining.services.notification.push.domain;

/** An installation together with the preferences of its user. */
public record Recipient(Installation installation, PushPreferences preferences) {
}
