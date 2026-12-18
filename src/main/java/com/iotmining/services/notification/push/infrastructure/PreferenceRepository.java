package com.iotmining.services.notification.push.infrastructure;

import com.iotmining.services.notification.push.application.PreferencesCodec;
import com.iotmining.services.notification.push.domain.PushPreferences;

import java.util.UUID;

/** Push preferences, table {@code ntf_push_preference}. */
public class PreferenceRepository {

    private final PushDatabase database;

    public PreferenceRepository(PushDatabase database) {
        this.database = database;
    }

    /** @return the stored preferences, or the defaults */
    public PushPreferences find(UUID userId) {
        return database.jdbc().sql("SELECT document FROM ntf_push_preference WHERE user_id = :userId")
                .param("userId", userId).query(String.class).optional()
                .map(InstallationRepository::preferences).orElse(PushPreferences.DEFAULTS);
    }

    public void save(UUID userId, UUID tenantId, PushPreferences preferences) {
        database.jdbc().sql("""
                        INSERT INTO ntf_push_preference (user_id, tenant_id, document)
                        VALUES (:userId, :tenantId, CAST(:document AS jsonb))
                        ON CONFLICT (user_id) DO UPDATE SET tenant_id = EXCLUDED.tenant_id,
                            document = EXCLUDED.document, updated_at = now()""")
                .param("userId", userId).param("tenantId", tenantId)
                .param("document", PreferencesCodec.write(preferences).toString()).update();
    }
}
