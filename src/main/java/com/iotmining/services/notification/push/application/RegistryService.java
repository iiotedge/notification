package com.iotmining.services.notification.push.application;

import com.iotmining.services.notification.push.domain.PushPreferences;
import com.iotmining.services.notification.push.infrastructure.DeliveryClaims;
import com.iotmining.services.notification.push.infrastructure.InstallationRepository;
import com.iotmining.services.notification.push.infrastructure.PreferenceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.TransactionException;

import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;

/** The phones and preferences of a user. Storage errors leave as {@link PushUnavailableException}, without details. */
public class RegistryService {

    private static final Logger log = LoggerFactory.getLogger(RegistryService.class);
    private static final int MAX_INSTALLATIONS_PER_USER = 20;

    private final InstallationRepository installations;
    private final PreferenceRepository preferences;
    private final DeliveryClaims claims;
    private final PushStatus status;

    public RegistryService(InstallationRepository installations, PreferenceRepository preferences,
                           DeliveryClaims claims, PushStatus status) {
        this.installations = installations;
        this.preferences = preferences;
        this.claims = claims;
        this.status = status;
    }

    public void requireStarted() {
        status.requireStarted();
    }

    public void register(UUID installationId, UUID userId, UUID tenantId, Registration registration) {
        Runnable register = () ->
                installations.register(installationId, userId, tenantId, registration, MAX_INSTALLATIONS_PER_USER);
        run(() -> {
            try {
                register.run();
            } catch (DuplicateKeyException | ConcurrencyFailureException e) {
                // Another call bound the same token at the same time; its row is visible now.
                register.run();
            }
        });
        log.info("Registered installation {} platform={} token={}", shortId(installationId),
                registration.platform().value(), registration.token());
    }

    /** @param registeredBefore remove the phone only if it was last registered before this; {@code null} for any time */
    public void unregister(UUID userId, UUID installationId, Instant registeredBefore) {
        run(() -> installations.delete(userId, installationId, registeredBefore));
        log.info("Removed installation {}{}", shortId(installationId), before(registeredBefore));
    }

    /** @param registeredBefore remove only phones last registered before this; {@code null} for any time */
    public void unregisterAll(UUID userId, Instant registeredBefore) {
        run(() -> installations.deleteAll(userId, registeredBefore));
        log.info("Removed all installations of user {}{}", userId, before(registeredBefore));
    }

    private static String before(Instant registeredBefore) {
        return registeredBefore == null ? "" : " registered before " + registeredBefore;
    }

    public PushPreferences preferences(UUID userId) {
        return call(() -> preferences.find(userId));
    }

    public void savePreferences(UUID userId, UUID tenantId, PushPreferences wanted) {
        run(() -> preferences.save(userId, tenantId, wanted));
    }

    public void markAllRead(UUID userId) {
        run(() -> claims.resetBadge(userId));
    }

    private static void run(Runnable action) {
        call(() -> {
            action.run();
            return null;
        });
    }

    private static <T> T call(Supplier<T> action) {
        try {
            return action.get();
        } catch (DataAccessException | TransactionException e) {
            log.warn("Push storage failed: {}", e.getClass().getSimpleName());
            throw new PushUnavailableException("Push storage is not available.");
        }
    }

    private static String shortId(UUID installationId) {
        return installationId.toString().substring(0, 8);
    }
}
