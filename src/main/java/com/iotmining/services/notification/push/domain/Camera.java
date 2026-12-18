package com.iotmining.services.notification.push.domain;

import java.util.Set;
import java.util.UUID;

/**
 * A registered camera.
 *
 * @param allowedIds tenants and users who may see it
 */
public record Camera(UUID deviceId, UUID tenantId, String name, Set<UUID> allowedIds) {
}
