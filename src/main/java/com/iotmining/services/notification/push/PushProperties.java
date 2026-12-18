package com.iotmining.services.notification.push;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.AbstractBindHandler;
import org.springframework.boot.context.properties.bind.BindContext;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import com.iotmining.services.notification.push.api.AddressRanges;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Settings of the push module.
 *
 * <p>An unusable value never stops the application: {@link #load} falls back to the default and records a problem, and
 * the module does not start until {@link #problems()} is empty.
 *
 * @param metricsClients addresses or address ranges (CIDR) that may read {@code /actuator/info} and
 *                       {@code /actuator/prometheus}
 */
@ConfigurationProperties(prefix = PushProperties.PREFIX)
public record PushProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("true") boolean dryRun,
        @DefaultValue("60s") Duration maxAge,
        @DefaultValue("12h") Duration tamperMaxAge,
        @DefaultValue("30s") Duration retryInterval,
        @DefaultValue Datasource datasource,
        @DefaultValue Mqtt mqtt,
        @DefaultValue DeviceManagement deviceManagement,
        @DefaultValue Media media,
        @DefaultValue Apns apns,
        @DefaultValue Fcm fcm,
        @DefaultValue Gate gate,
        @DefaultValue({"127.0.0.0/8", "::1", "172.16.0.0/12"}) List<String> metricsClients,
        @DefaultValue List<String> problems) {

    public static final String PREFIX = "iiotedge.notification.push";

    /** The only topic root that carries camera events. */
    public static final String TOPIC_ROOT = "iiotedge";

    /** Real sends only start with the signing key from this environment variable. */
    static final String SIGNING_KEY_VARIABLE = "JWT_SECRET";

    private static final Pattern HOST = Pattern.compile(
            "[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*(:[0-9]{1,5})?");

    public record Datasource(@DefaultValue("") String url, @DefaultValue("") String username,
                             @DefaultValue("") String password) {
        @Override
        public String toString() {
            return "Datasource[***]";
        }
    }

    public record Mqtt(@DefaultValue("tcp://localhost:1883") String url, @DefaultValue("") String username,
                       @DefaultValue("") String password, @DefaultValue("notification-push-1") String clientId,
                       @DefaultValue(TOPIC_ROOT) String topicPrefix) {
        @Override
        public String toString() {
            return "Mqtt[***]";
        }
    }

    /** @param url base URL without path; camera lookups fail while it is empty */
    public record DeviceManagement(@DefaultValue("") String url, @DefaultValue("") String token) {
        @Override
        public String toString() {
            return "DeviceManagement[***]";
        }
    }

    /**
     * @param url          base URL without path; alerts carry no image while it is empty
     * @param snapshotHost the only host, with an optional port, that an image address of an alert may point to; alerts
     *                     carry no image while it is empty
     */
    public record Media(@DefaultValue("") String url, @DefaultValue("") String token,
                        @DefaultValue("") String snapshotHost) {
        @Override
        public String toString() {
            return "Media[***]";
        }
    }

    /**
     * @param sandboxKeyP8B64 key for development builds; with {@code sandboxKeyId} empty as well, the production key
     *                        signs them too
     */
    public record Apns(@DefaultValue("") String keyP8B64, @DefaultValue("") String keyId,
                       @DefaultValue("") String teamId, @DefaultValue("com.iiotedge.mobile") String topic,
                       @DefaultValue("https://api.push.apple.com") String productionUrl,
                       @DefaultValue("https://api.sandbox.push.apple.com") String sandboxUrl,
                       @DefaultValue("") String sandboxKeyP8B64, @DefaultValue("") String sandboxKeyId) {
        @Override
        public String toString() {
            return "Apns[***]";
        }
    }

    public record Fcm(@DefaultValue("") String serviceAccountB64, @DefaultValue("") String projectId,
                      @DefaultValue("https://fcm.googleapis.com") String url) {
        @Override
        public String toString() {
            return "Fcm[***]";
        }
    }

    /**
     * Noise control per camera.
     *
     * @param tamper       least time between two tamper alerts
     * @param ai           quiet gap that ends an episode, and least time between two alerts
     * @param rule         quiet gap that ends an episode
     * @param correlated   quiet gap that ends an episode
     * @param motion       quiet gap that ends an episode, and least time between two alerts
     * @param health       quiet gap that ends an episode
     * @param maxSilence   an episode that goes on alerts again after this time
     * @param maxPerMinute most alerts per minute, tamper aside
     */
    public record Gate(@DefaultValue("10s") Duration tamper, @DefaultValue("10s") Duration ai,
                       @DefaultValue("10s") Duration rule, @DefaultValue("10s") Duration correlated,
                       @DefaultValue("30s") Duration motion, @DefaultValue("10m") Duration health,
                       @DefaultValue("10m") Duration maxSilence, @DefaultValue("10") int maxPerMinute) {
    }

    public static PushProperties load(Environment environment) {
        List<String> problems = new ArrayList<>();
        PushProperties bound = Binder.get(environment)
                .bindOrCreate(PREFIX, Bindable.of(PushProperties.class), new CollectingHandler(problems));
        bound.validate(environment, problems);
        return new PushProperties(bound.enabled, bound.dryRun, bound.maxAge, bound.tamperMaxAge, bound.retryInterval,
                bound.datasource, bound.mqtt, bound.deviceManagement, bound.media, bound.apns, bound.fcm, bound.gate,
                bound.metricsClients == null ? List.of() : List.copyOf(bound.metricsClients), List.copyOf(problems));
    }

    private void validate(Environment environment, List<String> problems) {
        if (datasource.url.isBlank()) {
            problems.add("SPRING_DATASOURCE_URL is not set");
        }
        String jwtSecret = environment.getProperty("jwt.secret", "");
        if (!isSigningKey(jwtSecret)) {
            problems.add("jwt.secret is not a base64 key of at least 32 bytes");
        } else if (!dryRun && !jwtSecret.equals(variable(environment, SIGNING_KEY_VARIABLE))) {
            problems.add("the signing key must be supplied through " + SIGNING_KEY_VARIABLE + " for real sends");
        } else if (!dryRun && ShippedKeys.contains(jwtSecret)) {
            problems.add("the signing key must not be one that is part of the service for real sends");
        }
        if (!TOPIC_ROOT.equals(mqtt.topicPrefix)) {
            problems.add("PUSH_MQTT_TOPIC_PREFIX must be " + TOPIC_ROOT);
        }
        if (!isUrl(mqtt.url, List.of("tcp", "mqtt", "ssl", "mqtts"))) {
            problems.add("PUSH_MQTT_URL is not a tcp:// or ssl:// address");
        }
        requireService("DMS_URL", deviceManagement.url, "DMS_INTERNAL_TOKEN", deviceManagement.token, problems);
        requireService("MEDIA_INTERNAL_URL", media.url, "MEDIA_INTERNAL_TOKEN", media.token, problems);
        if (!media.snapshotHost.isBlank() && !HOST.matcher(media.snapshotHost).matches()) {
            problems.add("PUSH_SNAPSHOT_HOST is not a host name with an optional port");
        }
        if (metricsClients != null && metricsClients.stream().anyMatch(range -> AddressRanges.parse(range).isEmpty())) {
            problems.add("PUSH_METRICS_CLIENTS has an entry that is not an address or address range");
        }
    }

    /**
     * @return the value of the environment variable as the process received it; values of the same name from files,
     * the command line or system properties do not count
     */
    private static String variable(Environment environment, String name) {
        if (environment instanceof ConfigurableEnvironment configurable) {
            PropertySource<?> variables = configurable.getPropertySources()
                    .get(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
            Object value = variables == null ? null : variables.getProperty(name);
            return value == null ? null : value.toString();
        }
        return System.getenv(name);
    }

    private static void requireService(String urlName, String url, String tokenName, String token,
                                       List<String> problems) {
        if (url.isBlank()) {
            return;
        }
        if (!isUrl(url, List.of("http", "https"))) {
            problems.add(urlName + " is not an http address");
        }
        if (token.isBlank()) {
            problems.add(tokenName + " is required when " + urlName + " is set");
        }
    }

    private static boolean isUrl(String value, List<String> schemes) {
        try {
            URI uri = URI.create(value);
            return uri.getScheme() != null && schemes.contains(uri.getScheme()) && uri.getHost() != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isSigningKey(String base64) {
        try {
            return Base64.getDecoder().decode(base64.trim()).length >= 32;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Records the name of a property that cannot be converted and carries on with its default. */
    private static final class CollectingHandler extends AbstractBindHandler {
        private final List<String> problems;

        private CollectingHandler(List<String> problems) {
            this.problems = problems;
        }

        @Override
        public Object onFailure(ConfigurationPropertyName name, Bindable<?> target, BindContext context,
                                Exception error) {
            problems.add(name + " has an invalid value");
            return null;
        }
    }
}
