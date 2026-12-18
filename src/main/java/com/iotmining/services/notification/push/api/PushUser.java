package com.iotmining.services.notification.push.api;

import java.util.UUID;

/**
 * The signed-in user, as stated by the access token.
 *
 * @param installationId the app installation of a mobile session ({@code client=mobile} with {@code did}), or
 *                       {@code null} for any other token
 */
public record PushUser(UUID userId, UUID tenantId, UUID installationId) {

    /** @return whether the token was issued to the app on this installation */
    public boolean isSessionOf(UUID installation) {
        return installationId != null && installationId.equals(installation);
    }
}
