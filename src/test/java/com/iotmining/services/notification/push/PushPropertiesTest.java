package com.iotmining.services.notification.push;

import com.iotmining.services.notification.push.support.Tokens;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Reads the settings as the service does: environment variables through {@code application.yml}. */
class PushPropertiesTest {

    private static final Map<String, Object> COMPLETE = Map.of(
            "SPRING_DATASOURCE_URL", "jdbc:postgresql://localhost/test",
            "JWT_SECRET", Base64.getEncoder().encodeToString(new byte[32]));

    private static PushProperties load(Map<String, Object> variables) {
        return load(variables, Map.of(), Map.of());
    }

    /**
     * @param arguments settings from the command line, above the environment variables
     * @param file      settings from a profile file, below them
     */
    private static PushProperties load(Map<String, Object> variables, Map<String, Object> arguments,
                                       Map<String, Object> file) {
        StandardEnvironment environment = new StandardEnvironment();
        String name = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
        environment.getPropertySources().replace(name, new SystemEnvironmentPropertySource(name, variables));
        environment.getPropertySources().addFirst(new MapPropertySource("arguments", arguments));
        environment.getPropertySources().addLast(new MapPropertySource("profile", file));
        try {
            new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))
                    .forEach(environment.getPropertySources()::addLast);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return PushProperties.load(environment);
    }

    private static PushProperties loadWith(String... pairs) {
        Map<String, Object> variables = new HashMap<>(COMPLETE);
        for (int i = 0; i < pairs.length; i += 2) {
            variables.put(pairs[i], pairs[i + 1]);
        }
        return load(variables);
    }

    @Test
    void theDefaults() {
        PushProperties settings = load(COMPLETE);

        assertThat(settings.problems()).isEmpty();
        assertThat(settings.enabled()).isFalse();
        assertThat(settings.dryRun()).isTrue();
        assertThat(settings.maxAge()).isEqualTo(Duration.ofSeconds(60));
        assertThat(settings.tamperMaxAge()).isEqualTo(Duration.ofHours(12));
        assertThat(settings.retryInterval()).isEqualTo(Duration.ofSeconds(30));
        assertThat(settings.mqtt())
                .isEqualTo(new PushProperties.Mqtt("tcp://localhost:1883", "", "", "notification-push-1", "iiotedge"));
        assertThat(settings.deviceManagement()).isEqualTo(new PushProperties.DeviceManagement("", ""));
        assertThat(settings.media()).isEqualTo(new PushProperties.Media("", "", ""));
        assertThat(settings.apns()).isEqualTo(new PushProperties.Apns("", "", "", "com.iiotedge.mobile",
                "https://api.push.apple.com", "https://api.sandbox.push.apple.com", "", ""));
        assertThat(settings.metricsClients()).containsExactly("127.0.0.0/8", "::1", "172.16.0.0/12");
        assertThat(settings.fcm()).isEqualTo(new PushProperties.Fcm("", "", "https://fcm.googleapis.com"));
        assertThat(settings.gate()).isEqualTo(new PushProperties.Gate(Duration.ofSeconds(10), Duration.ofSeconds(10),
                Duration.ofSeconds(10), Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofMinutes(10),
                Duration.ofMinutes(10), 10));
    }

    @Test
    void readsTheEnvironmentVariables() {
        PushProperties settings = loadWith("PUSH_ENABLED", "true", "PUSH_DRY_RUN", "false", "PUSH_GATE_TAMPER", "0s",
                "PUSH_MQTT_URL", "ssl://broker.example.com", "PUSH_MQTT_USERNAME", "u", "PUSH_MQTT_PASSWORD", "p",
                "DMS_URL", "http://devices.example.com", "DMS_INTERNAL_TOKEN", "t1",
                "MEDIA_INTERNAL_URL", "http://media.example.com", "MEDIA_INTERNAL_TOKEN", "t2",
                "APNS_KEY_P8_B64", "k", "APNS_KEY_ID", "i", "APNS_TEAM_ID", "t",
                "APNS_SANDBOX_KEY_P8_B64", "sk", "APNS_SANDBOX_KEY_ID", "si",
                "FCM_SERVICE_ACCOUNT_B64", "s", "FCM_PROJECT_ID", "f",
                "PUSH_SNAPSHOT_HOST", "media.example.com:8443", "PUSH_METRICS_CLIENTS", "10.0.0.0/8, fd00::/8,192.0.2.7");

        assertThat(settings.problems()).isEmpty();
        assertThat(settings.enabled()).isTrue();
        assertThat(settings.dryRun()).isFalse();
        assertThat(settings.gate().tamper()).isZero();
        assertThat(settings.mqtt().username() + settings.mqtt().password()).isEqualTo("up");
        assertThat(settings.deviceManagement().token() + settings.media().token()).isEqualTo("t1t2");
        assertThat(settings.apns().keyP8B64() + settings.apns().keyId() + settings.apns().teamId()).isEqualTo("kit");
        assertThat(settings.fcm().serviceAccountB64() + settings.fcm().projectId()).isEqualTo("sf");
        assertThat(settings.apns().sandboxKeyP8B64() + settings.apns().sandboxKeyId()).isEqualTo("sksi");
        assertThat(settings.media().snapshotHost()).isEqualTo("media.example.com:8443");
        assertThat(settings.metricsClients()).containsExactly("10.0.0.0/8", "fd00::/8", "192.0.2.7");
    }

    @Test
    void realSendsTakeTheSigningKeyOnlyFromJwtSecret() {
        String key = Base64.getEncoder().encodeToString(new byte[]{
                1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28,
                29, 30, 31, 32});
        Map<String, Object> withoutKey = new HashMap<>(COMPLETE);
        withoutKey.remove("JWT_SECRET");
        Map<String, Object> realSends = new HashMap<>(withoutKey);
        realSends.put("PUSH_DRY_RUN", "false");

        PushProperties fromFile = load(realSends, Map.of(), Map.of("jwt.secret", key));
        assertThat(fromFile.problems()).singleElement().asString()
                .isEqualTo("the signing key must be supplied through JWT_SECRET for real sends");
        assertThat(fromFile.problems().toString()).doesNotContain(key);

        assertThat(load(withoutKey, Map.of(), Map.of("jwt.secret", key)).problems()).as("dry run").isEmpty();

        Map<String, Object> otherVariable = new HashMap<>(realSends);
        otherVariable.put("JWT_SECRET", COMPLETE.get("JWT_SECRET"));
        assertThat(load(otherVariable, Map.of("jwt.secret", key), Map.of()).problems()).singleElement().asString()
                .contains("must be supplied through JWT_SECRET");

        assertThat(load(otherVariable, Map.of(), Map.of("jwt.secret", key)).problems()).as("the variable wins")
                .isEmpty();
    }

    @Test
    void realSendsRefuseTheSigningKeyThatIsPartOfTheService() {
        String key = Tokens.serviceSecret();
        Map<String, Object> realSends = new HashMap<>(COMPLETE);
        realSends.put("PUSH_DRY_RUN", "false");
        realSends.put("JWT_SECRET", key);

        PushProperties settings = load(realSends);

        assertThat(settings.problems()).singleElement().asString()
                .isEqualTo("the signing key must not be one that is part of the service for real sends");
        assertThat(settings.toString().contains(key)).isFalse();
        realSends.remove("PUSH_DRY_RUN");
        assertThat(load(realSends).problems()).as("dry run").isEmpty();
    }

    @Test
    void realSendsRefuseTheSigningKeyOfTheBundledDevelopmentProfile() throws IOException {
        String key = developmentKey();
        assertThat(key.isBlank()).as("the development profile has a key").isFalse();
        assertThat(ShippedKeys.contains(key)).isTrue();
        assertThat(ShippedKeys.contains(" " + key + " ")).isTrue();

        Map<String, Object> realSends = new HashMap<>(COMPLETE);
        realSends.put("PUSH_DRY_RUN", "false");
        realSends.put("JWT_SECRET", key);
        PushProperties settings = load(realSends);
        assertThat(settings.problems()).isNotEmpty();
        assertThat(settings.toString().contains(key)).isFalse();
    }

    @Test
    void realSendsAcceptAnyOtherSigningKey() {
        assertThat(ShippedKeys.contains(Tokens.newSecret())).isFalse();
        assertThat(ShippedKeys.contains("")).isFalse();
        assertThat(ShippedKeys.contains(null)).isFalse();
        assertThat(loadWith("PUSH_DRY_RUN", "false", "JWT_SECRET", Tokens.newSecret()).problems()).isEmpty();
    }

    /** The key written in the bundled development profile; a placeholder counts by its default. */
    private static String developmentKey() throws IOException {
        for (var source : new YamlPropertySourceLoader().load("dev", new ClassPathResource("application-dev.yml"))) {
            Object value = source.getProperty("jwt.secret");
            if (value != null) {
                String text = value.toString().trim();
                if (text.startsWith("${") && text.endsWith("}")) {
                    int colon = text.indexOf(':');
                    return colon < 0 ? "" : text.substring(colon + 1, text.length() - 1);
                }
                return text;
            }
        }
        return "";
    }

    @ParameterizedTest
    @CsvSource({
            "SPRING_DATASOURCE_URL,  '',                      SPRING_DATASOURCE_URL",
            "JWT_SECRET,             c2hvcnQ=,                jwt.secret",
            "JWT_SECRET,             '',                      jwt.secret",
            "JWT_SECRET,             not base64,              jwt.secret",
            "PUSH_MQTT_TOPIC_PREFIX, other,                   PUSH_MQTT_TOPIC_PREFIX",
            "PUSH_MQTT_TOPIC_PREFIX, iiotedge/,               PUSH_MQTT_TOPIC_PREFIX",
            "PUSH_MQTT_TOPIC_PREFIX, '',                      PUSH_MQTT_TOPIC_PREFIX",
            "PUSH_MQTT_URL,          localhost:1883,          PUSH_MQTT_URL",
            "PUSH_MQTT_URL,          http://localhost,        PUSH_MQTT_URL",
            "DMS_URL,                http://d.example.com,    DMS_INTERNAL_TOKEN",
            "MEDIA_INTERNAL_URL,     http://m.example.com,    MEDIA_INTERNAL_TOKEN",
            "PUSH_MAX_AGE,           soon,                    iiotedge.notification.push.max-age",
            "PUSH_DRY_RUN,           maybe,                   iiotedge.notification.push.dry-run",
            "PUSH_GATE_MAX_PER_MINUTE, many,                  iiotedge.notification.push.gate.max-per-minute",
            "PUSH_SNAPSHOT_HOST,     https://media.example.com, PUSH_SNAPSHOT_HOST",
            "PUSH_SNAPSHOT_HOST,     media.example.com/images, PUSH_SNAPSHOT_HOST",
            "PUSH_SNAPSHOT_HOST,     user@media.example.com,  PUSH_SNAPSHOT_HOST",
            "PUSH_METRICS_CLIENTS,   '127.0.0.1,localhost',   PUSH_METRICS_CLIENTS",
            "PUSH_METRICS_CLIENTS,   10.0.0.0/33,             PUSH_METRICS_CLIENTS",
            "PUSH_METRICS_CLIENTS,   256.1.1.1,               PUSH_METRICS_CLIENTS"})
    void namesAnUnusableSettingWithoutItsValue(String variable, String value, String expected) {
        PushProperties settings = loadWith(variable, value);
        assertThat(settings.problems()).singleElement().asString().contains(expected);
        if (value.length() > 3 && !expected.contains(value)) {
            assertThat(settings.problems().toString()).doesNotContain(value);
        }
    }

    @Test
    void anUnreadableDryRunSettingMeansDryRun() {
        assertThat(loadWith("PUSH_DRY_RUN", "flase").dryRun()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"SPRING_DATASOURCE_PASSWORD", "PUSH_MQTT_PASSWORD", "DMS_INTERNAL_TOKEN",
            "MEDIA_INTERNAL_TOKEN", "APNS_KEY_P8_B64", "APNS_SANDBOX_KEY_P8_B64", "FCM_SERVICE_ACCOUNT_B64",
            "JWT_SECRET"})
    void itsTextShowsNoSecret(String variable) {
        assertThat(loadWith(variable, "very-secret-value").toString()).doesNotContain("very-secret-value");
    }
}
