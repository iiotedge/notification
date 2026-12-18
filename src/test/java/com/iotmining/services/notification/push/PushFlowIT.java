package com.iotmining.services.notification.push;

import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.iotmining.services.notification.push.application.EventParser;
import com.iotmining.services.notification.push.application.PushDispatcher;
import com.iotmining.services.notification.push.application.PushJson;
import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.domain.Platform;
import com.iotmining.services.notification.push.infrastructure.InstallationRepository;
import com.iotmining.services.notification.push.support.CameraMessages;
import com.iotmining.services.notification.push.support.LogCapture;
import com.iotmining.services.notification.push.support.PushEnvironment;
import com.iotmining.services.notification.push.support.PushEnvironment.Phone;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.iotmining.services.notification.push.support.CameraMessages.TAMPER;
import static com.iotmining.services.notification.push.support.CameraMessages.TIME;
import static com.iotmining.services.notification.push.support.PushEnvironment.SERVICES;
import static com.iotmining.services.notification.push.support.PushEnvironment.TOKENS;
import static com.iotmining.services.notification.push.support.PushEnvironment.call;
import static com.iotmining.services.notification.push.support.PushEnvironment.calls;
import static com.iotmining.services.notification.push.support.PushEnvironment.jdbc;
import static com.iotmining.services.notification.push.support.PushEnvironment.newPhone;
import static com.iotmining.services.notification.push.support.PushEnvironment.provisionCamera;
import static com.iotmining.services.notification.push.support.PushEnvironment.publish;
import static com.iotmining.services.notification.push.support.PushEnvironment.register;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** From the camera to the push services, with a real broker, database and Redis. */
class PushFlowIT {

    private static ConfigurableApplicationContext service;

    /** A new camera per test, because the gate remembers the cameras. */
    private final String camera = "cam-" + UUID.randomUUID();
    private final UUID tenant = UUID.randomUUID();

    private UUID deviceId;

    @BeforeAll
    static void start() {
        PushEnvironment.reset();
        // Without a window, only the claims keep an event from being sent twice.
        service = PushEnvironment.start("--iiotedge.notification.push.gate.tamper=0s");
    }

    @AfterAll
    static void stop() {
        service.close();
    }

    @BeforeEach
    void setUp() {
        PushEnvironment.reset();
        PushEnvironment.awaitReady(service);
        await().atMost(Duration.ofSeconds(30)).until(() -> metric("push_ready") == 1);
        deviceId = provisionCamera(camera, tenant);
    }

    private static double metric(String name) {
        String metrics = call(service, "GET", "/actuator/prometheus", "none", "").body();
        Matcher line = Pattern.compile("^" + Pattern.quote(name) + " (\\S+)$", Pattern.MULTILINE).matcher(metrics);
        return line.find() ? Double.parseDouble(line.group(1)) : 0;
    }

    /** Waits for the calls, and then long enough for one that should not come. */
    private static void assertCalls(Phone... phones) throws InterruptedException {
        await().atMost(Duration.ofSeconds(10)).until(() -> calls().size() >= phones.length);
        Thread.sleep(700);
        assertThat(calls()).containsOnlyKeys(List.of(phones).stream().map(Phone::token).toList());
        assertThat(calls().values()).containsOnly(1L);
    }

    private void tamper(long timestampMs) {
        publish(camera, EventKind.TAMPER, timestampMs, timestampMs, TAMPER);
    }

