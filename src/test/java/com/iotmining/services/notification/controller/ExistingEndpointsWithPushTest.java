package com.iotmining.services.notification.controller;

import com.iotmining.services.notification.push.PushProperties;
import com.iotmining.services.notification.push.application.PushStatus;
import com.iotmining.services.notification.push.support.JwtSecretVariable;
import com.iotmining.services.notification.push.support.TestKeys;
import com.iotmining.services.notification.push.support.Tokens;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Push is switched on for real sends, and everything it needs is out of order: database, broker, Redis, lookups and
 * providers.
 */
@ContextConfiguration(initializers = ExistingEndpointsWithPushTest.SigningKeyVariable.class)
class ExistingEndpointsWithPushTest extends ExistingEndpointsContract {

    /** {@code JWT_SECRET} holds the configured key, as real sends require. */
    static final class SigningKeyVariable implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext context) {
            new JwtSecretVariable(KEY).initialize(context);
        }
    }

    @Autowired
    private PushStatus push;

    @Autowired
    private PushProperties settings;

    @DynamicPropertySource
    static void push(DynamicPropertyRegistry registry) {
        String prefix = "iiotedge.notification.push.";
        registry.add(prefix + "enabled", () -> true);
        registry.add(prefix + "dry-run", () -> false);
        registry.add(prefix + "retry-interval", () -> "100ms");
        registry.add(prefix + "datasource.url", () -> "jdbc:postgresql://localhost:1/test");
        registry.add(prefix + "mqtt.url", () -> "tcp://localhost:1");
        registry.add(prefix + "device-management.url", () -> "http://localhost:1");
        registry.add(prefix + "device-management.token", Tokens::newSecret);
        registry.add(prefix + "apns.key-p8-b64", () -> TestKeys.p8(TestKeys.APNS));
        registry.add(prefix + "apns.key-id", () -> "KEY1234567");
        registry.add(prefix + "apns.team-id", () -> "TEAM123456");
        registry.add(prefix + "apns.production-url", () -> "https://localhost:1");
        registry.add(prefix + "fcm.service-account-b64", () -> "unusable");
    }

    @Test
    void pushItselfIsNotAvailable() throws Exception {
        assertThat(push.isStarted()).isFalse();
        assertThat(settings.problems()).as("only outages keep it from starting").isEmpty();
        assertThat(get("/api/notifications/push/preferences").statusCode()).isEqualTo(401);
        assertThat(get("/actuator/prometheus").body()).contains("push_ready 0.0", "push_alerts_inflight 0.0",
                "push_provider_calls_inflight 0.0", "push_retries_pending 0.0",
                "push_retries_dropped_total{reason=\"overflow\"} 0.0",
                "push_retries_dropped_total{reason=\"shutdown\"} 0.0",
                "push_sent_total{kind=\"tamper_event\",platform=\"ios\",result=\"failed\"} 0.0",
                "push_suppressed_total{kind=\"unknown\",reason=\"malformed\"} 0.0",
                "push_binding_dropped_total{attempt=\"first\",kind=\"ai_event\",reason=\"storage_failed\"} 0.0");
        assertThat(get("/actuator/prometheus").body()).as("other tests of this class count into them")
                .contains("notification_internal_token_refused_total{reason=\"no_expiry\"} ",
                        "notification_internal_token_refused_total{reason=\"too_long\"} ",
                        "notification_internal_token_refused_total{reason=\"audience\"} ",
                        "notification_internal_token_refused_total{reason=\"invalid\"} ");
        assertThat(get("/actuator/info").statusCode()).isEqualTo(200);
    }
}
