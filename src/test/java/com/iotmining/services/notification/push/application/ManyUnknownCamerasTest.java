package com.iotmining.services.notification.push.application;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.iotmining.services.notification.push.PushProperties;
import com.iotmining.services.notification.push.domain.DeviceToken;
import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.domain.Installation;
import com.iotmining.services.notification.push.domain.Platform;
import com.iotmining.services.notification.push.domain.PushMessage;
import com.iotmining.services.notification.push.domain.PushPreferences;
import com.iotmining.services.notification.push.domain.Recipient;
import com.iotmining.services.notification.push.infrastructure.CameraDirectory;
import com.iotmining.services.notification.push.infrastructure.InstallationRepository;
import com.iotmining.services.notification.push.support.CameraMessages;
import com.iotmining.services.notification.push.support.LogCapture;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.ArgumentCaptor;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.iotmining.services.notification.push.support.CameraMessages.TIME;
import static com.iotmining.services.notification.push.support.CameraMessages.message;
import static com.iotmining.services.notification.push.support.CameraMessages.topic;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Many events from cameras that device-management does not know, with the real directory of cameras. */
class ManyUnknownCamerasTest {

    private static final UUID DEVICE = UUID.randomUUID();
    private static final UUID TENANT = UUID.randomUUID();
    private static final Instant NOW = Instant.parse("2026-12-17T18:00:00Z");

    @RegisterExtension
    static final WireMockExtension DEVICES = WireMockExtension.newInstance().build();

    private final InstallationRepository installations = mock(InstallationRepository.class);
    private final PushDispatcher dispatcher = mock(PushDispatcher.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicInteger acknowledged = new AtomicInteger();
    private volatile long now;
    /** Added to the real clock, for the tests that wait in real time. */
    private volatile long jump;

    private PushRouter router;

    @BeforeEach
    void setUp() {
        DEVICES.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(404)));
        DEVICES.stubFor(any(anyUrl()).withQueryParam("firmwareId", equalTo(CameraMessages.CAMERA))
                .willReturn(okJson("{\"deviceId\":\"" + DEVICE + "\",\"tenantId\":\"" + TENANT + "\","
                        + "\"name\":\"Gate 2\",\"allowedIds\":[\"" + TENANT + "\"]}")));
        when(installations.findRecipients(anySet())).thenReturn(List.of(new Recipient(
                new Installation(UUID.randomUUID(), UUID.randomUUID(), TENANT, Platform.ANDROID, false,
                        new DeviceToken("t".repeat(40)), null), PushPreferences.DEFAULTS)));

