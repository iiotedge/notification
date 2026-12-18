package com.iotmining.services.notification.push;

import com.iotmining.services.notification.push.application.PushStatus;
import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.domain.Platform;
import com.iotmining.services.notification.push.support.CameraMessages;
import com.iotmining.services.notification.push.support.LogCapture;
import com.iotmining.services.notification.push.support.PushEnvironment;
import com.iotmining.services.notification.push.support.PushEnvironment.Phone;
import com.iotmining.services.notification.push.support.Tokens;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Duration;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.iotmining.services.notification.push.support.CameraMessages.TAMPER;
import static com.iotmining.services.notification.push.support.CameraMessages.TIME;
import static com.iotmining.services.notification.push.support.PushEnvironment.BROKER_PROXY;
import static com.iotmining.services.notification.push.support.PushEnvironment.DATABASE_PROXY;
import static com.iotmining.services.notification.push.support.PushEnvironment.REDIS_PROXY;
import static com.iotmining.services.notification.push.support.PushEnvironment.SERVICES;
import static com.iotmining.services.notification.push.support.PushEnvironment.TOKENS;
import static com.iotmining.services.notification.push.support.PushEnvironment.call;
import static com.iotmining.services.notification.push.support.PushEnvironment.callCount;
import static com.iotmining.services.notification.push.support.PushEnvironment.calls;
import static com.iotmining.services.notification.push.support.PushEnvironment.deliversLoginCode;
import static com.iotmining.services.notification.push.support.PushEnvironment.provisionCamera;
import static com.iotmining.services.notification.push.support.PushEnvironment.providersAnswer;
import static com.iotmining.services.notification.push.support.PushEnvironment.publish;
import static com.iotmining.services.notification.push.support.PushEnvironment.register;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.awaitility.Awaitility.await;

/** Whatever push needs may fail: login codes still go out, and push recovers by itself. */
class PushOutageIT {

    private static final String READY = "push_ready 1.0";

    private final String camera = "cam-" + UUID.randomUUID();
    private final UUID tenant = UUID.randomUUID();

    private ConfigurableApplicationContext service;

    @BeforeEach
    void setUp() {
        PushEnvironment.reset();
        provisionCamera(camera, tenant);
    }

    @AfterEach
    void tearDown() {
        PushEnvironment.reset();
        if (service != null) {
            service.close();
        }
    }

    private String metrics() {
        return call(service, "GET", "/actuator/prometheus", "none", "").body();
    }

    private void awaitMetric(String line) {
        await().atMost(Duration.ofSeconds(60)).until(() -> metrics().contains(line));
    }

    private int preferencesStatus() {
        return call(service, "GET", "/api/notifications/push/preferences", TOKENS.user(UUID.randomUUID(), tenant), "")
                .statusCode();
    }

    private static void awaitOneCallTo(Phone phone) throws InterruptedException {
        await().atMost(Duration.ofSeconds(20)).until(() -> callCount() > 0);
        Thread.sleep(500);
        assertThat(calls()).containsExactly(entry(phone.token(), 1L));
    }

    @Test
    void theDatabaseIsDownAtTheStart() throws Exception {
        PushEnvironment.jdbc().sql("DROP TABLE IF EXISTS ntf_push_installation, ntf_push_preference, "
                + "ntf_schema_history").update();
        DATABASE_PROXY.cut();
        service = PushEnvironment.startWithoutWaiting();
        Thread.sleep(3_000);

        assertThat(deliversLoginCode(service)).isTrue();
        assertThat(preferencesStatus()).isEqualTo(503);
        assertThat(metrics()).contains("push_ready 0.0");

        DATABASE_PROXY.restore();
        PushEnvironment.awaitReady(service);
        assertThat(PushEnvironment.hasTables()).isTrue();
        Phone phone = register(service, tenant, Platform.IOS);
        publish(camera, EventKind.TAMPER, TIME, TIME, TAMPER);
        awaitOneCallTo(phone);
    }

    @Test
    void theDatabaseGoesAwayAndTamperWaitsForIt() throws Exception {
        service = PushEnvironment.start();
        Phone phone = register(service, tenant, Platform.ANDROID);
        DATABASE_PROXY.cut();

        publish(camera, EventKind.TAMPER, TIME, TIME, TAMPER);
        publish(camera, EventKind.AI, TIME, TIME, CameraMessages.AI);
        assertThat(deliversLoginCode(service)).isTrue();
        assertThat(preferencesStatus()).isEqualTo(503);
        awaitMetric("push_suppressed_total{kind=\"ai_event\",reason=\"storage_failed\"} 1.0");
        assertThat(callCount()).isZero();

        DATABASE_PROXY.restore();
        awaitOneCallTo(phone);
        assertThat(preferencesStatus()).isEqualTo(200);
    }

    @Test
    void theBrokerIsDownAtTheStartAndGoesAwayLater() throws Exception {
        BROKER_PROXY.cut();
        service = PushEnvironment.startWithoutWaiting();
        Thread.sleep(2_000);
        assertThat(deliversLoginCode(service)).isTrue();
        assertThat(metrics()).contains("push_ready 0.0");

        BROKER_PROXY.restore();
        awaitMetric(READY);
        Phone phone = register(service, tenant, Platform.IOS);

        BROKER_PROXY.cut();
        awaitMetric("push_ready 0.0");
        assertThat(deliversLoginCode(service)).isTrue();
        assertThat(preferencesStatus()).as("the registry does not need the broker").isEqualTo(200);
        publish(camera, EventKind.TAMPER, TIME, TIME, TAMPER);
        BROKER_PROXY.restore();
        awaitMetric(READY);
        awaitOneCallTo(phone);
    }

