package com.iotmining.services.notification.push.infrastructure;

import com.iotmining.services.notification.push.application.InvalidRequestException;
import com.iotmining.services.notification.push.application.PreferencesCodec;
import com.iotmining.services.notification.push.application.PushJson;
import com.iotmining.services.notification.push.application.Registration;
import com.iotmining.services.notification.push.domain.DeviceToken;
import com.iotmining.services.notification.push.domain.Installation;
import com.iotmining.services.notification.push.domain.Platform;
import com.iotmining.services.notification.push.domain.PushPreferences;
import com.iotmining.services.notification.push.domain.Recipient;
import org.springframework.jdbc.core.SqlTypeValue;

import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Registered phones, table {@code ntf_push_installation}. */
public class InstallationRepository {

    private static final int RETENTION_DAYS = 60;
    /** First key of the transaction locks of this table, so they cannot meet locks of other services. */
    private static final int LOCK_SPACE = 0x4E545055;

    private final PushDatabase database;

    public InstallationRepository(PushDatabase database) {
        this.database = database;
    }

    /**
     * Binds an installation to a user. The token moves here, and the user's oldest installations make room.
     * Registrations of the same user wait for each other, so concurrent ones cannot exceed {@code maxPerUser}.
     */
    public void register(UUID installationId, UUID userId, UUID tenantId, Registration registration, int maxPerUser) {
        String hash = registration.token().hash();
        database.inTransaction(() -> {
            database.jdbc().sql("SELECT pg_advisory_xact_lock(:space, hashtext(:userId))")
                    .param("space", LOCK_SPACE).param("userId", userId.toString()).query().singleRow();
            database.jdbc().sql("""
                            DELETE FROM ntf_push_installation
                            WHERE token_hash = :hash AND installation_id <> :installationId""")
                    .param("hash", hash).param("installationId", installationId).update();
            database.jdbc().sql("""
                            INSERT INTO ntf_push_installation (installation_id, user_id, tenant_id, platform,
                                environment, token, token_hash, app_version, locale, timezone)
                            VALUES (:installationId, :userId, :tenantId, :platform,
                                :environment, :token, :hash, :appVersion, :locale, :timezone)
                            ON CONFLICT (installation_id) DO UPDATE SET user_id = EXCLUDED.user_id,
                                tenant_id = EXCLUDED.tenant_id, platform = EXCLUDED.platform,
                                environment = EXCLUDED.environment, token = EXCLUDED.token,
                                token_hash = EXCLUDED.token_hash, app_version = EXCLUDED.app_version,
                                locale = EXCLUDED.locale, timezone = EXCLUDED.timezone, last_seen_at = now()""")
                    .param("installationId", installationId)
                    .param("userId", userId)
                    .param("tenantId", tenantId)
                    .param("platform", registration.platform().value())
                    .param("environment", registration.sandbox() ? "sandbox" : "production")
                    .param("token", new TokenParameter(registration.token()))
                    .param("hash", hash)
                    .param("appVersion", registration.appVersion())
                    .param("locale", registration.locale())
                    .param("timezone", registration.timezone())
                    .update();
            return database.jdbc().sql("""
                            DELETE FROM ntf_push_installation WHERE installation_id IN (
                                SELECT installation_id FROM ntf_push_installation WHERE user_id = :userId
                                ORDER BY installation_id = :installationId DESC, last_seen_at DESC
                                OFFSET :maxPerUser)""")
                    .param("userId", userId).param("installationId", installationId).param("maxPerUser", maxPerUser)
                    .update();
        });
    }

    /**
     * @param registeredBefore delete the phone only if it was last registered before this instant; {@code null} for
     *                         any time
     */
    public void delete(UUID userId, UUID installationId, Instant registeredBefore) {
        database.jdbc().sql("""
                        DELETE FROM ntf_push_installation WHERE installation_id = :id AND user_id = :userId
                            AND (CAST(:before AS timestamptz) IS NULL OR last_seen_at < CAST(:before AS timestamptz))""")
                .param("id", installationId).param("userId", userId).param("before", timestamp(registeredBefore))
                .update();
    }

