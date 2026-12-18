package com.iotmining.services.notification.push.domain;

import java.util.UUID;

/**
 * An app installation that can receive alerts.
 *
 * @param sandbox  whether an iOS token belongs to the APNs sandbox
 * @param timezone IANA zone of the phone, or {@code null}
 */
public record Installation(UUID installationId, UUID userId, UUID tenantId, Platform platform, boolean sandbox,
                           DeviceToken token, String timezone) {

    /** Short form for logs. */
    public String shortId() {
        return installationId.toString().substring(0, 8);
    }
}