    @Test
    void withoutRedisOnlyTamperIsSent() throws Exception {
        service = PushEnvironment.start();
        Phone phone = register(service, tenant, Platform.IOS);
        REDIS_PROXY.cut();

        publish(camera, EventKind.AI, TIME, TIME, CameraMessages.AI);
        awaitMetric("push_suppressed_total{kind=\"ai_event\",reason=\"claim_failed\"} 1.0");
        assertThat(callCount()).isZero();
        publish(camera, EventKind.TAMPER, TIME, TIME, TAMPER);
        awaitOneCallTo(phone);

        assertThat(metrics()).contains("push_claim_bypassed_total 1.0");
        assertThat(call(service, "POST", "/api/notifications/push/read-all",
                TOKENS.user(phone.userId(), tenant), "").statusCode()).isEqualTo(503);
        assertThat(deliversLoginCode(service)).isTrue();
    }

    @Test
    void theProvidersAndDeviceManagementFail() throws Exception {
        service = PushEnvironment.start();
        Phone phone = register(service, tenant, Platform.IOS);
        providersAnswer(aResponse().withStatus(503));
        publish(camera, EventKind.AI, TIME, TIME, CameraMessages.AI);
        awaitMetric("push_sent_total{kind=\"ai_event\",platform=\"ios\",result=\"failed\"} 1.0");
        // After a 503, APNs asks for 15 minutes at least: longer than a high alert stays useful.
        assertThat(callCount()).isEqualTo(1);
        assertThat(deliversLoginCode(service)).isTrue();

        providersAnswer(aResponse());
        String next = "next-" + camera;
        provisionCamera(next, tenant);
        publish(next, EventKind.AI, TIME, TIME, CameraMessages.AI);
        awaitMetric("push_sent_total{kind=\"ai_event\",platform=\"ios\",result=\"sent\"} 1.0");
        assertThat(calls()).containsOnly(entry(phone.token(), 2L));

        SERVICES.resetAll();
        publish("other-" + camera, EventKind.TAMPER, TIME, TIME, TAMPER);
        awaitMetric("push_suppressed_total{kind=\"tamper_event\",reason=\"unregistered\"} 1.0");
        assertThat(deliversLoginCode(service)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "mqtt.topic-prefix=other",
            "mqtt.url=not an address",
            "datasource.url=",
            "datasource.url=jdbc:unknown://localhost",
            "device-management.token=",
            "max-age=soon",
            "gate.max-per-minute=many"})
    void anUnusableSettingStopsOnlyPush(String setting) throws Exception {
        service = PushEnvironment.startWithoutWaiting("--iiotedge.notification.push." + setting);
        Thread.sleep(1_500);
        assertThat(service.getBean(PushStatus.class).isStarted()).isFalse();
        assertThat(preferencesStatus()).isEqualTo(503);
        assertThat(metrics()).contains("push_ready 0.0");
        assertThat(deliversLoginCode(service)).isTrue();
    }

    @Test
    void realSendsStayOffWithoutTheSigningKeyInJwtSecret() throws Exception {
        String text;
        try (LogCapture log = new LogCapture()) {
            service = PushEnvironment.startWithoutKeyVariable();
            Thread.sleep(1_500);
            text = log.text();
        }
        assertThat(service.getBean(PushStatus.class).isStarted()).isFalse();
        assertThat(preferencesStatus()).isEqualTo(503);
        assertThat(metrics()).contains("push_ready 0.0");
        assertThat(deliversLoginCode(service)).isTrue();
        assertThat(text).contains("the signing key must be supplied through JWT_SECRET for real sends")
                .doesNotContain(PushEnvironment.SECRET);
    }

    @Test
    void realSendsStayOffWithAKeyThatIsPartOfTheService() throws Exception {
        String text;
        try (LogCapture log = new LogCapture()) {
            service = PushEnvironment.startWithKey(Tokens.serviceSecret());
            Thread.sleep(1_500);
            text = log.text();
        }
        Tokens shipped = new Tokens(Tokens.serviceSecret());
        assertThat(service.getBean(PushStatus.class).isStarted()).isFalse();
        assertThat(call(service, "GET", "/api/notifications/push/preferences",
                shipped.user(UUID.randomUUID(), tenant), "").statusCode()).isEqualTo(503);
        assertThat(metrics()).contains("push_ready 0.0");
        assertThat(text).contains("the signing key must not be one that is part of the service for real sends");
        assertThat(deliversLoginCode(service, shipped)).as("login codes go out as before")
                .isTrue();
    }

    @Test
    void aDryRunNeedsNoSigningKeyInJwtSecret() {
        service = PushEnvironment.startWithoutKeyVariable("--iiotedge.notification.push.dry-run=true");
        PushEnvironment.awaitReady(service);
    }

    @Test
    void dryRunNeedsNoCredentialsAndCallsNobody() throws Exception {
        String push = "--iiotedge.notification.push.";
        service = PushEnvironment.start(push + "dry-run=true", push + "apns.key-p8-b64=", push + "apns.key-id=",
                push + "apns.team-id=", push + "fcm.service-account-b64=");
        register(service, tenant, Platform.IOS);
        register(service, tenant, Platform.ANDROID);
        publish(camera, EventKind.TAMPER, TIME, TIME, TAMPER);

        awaitMetric("push_sent_total{kind=\"tamper_event\",platform=\"ios\",result=\"dry_run\"} 1.0");
        awaitMetric("push_sent_total{kind=\"tamper_event\",platform=\"android\",result=\"dry_run\"} 1.0");
        assertThat(callCount()).isZero();
        assertThat(SERVICES.getAllServeEvents()).noneMatch(event -> event.getRequest().getUrl().equals("/token"));
    }
}