    /**
     * @param registeredBefore delete only phones that were last registered before this instant; {@code null} for any
     *                         time
     */
    public void deleteAll(UUID userId, Instant registeredBefore) {
        database.jdbc().sql("""
                        DELETE FROM ntf_push_installation WHERE user_id = :userId
                            AND (CAST(:before AS timestamptz) IS NULL OR last_seen_at < CAST(:before AS timestamptz))""")
                .param("userId", userId).param("before", timestamp(registeredBefore)).update();
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    /**
     * Deletes a phone whose token the provider no longer knows, unless the app has registered it again since.
     *
     * @param invalidSince when the token became invalid, or {@code null} if only the token itself is to be compared
     */
    public void deleteInvalid(Installation installation, Instant invalidSince) {
        Timestamp since = timestamp(invalidSince);
        database.jdbc().sql("""
                        DELETE FROM ntf_push_installation WHERE installation_id = :id AND token_hash = :hash
                            AND (CAST(:since AS timestamptz) IS NULL OR last_seen_at < CAST(:since AS timestamptz))""")
                .param("id", installation.installationId()).param("hash", installation.token().hash())
                .param("since", since).update();
    }

    /**
     * @return whether the phone is still registered to the same user in the same tenant with the same token, as when
     * the alert was addressed to it
     */
    public boolean isBound(Installation installation) {
        return database.jdbc().sql("""
                        SELECT EXISTS (SELECT 1 FROM ntf_push_installation
                                       WHERE installation_id = :id AND user_id = :userId AND tenant_id = :tenantId
                                         AND token_hash = :hash)""")
                .param("id", installation.installationId()).param("userId", installation.userId())
                .param("tenantId", installation.tenantId()).param("hash", installation.token().hash())
                .query(Boolean.class).single();
    }

    /** @return the phones of all users who are allowed by their tenant or their own id */
    public List<Recipient> findRecipients(Collection<UUID> allowedIds) {
        if (allowedIds.isEmpty()) {
            return List.of();
        }
        return database.jdbc().sql("""
                        SELECT i.installation_id, i.user_id, i.tenant_id, i.platform, i.environment, i.token,
                               i.timezone, p.document
                        FROM ntf_push_installation i LEFT JOIN ntf_push_preference p USING (user_id)
                        WHERE (i.tenant_id IN (:allowedIds) OR i.user_id IN (:allowedIds))
                          AND i.last_seen_at > now() - make_interval(days => :days)""")
                .param("allowedIds", allowedIds).param("days", RETENTION_DAYS)
                .query((row, index) -> recipient(row)).list();
    }

    /** Deletes phones that have not been seen for 60 days. */
    public int purge() {
        return database.jdbc()
                .sql("DELETE FROM ntf_push_installation WHERE last_seen_at < now() - make_interval(days => :days)")
                .param("days", RETENTION_DAYS).update();
    }

    public Map<Platform, Long> countByPlatform() {
        Map<Platform, Long> counts = new EnumMap<>(Platform.class);
        database.jdbc().sql("SELECT platform, count(*) FROM ntf_push_installation GROUP BY platform")
                .query((row, index) -> counts.put(Platform.from(row.getString(1)), row.getLong(2))).list();
        return counts;
    }

    private static Recipient recipient(ResultSet row) throws SQLException {
        Installation installation = new Installation(row.getObject("installation_id", UUID.class),
                row.getObject("user_id", UUID.class), row.getObject("tenant_id", UUID.class),
                Platform.from(row.getString("platform")), "sandbox".equals(row.getString("environment")),
                new DeviceToken(row.getString("token")), row.getString("timezone"));
        return new Recipient(installation, preferences(row.getString("document")));
    }

    static PushPreferences preferences(String document) {
        if (document == null) {
            return PushPreferences.DEFAULTS;
        }
        try {
            return PreferencesCodec.parse(PushJson.read(document.getBytes(StandardCharsets.UTF_8)).orElse(null));
        } catch (InvalidRequestException e) {
            return PushPreferences.DEFAULTS;
        }
    }

    /** Passes the token to the driver without showing it in the parameter log of the JDBC template. */
    private record TokenParameter(DeviceToken token) implements SqlTypeValue {
        @Override
        public void setTypeValue(PreparedStatement statement, int index, int sqlType, String typeName)
                throws SQLException {
            statement.setString(index, token.value());
        }
    }
}