    @Test
    void oneEventIsOneCallPerPhoneOfThoseWhoMaySeeTheCamera() throws Exception {
        UUID customerUser = UUID.randomUUID();
        UUID customerTenant = UUID.randomUUID();
        deviceId = provisionCamera(camera, tenant, customerUser, customerTenant);
        Phone iphone = register(service, tenant, Platform.IOS);
        Phone android = register(service, tenant, Platform.ANDROID);
        Phone second = register(service, newPhone(android.userId(), tenant, Platform.IOS));
        Phone byUser = register(service, newPhone(customerUser, UUID.randomUUID(), Platform.ANDROID));
        Phone byCustomer = register(service, customerTenant, Platform.IOS);
        register(service, UUID.randomUUID(), Platform.IOS);
        register(service, UUID.randomUUID(), Platform.ANDROID);
        double before = metric("push_latency_seconds_count{kind=\"ai_event\",platform=\"ios\"}");

        publish(camera, EventKind.AI, TIME, TIME + 50, CameraMessages.AI);

        assertCalls(iphone, android, second, byUser, byCustomer);
        assertThat(metric("push_latency_seconds_count{kind=\"ai_event\",platform=\"ios\"}") - before).isEqualTo(3);
        var alert = PushJson.read(SERVICES.findAll(postRequestedFor(urlPathMatching("/3/device/" + iphone.token())))
                .getFirst().getBody()).orElseThrow();
        assertThat(alert.path("aps").path("alert").path("title").asText()).isEqualTo("Gate 2");
        assertThat(alert.path("aps").path("badge").asInt()).isEqualTo(1);
        assertThat(alert.path("link").asText()).startsWith("iiotedge://liveplay/" + deviceId + "?event=");
    }

    @Test
    void anEventThatArrivesTwiceIsSentOnce() throws Exception {
        Phone iphone = register(service, tenant, Platform.IOS);
        Phone android = register(service, tenant, Platform.ANDROID);
        String duplicates = "push_suppressed_total{kind=\"tamper_event\",reason=\"duplicate\"}";
        double before = metric(duplicates);

        tamper(TIME);
        assertCalls(iphone, android);
        publish(camera, EventKind.TAMPER, TIME, TIME + 30_000, TAMPER);
        await().atMost(Duration.ofSeconds(10)).until(() -> metric(duplicates) - before == 2);

        assertCalls(iphone, android);
    }

    @Test
    void theSameEventInParallelIsSentOnce() throws Exception {
        Phone[] phones = new Phone[20];
        for (int i = 0; i < phones.length; i++) {
            phones[i] = register(service, tenant, i % 2 == 0 ? Platform.IOS : Platform.ANDROID);
        }
        for (int i = 0; i < 5; i++) {
            publish(camera, EventKind.TAMPER, TIME, TIME + i, TAMPER);
        }
        assertCalls(phones);
    }

    @Test
    void followsThePreferencesOfTheUser() throws Exception {
        Phone on = register(service, tenant, Platform.IOS);
        Phone off = register(service, tenant, Platform.IOS);
        HttpResponse<String> stored = call(service, "PUT", "/api/notifications/push/preferences",
                TOKENS.user(off.userId(), tenant),
                "{\"enabled\":true,\"cameras\":{\"" + deviceId.toString().toUpperCase() + "\":false}}");
        assertThat(stored.statusCode()).isEqualTo(200);
        assertThat(call(service, "GET", "/api/notifications/push/preferences", TOKENS.user(off.userId(), tenant), "")
                .body()).isEqualTo(stored.body()).contains(deviceId.toString());

        tamper(TIME);
        assertCalls(on);
    }

    @Test
    void thePhoneThatLoggedOutGetsNothingMore() throws Exception {
        Phone stays = register(service, tenant, Platform.IOS);
        Phone leaves = register(service, newPhone(stays.userId(), tenant, Platform.ANDROID));
        Phone revoked = register(service, tenant, Platform.ANDROID);
        String internal = "/api/notifications/internal/push/users/";

        assertThat(call(service, "DELETE", internal + UUID.randomUUID() + "/installations/" + stays.installationId(),
                TOKENS.internal(), "").statusCode()).as("another user").isEqualTo(204);
        assertThat(call(service, "DELETE", "/api/notifications/push/devices/" + stays.installationId(),
                TOKENS.user(revoked.userId(), tenant), "").statusCode()).as("another user").isEqualTo(204);
        assertThat(call(service, "DELETE", internal + leaves.userId() + "/installations/" + leaves.installationId(),
                TOKENS.internal(), "").statusCode()).isEqualTo(204);
        assertThat(call(service, "DELETE", internal + revoked.userId() + "/installations", TOKENS.internal(), "")
                .statusCode()).isEqualTo(204);

        tamper(TIME);
        assertCalls(stays);
    }