        router = router(nanos -> now += nanos);
    }

    private PushRouter router(CameraDirectory.Sleeper sleeper) {
        return router(() -> now, sleeper);
    }

    /** Waits in real time, as the service does. */
    private PushRouter realTimeRouter() {
        return router(() -> System.nanoTime() + jump, nanos -> Thread.sleep(Duration.ofNanos(nanos)));
    }

    private PushRouter router(LongSupplier clock, CameraDirectory.Sleeper sleeper) {
        PushMetrics metrics = new PushMetrics(registry);
        CameraDirectory cameras = new CameraDirectory(
                new PushProperties.DeviceManagement(DEVICES.baseUrl(), "service-token"),
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(), metrics, clock, sleeper);
        Duration ten = Duration.ofSeconds(10);
        Duration minutes = Duration.ofMinutes(10);
        return new PushRouter(new EventParser(), new EventAge(Duration.ofSeconds(60), Duration.ofHours(12)),
                new SourceGate(new PushProperties.Gate(ten, ten, ten, ten, Duration.ofSeconds(30), minutes, minutes, 10),
                        System::nanoTime),
                cameras, installations, new MessageFormatter(), dispatcher, metrics, executor,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    private void receive(String camera, EventKind kind) throws InterruptedException {
        router.accept(topic(camera, kind), message(camera, kind, TIME, TIME, CameraMessages.payload(kind)),
                acknowledged::incrementAndGet);
    }

    private void settle() throws InterruptedException {
        router.drain(Duration.ofSeconds(20));
        router.resume();
    }

    private double lookupFailed(EventKind kind) {
        return suppressed(kind, "lookup_failed");
    }

    private double suppressed(EventKind kind, String reason) {
        Counter counter = registry.find("push.suppressed").tags("kind", kind.topic(), "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    private List<PushMessage> alerts() throws Exception {
        ArgumentCaptor<PushMessage> alerts = ArgumentCaptor.captor();
        verify(dispatcher, org.mockito.Mockito.atLeast(0))
                .deliver(alerts.capture(), org.mockito.ArgumentMatchers.any(), anyLong());
        return alerts.getAllValues();
    }

    private static int lookupsOf(String prefix) {
        return DEVICES.findAll(anyRequestedFor(anyUrl()).withQueryParam("firmwareId", matching(prefix + ".*"))).size();
    }

    @Test
    void aTamperOfAKnownCameraIsDeliveredAfterManyEventsOfUnknownCameras() throws Exception {
        receive(CameraMessages.CAMERA, EventKind.AI);
        settle();
        now += Duration.ofMinutes(11).toNanos();

        String text;
        try (LogCapture log = new LogCapture()) {
            for (int i = 0; i < 200; i++) {
                receive("unknown-" + i, i % 2 == 0 ? EventKind.MOTION : EventKind.AI);
            }
            settle();
            receive(CameraMessages.CAMERA, EventKind.TAMPER);
            settle();
            text = log.text();
        }

        ArgumentCaptor<PushMessage> alerts = ArgumentCaptor.captor();
        verify(dispatcher, atLeastOnce()).deliver(alerts.capture(), org.mockito.ArgumentMatchers.any(), anyLong());
        assertThat(alerts.getAllValues()).extracting(PushMessage::kind).containsExactly(EventKind.AI, EventKind.TAMPER);
        assertThat(alerts.getAllValues().getLast().deviceId()).isEqualTo(DEVICE);
        assertThat(lookupFailed(EventKind.TAMPER)).isZero();
        assertThat(lookupFailed(EventKind.MOTION) + lookupFailed(EventKind.AI)).isEqualTo(195);
        assertThat(DEVICES.findAll(anyRequestedFor(anyUrl()).withQueryParam("firmwareId", matching("unknown-.*"))))
                .hasSize(CameraDirectory.UNKNOWN_LOOKUPS_PER_SECOND);
        assertThat(acknowledged).hasValue(202);
        assertThat(text.lines().filter(line -> line.startsWith(CameraDirectory.class.getName() + " Camera lookup failed")))
                .hasSize(1);
    }

    @Test
    void aTamperWaitsForALookupWhenKnownCamerasUsedThemAll() throws Exception {
        for (int i = 0; i < CameraDirectory.KNOWN_LOOKUPS_PER_SECOND; i++) {
            DEVICES.stubFor(any(anyUrl()).withQueryParam("firmwareId", equalTo("busy-" + i))
                    .willReturn(okJson("{\"deviceId\":\"" + UUID.randomUUID() + "\",\"tenantId\":\"" + TENANT + "\","
                            + "\"allowedIds\":[\"" + TENANT + "\"]}")));
        }
        receive(CameraMessages.CAMERA, EventKind.AI);
        for (int i = 0; i < CameraDirectory.KNOWN_LOOKUPS_PER_SECOND; i++) {
            if (i % CameraDirectory.UNKNOWN_LOOKUPS_PER_SECOND == CameraDirectory.UNKNOWN_LOOKUPS_PER_SECOND - 1) {
                settle();
                now += Duration.ofSeconds(1).toNanos();
            }
            receive("busy-" + i, EventKind.RULE);
        }
        settle();
        now += Duration.ofMinutes(11).toNanos();
        for (int i = 0; i < CameraDirectory.KNOWN_LOOKUPS_PER_SECOND; i++) {
            receive("busy-" + i, EventKind.CORRELATED);
        }
        settle();

        receive(CameraMessages.CAMERA, EventKind.TAMPER);
        settle();

        ArgumentCaptor<PushMessage> alerts = ArgumentCaptor.captor();
        verify(dispatcher, atLeastOnce()).deliver(alerts.capture(), org.mockito.ArgumentMatchers.any(), anyLong());
        assertThat(alerts.getAllValues()).filteredOn(alert -> alert.kind() == EventKind.TAMPER).singleElement()
                .satisfies(alert -> assertThat(alert.deviceId()).isEqualTo(DEVICE));
        assertThat(lookupFailed(EventKind.TAMPER)).isZero();
        assertThat(Set.copyOf(alerts.getAllValues().stream().map(PushMessage::kind).toList()))
                .contains(EventKind.CORRELATED);
    }

    @Test
    void tampersOfUnknownCamerasDoNotHoldUpATamperOfAKnownCamera() throws Exception {
        router = realTimeRouter();
        receive(CameraMessages.CAMERA, EventKind.AI);
        settle();
        jump += Duration.ofMinutes(11).toNanos();

        long start = System.nanoTime();
        for (int i = 0; i < 300; i++) {
            receive("unknown-" + UUID.randomUUID(), EventKind.TAMPER);
        }
        receive(CameraMessages.CAMERA, EventKind.TAMPER);
        long delivered = System.nanoTime();
        settle();
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        assertThat(Duration.ofNanos(delivered - start)).as("intake does not stall").isLessThan(Duration.ofSeconds(3));
        assertThat(took).as("queued events wait at most 5 seconds").isLessThan(Duration.ofSeconds(8));
        assertThat(alerts()).filteredOn(alert -> alert.kind() == EventKind.TAMPER).singleElement()
                .satisfies(alert -> assertThat(alert.deviceId()).isEqualTo(DEVICE));
        assertThat(lookupsOf("unknown-")).as("never more than the lookups of each second")
                .isLessThanOrEqualTo(CameraDirectory.UNKNOWN_LOOKUPS_PER_SECOND * (int) (took.toSeconds() + 2));
        assertThat(lookupFailed(EventKind.TAMPER) + suppressed(EventKind.TAMPER, "unregistered")).isEqualTo(300);
        assertThat(acknowledged).hasValue(302);
    }

    @Test
    void afterARestartTheTampersOfRegisteredCamerasAreAllDelivered() throws Exception {
        router = realTimeRouter();
        DEVICES.stubFor(any(anyUrl()).withQueryParam("firmwareId", matching("cold-.*"))
                .willReturn(okJson("{\"deviceId\":\"" + DEVICE + "\",\"tenantId\":\"" + TENANT + "\","
                        + "\"allowedIds\":[\"" + TENANT + "\"]}")));

        long start = System.nanoTime();
        for (int i = 0; i < 20; i++) {
            receive("cold-" + i, EventKind.TAMPER);
        }
        settle();
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        assertThat(alerts()).filteredOn(alert -> alert.kind() == EventKind.TAMPER).hasSize(20);
        assertThat(lookupFailed(EventKind.TAMPER)).isZero();
        assertThat(lookupsOf("cold-")).isEqualTo(20);
        assertThat(took).as("5 lookups per second").isLessThan(Duration.ofSeconds(5));
        assertThat(acknowledged).hasValue(20);
    }

    @Test
    void aTamperOfACameraNotRememberedAmongManyUnknownTampersIsDeliveredOrCounted() throws Exception {
        router = realTimeRouter();

        long start = System.nanoTime();
        for (int i = 0; i < 300; i++) {
            receive("unknown-" + UUID.randomUUID(), EventKind.TAMPER);
        }
        receive(CameraMessages.CAMERA, EventKind.TAMPER);
        settle();
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        boolean delivered = alerts().stream().anyMatch(alert -> alert.kind() == EventKind.TAMPER);
        double ended = lookupFailed(EventKind.TAMPER) + suppressed(EventKind.TAMPER, "unregistered");
        assertThat(ended).isEqualTo(delivered ? 300 : 301);
        assertThat(took).isLessThan(Duration.ofSeconds(8));
        assertThat(acknowledged).as("every event is acknowledged").hasValue(301);
    }
}