    @Test
    void anInternalDeleteWithAnInstantKeepsPhonesRegisteredAtOrAfterIt() {
        String internal = "/api/notifications/internal/push/users/";
        UUID user = UUID.randomUUID();
        Phone before = register(service, newPhone(user, tenant, Platform.IOS));
        Phone same = register(service, newPhone(user, tenant, Platform.ANDROID));
        Phone after = register(service, newPhone(user, tenant, Platform.IOS));
        Instant cut = Instant.parse("2026-12-17T08:35:00.123Z");
        seenAt(before, cut.minusMillis(1));
        seenAt(same, cut);
        seenAt(after, cut.plusMillis(1));
        String one = internal + user + "/installations/" + same.installationId() + "?registeredBefore=";
        String all = internal + user + "/installations?registeredBefore=";

        assertThat(call(service, "DELETE", one + cut.toEpochMilli(), TOKENS.internal(), "").statusCode())
                .isEqualTo(204);
        assertThat(installationsOf(user)).containsExactlyInAnyOrder(before.installationId(), same.installationId(),
                after.installationId());
        assertThat(call(service, "DELETE", one + (cut.toEpochMilli() + 1), TOKENS.internal(), "").statusCode())
                .isEqualTo(204);
        assertThat(installationsOf(user)).containsExactlyInAnyOrder(before.installationId(), after.installationId());

        assertThat(call(service, "DELETE", all + (cut.toEpochMilli() + 1), TOKENS.internal(), "").statusCode())
                .isEqualTo(204);
        assertThat(installationsOf(user)).containsExactly(after.installationId());
        assertThat(call(service, "DELETE", all + (cut.toEpochMilli() + 1), TOKENS.internal(), "").statusCode())
                .as("nothing left to remove").isEqualTo(204);
        assertThat(call(service, "DELETE", all + "soon", TOKENS.internal(), "").statusCode()).isEqualTo(400);
        assertThat(installationsOf(user)).containsExactly(after.installationId());

        assertThat(call(service, "DELETE", internal + user + "/installations", TOKENS.internal(), "").statusCode())
                .isEqualTo(204);
        assertThat(installationsOf(user)).isEmpty();
    }

    @Test
    void aPhoneThatSignsInAgainBeforeALateDeleteKeepsItsRegistration() {
        Phone phone = register(service, tenant, Platform.IOS);
        Instant signedOut = Instant.now().minusSeconds(5);
        seenAt(phone, signedOut.minusSeconds(60));
        register(service, phone);

        assertThat(call(service, "DELETE", "/api/notifications/internal/push/users/" + phone.userId()
                + "/installations?registeredBefore=" + signedOut.toEpochMilli(), TOKENS.internal(), "").statusCode())
                .isEqualTo(204);
        assertThat(installationsOf(phone.userId())).containsExactly(phone.installationId());
    }

    private static void seenAt(Phone phone, Instant instant) {
        jdbc().sql("UPDATE ntf_push_installation SET last_seen_at = ? WHERE installation_id = ?")
                .params(instant.atOffset(ZoneOffset.UTC), phone.installationId()).update();
    }

    private static List<UUID> installationsOf(UUID user) {
        return jdbc().sql("SELECT installation_id FROM ntf_push_installation WHERE user_id = ?").param(user)
                .query(UUID.class).list();
    }

    @Test
    void aUserNeverHasMoreThanTwentyPhonesEvenWhenTheyRegisterAtOnce() throws Exception {
        UUID user = UUID.randomUUID();
        List<Future<Phone>> registrations = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 40; i++) {
                registrations.add(executor.submit(() -> register(service, newPhone(user, tenant, Platform.ANDROID))));
            }
        }
        for (Future<Phone> registration : registrations) {
            assertThat(registration.get()).isNotNull();
        }
        assertThat(installationsOf(user)).hasSize(20);
    }

    @Test
    void aTamperThatTheProviderCouldNotTakeIsSentOnceMoreAfterTheWaitItAskedFor() throws Exception {
        Phone phone = register(service, tenant, Platform.ANDROID);
        SERVICES.stubFor(post(urlEqualTo(PushEnvironment.FCM_PATH)).inScenario("busy")
                .whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withStatus(503).withHeader("Retry-After", "1")
                        .withBody("{\"error\":{\"status\":\"UNAVAILABLE\"}}"))
                .willSetStateTo("available"));
        SERVICES.stubFor(post(urlEqualTo(PushEnvironment.FCM_PATH)).inScenario("busy")
                .whenScenarioStateIs("available")
                .willReturn(okJson("{\"name\":\"projects/test-project/messages/2\"}")));
        double retriesBefore = metric("push_retries_total{kind=\"tamper_event\",platform=\"android\"}");

        String text;
        try (LogCapture log = new LogCapture()) {
            tamper(TIME);
            await().atMost(Duration.ofSeconds(10)).until(() -> log.text().contains("Camera message acknowledged (QoS 1)"));
            assertThat(calls()).as("acknowledged while the retry waits").containsExactly(Map.entry(phone.token(), 1L));
            await().atMost(Duration.ofSeconds(20)).until(() -> log.text().contains("push result=sent"));
            Thread.sleep(700);
            text = log.text();
        }

        List<LoggedRequest> sends = SERVICES.findAll(postRequestedFor(urlEqualTo(PushEnvironment.FCM_PATH)));
        assertThat(sends).hasSize(2);
        assertThat(Duration.between(sends.get(0).getLoggedDate().toInstant(), sends.get(1).getLoggedDate().toInstant()))
                .as("the least wait after a 503 of this provider").isGreaterThanOrEqualTo(Duration.ofSeconds(10));
        assertThat(text).contains("retries=1");
        assertThat(metric("push_retries_total{kind=\"tamper_event\",platform=\"android\"}") - retriesBefore)
                .isEqualTo(1);
    }

    @Test
    void aRetryGoesOnlyToAPhoneThatIsStillRegisteredToTheSameUser() throws Exception {
        Phone removed = register(service, tenant, Platform.ANDROID);
        Phone rebound = register(service, tenant, Platform.ANDROID);
        Phone moved = register(service, tenant, Platform.ANDROID);
        SERVICES.stubFor(post(urlEqualTo(PushEnvironment.FCM_PATH))
                .willReturn(aResponse().withStatus(503).withHeader("Retry-After", "1")
                        .withBody("{\"error\":{\"status\":\"UNAVAILABLE\"}}")));
        String retries = "push_retries_total{kind=\"tamper_event\",platform=\"android\"}";
        double retriesBefore = metric(retries);
        String ended = PushDispatcher.class.getName() + " push result=dropped";
        String dropped = "push_binding_dropped_total{attempt=\"retry\",kind=\"tamper_event\",reason=\"unregistered\"}";
        double droppedBefore = metric(dropped);
        String failed = "push_sent_total{kind=\"tamper_event\",platform=\"android\",result=\"failed\"}";
        double failedBefore = metric(failed);

        try (LogCapture log = new LogCapture()) {
            tamper(TIME);
            await().atMost(Duration.ofSeconds(10)).until(() -> calls().size() == 3);
            assertThat(call(service, "DELETE", "/api/notifications/internal/push/users/" + removed.userId()
                    + "/installations/" + removed.installationId(), TOKENS.internal(), "").statusCode())
                    .isEqualTo(204);
            register(service, new Phone(rebound.installationId(), UUID.randomUUID(), tenant, Platform.ANDROID,
                    rebound.token()));
            register(service, new Phone(moved.installationId(), moved.userId(), UUID.randomUUID(), Platform.ANDROID,
                    moved.token()));

            await().atMost(Duration.ofSeconds(25)).until(() -> log.text().lines()
                    .filter(line -> line.startsWith(ended) && line.contains("reason=unregistered")).count() == 3);
            Thread.sleep(700);
        }

        assertThat(calls()).containsOnly(Map.entry(removed.token(), 1L), Map.entry(rebound.token(), 1L),
                Map.entry(moved.token(), 1L));
        assertThat(metric(retries) - retriesBefore).isZero();
        assertThat(metric(dropped) - droppedBefore).isEqualTo(3);
        assertThat(metric(failed) - failedBefore).isZero();
    }

    @Test
    void aTokenBelongsToTheLastPhoneThatRegisteredIt() throws Exception {
        Phone first = register(service, tenant, Platform.IOS);
        UUID otherTenant = UUID.randomUUID();
        register(service, new Phone(UUID.randomUUID(), UUID.randomUUID(), otherTenant, Platform.IOS, first.token()));
        Phone changedHands = register(service, tenant, Platform.ANDROID);
        register(service, new Phone(changedHands.installationId(), UUID.randomUUID(), otherTenant, Platform.ANDROID,
                changedHands.token()));
        Phone remaining = register(service, tenant, Platform.ANDROID);

        tamper(TIME);
        assertCalls(remaining);
        assertThat(jdbc().sql("SELECT count(*) FROM ntf_push_installation").query(Long.class).single()).isEqualTo(3);
    }

    @Test
    void aUserKeepsTheTwentyPhonesSeenLast() {
        UUID user = UUID.randomUUID();
        Phone first = register(service, newPhone(user, tenant, Platform.IOS));
        Phone second = register(service, newPhone(user, tenant, Platform.IOS));
        for (int i = 0; i < 18; i++) {
            register(service, newPhone(user, tenant, Platform.IOS));
        }
        register(service, first);
        Phone last = register(service, newPhone(user, tenant, Platform.IOS));

        List<UUID> kept = jdbc().sql("SELECT installation_id FROM ntf_push_installation WHERE user_id = ?")
                .param(user).query(UUID.class).list();
        assertThat(kept).hasSize(20).contains(first.installationId(), last.installationId())
                .doesNotContain(second.installationId());
    }

    @Test
    void aPhoneThatAppleNoLongerKnowsIsRemovedUnlessItRegisteredAgain() throws Exception {
        Phone gone = register(service, tenant, Platform.IOS);
        Phone returned = register(service, tenant, Platform.IOS);
        Instant now = Instant.now();
        for (Map.Entry<Phone, Instant> invalidSince
                : Map.of(gone, now.plusSeconds(60), returned, now.minusSeconds(60)).entrySet()) {
            SERVICES.stubFor(post(urlPathMatching("/3/device/" + invalidSince.getKey().token()))
                    .willReturn(aResponse().withStatus(410).withBody("{\"reason\":\"Unregistered\",\"timestamp\":"
                            + invalidSince.getValue().toEpochMilli() + "}")));
        }

        tamper(TIME);
        assertCalls(gone, returned);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(jdbc().sql("SELECT installation_id FROM ntf_push_installation").query(UUID.class).list())
                        .containsExactly(returned.installationId()));
    }

    @Test
    void phonesNotSeenForSixtyDaysGetNothingAndArePurged() throws Exception {
        Phone recent = register(service, tenant, Platform.IOS);
        Phone old = register(service, tenant, Platform.IOS);
        seen(recent, 59);
        seen(old, 61);

        tamper(TIME);
        assertCalls(recent);

        assertThat(service.getBean(InstallationRepository.class).purge()).isEqualTo(1);
        assertThat(jdbc().sql("SELECT installation_id FROM ntf_push_installation").query(UUID.class).list())
                .containsExactly(recent.installationId());
    }

    private static void seen(Phone phone, int daysAgo) {
        jdbc().sql("UPDATE ntf_push_installation SET last_seen_at = now() - make_interval(days => ?) "
                + "WHERE installation_id = ?").params(daysAgo, phone.installationId()).update();
    }

    @Test
    void theBadgeCountsUntilTheUserHasReadEverything() throws Exception {
        Phone phone = register(service, tenant, Platform.IOS);
        tamper(TIME);
        tamper(TIME + 1);
        await().atMost(Duration.ofSeconds(10)).until(() -> PushEnvironment.callCount() == 2);
        assertThat(call(service, "POST", "/api/notifications/push/read-all", TOKENS.user(phone.userId(), tenant), "")
                .statusCode()).isEqualTo(204);
        tamper(TIME + 2);
        await().atMost(Duration.ofSeconds(10)).until(() -> PushEnvironment.callCount() == 3);

        assertThat(SERVICES.findAll(postRequestedFor(urlPathMatching("/3/device/.*")))).extracting(request ->
                        PushJson.read(request.getBody()).orElseThrow().path("aps").path("badge").asInt())
                .containsExactlyInAnyOrder(1, 2, 1);
    }

    @Test
    void aBadgeCountOutOfRangeSendsTheAlertWithoutANumber() throws Exception {
        Phone large = register(service, tenant, Platform.IOS);
        Phone text = register(service, tenant, Platform.IOS);
        PushEnvironment.redis("SET", "ntf:push:badge:" + large.userId(), "3000000000");
        PushEnvironment.redis("SET", "ntf:push:badge:" + text.userId(), "many");

        tamper(TIME);

        assertCalls(large, text);
        assertThat(SERVICES.findAll(postRequestedFor(urlPathMatching("/3/device/.*")))).extracting(request ->
                PushJson.read(request.getBody()).orElseThrow().path("aps").has("badge")).containsOnly(false);
    }

    @Test
    void aClaimOnlyDecidesWhetherTheSameEventReachesTheSamePhoneAgain() throws Exception {
        Phone claimed = register(service, tenant, Platform.ANDROID);
        Phone other = register(service, tenant, Platform.ANDROID);
        String eventId = new EventParser().parse(CameraMessages.topic(camera, EventKind.TAMPER),
                CameraMessages.message(camera, EventKind.TAMPER, TIME, TIME, TAMPER)).getFirst().eventId();
        PushEnvironment.redis("SET", "ntf:push:sent:" + eventId + ":" + claimed.installationId(), "set elsewhere");

        tamper(TIME);
        assertCalls(other);

        PushEnvironment.redis("FLUSHALL");
        tamper(TIME);
        await().atMost(Duration.ofSeconds(10)).until(() -> PushEnvironment.callCount() == 3);
        Thread.sleep(700);
        assertThat(calls()).containsOnly(Map.entry(claimed.token(), 1L), Map.entry(other.token(), 2L));
    }

    @Test
    void aCameraThatIsNotProvisionedAlertsNobody() throws Exception {
        register(service, tenant, Platform.IOS);
        publish("unknown-" + camera, EventKind.TAMPER, TIME, TIME, TAMPER);
        Thread.sleep(1_500);
        assertThat(calls()).isEmpty();
    }

    @Test
    void theModuleKeepsItsOwnMigrationHistory() {
        assertThat(jdbc().sql("SELECT version FROM flyway_schema_history").query(String.class).list())
                .containsExactly("203001010000");
        assertThat(jdbc().sql("SELECT version FROM ntf_schema_history WHERE type = 'SQL' AND success")
                .query(String.class).list()).containsExactly("202612171200");
    }

    @Test
    void noLogShowsAPhoneToken() throws Exception {
        Phone iphone = newPhone(UUID.randomUUID(), tenant, Platform.IOS);
        Phone android = newPhone(UUID.randomUUID(), tenant, Platform.ANDROID);
        Phone invalid = newPhone(UUID.randomUUID(), tenant, Platform.IOS);
        Phone failing = newPhone(UUID.randomUUID(), tenant, Platform.IOS);
        SERVICES.stubFor(post(urlPathMatching("/3/device/" + invalid.token())).willReturn(aResponse().withStatus(410)));
        // Longer than the 10 seconds an answer may take.
        SERVICES.stubFor(post(urlPathMatching("/3/device/" + failing.token()))
                .willReturn(aResponse().withFixedDelay(12_000)));
        List<Phone> phones = List.of(iphone, android, invalid, failing);

        String text;
        try (LogCapture log = new LogCapture()) {
            phones.forEach(phone -> register(service, phone));
            // The database refuses this row, and its error message would quote it.
            jdbc().sql("ALTER TABLE ntf_push_installation ADD CONSTRAINT test CHECK (platform = 'ios') NOT VALID")
                    .update();
            assertThat(call(service, "PUT", "/api/notifications/push/devices/" + android.installationId(),
                    TOKENS.mobile(android.userId(), tenant, android.installationId()),
                    "{\"platform\":\"android\",\"token\":\"" + android.token() + "\"}").statusCode()).isEqualTo(503);
            jdbc().sql("ALTER TABLE ntf_push_installation DROP CONSTRAINT test").update();
            tamper(TIME);
            await().atMost(Duration.ofSeconds(25)).until(() -> log.text().contains("push result=unknown"));
            text = log.text();
        }

        for (Phone phone : phones) {
            String end = phone.token().substring(phone.token().length() - 7);
            assertThat(text.lines().filter(line -> line.contains(end))).as("lines that show more than six characters")
                    .isEmpty();
            assertThat(text).contains("***" + end.substring(1));
        }
        assertThat(text).as("the credential for other services").doesNotContain("service-token");
    }
}
