package com.iotmining.services.notification.push.application;

import com.iotmining.services.notification.push.PushProperties;
import com.iotmining.services.notification.push.domain.Camera;
import com.iotmining.services.notification.push.domain.DeviceToken;
import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.domain.Installation;
import com.iotmining.services.notification.push.domain.Platform;
import com.iotmining.services.notification.push.domain.PushMessage;
import com.iotmining.services.notification.push.domain.PushPreferences;
import com.iotmining.services.notification.push.domain.QuietHours;
import com.iotmining.services.notification.push.domain.Recipient;
import com.iotmining.services.notification.push.infrastructure.CameraDirectory;
import com.iotmining.services.notification.push.infrastructure.CameraDirectory.LookupFailedException;
import com.iotmining.services.notification.push.infrastructure.InstallationRepository;
import com.iotmining.services.notification.push.support.CameraMessages;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.iotmining.services.notification.push.support.CameraMessages.TIME;
import static com.iotmining.services.notification.push.support.CameraMessages.message;
import static com.iotmining.services.notification.push.support.CameraMessages.topic;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PushRouterTest {

    private static final UUID DEVICE = UUID.randomUUID();
    private static final UUID TENANT = UUID.randomUUID();
    private static final Set<UUID> ALLOWED = Set.of(TENANT, UUID.randomUUID(), UUID.randomUUID());
    /** 23:30 in India. */
    private static final Instant NOW = Instant.parse("2026-12-17T18:00:00Z");

    private final CameraDirectory cameras = mock(CameraDirectory.class);
    private final InstallationRepository installations = mock(InstallationRepository.class);
    private final PushDispatcher dispatcher = mock(PushDispatcher.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicInteger acknowledged = new AtomicInteger();

    private PushRouter router;

    @BeforeEach
    void setUp() throws Exception {
        Duration ten = Duration.ofSeconds(10);
        Duration minutes = Duration.ofMinutes(10);
        router = new PushRouter(new EventParser(), new EventAge(Duration.ofSeconds(60), Duration.ofHours(12)),
                new SourceGate(new PushProperties.Gate(ten, ten, ten, ten, Duration.ofSeconds(30), minutes, minutes, 10),
                        System::nanoTime),
                cameras, installations, new MessageFormatter(), dispatcher, new PushMetrics(registry), executor,
                Clock.fixed(NOW, ZoneOffset.UTC));
        when(cameras.find(any(), any())).thenReturn(Optional.of(new Camera(DEVICE, TENANT, "Gate 2", ALLOWED)));
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    private static Recipient recipient(PushPreferences preferences) {
        return new Recipient(new Installation(UUID.randomUUID(), UUID.randomUUID(), TENANT, Platform.ANDROID, false,
                new DeviceToken("t".repeat(40)), null), preferences);
    }

    private static PushPreferences switched(EventKind kind, boolean wanted) {
        return new PushPreferences(true, Map.of(kind, wanted), null, null);
    }

    private static PushPreferences quiet(boolean allowCritical) {
        return new PushPreferences(true, Map.of(EventKind.MOTION, true, EventKind.HEALTH, true), null,
                new QuietHours(LocalTime.of(22, 0), LocalTime.of(7, 0), ZoneId.of("Asia/Kolkata"), allowCritical));
    }

    private static PushPreferences cameras(Map<UUID, Boolean> cameras) {
        return new PushPreferences(true, Map.of(), cameras, null);
    }

    private void registered(Recipient... recipients) {
        when(installations.findRecipients(any())).thenReturn(List.of(recipients));
    }

    /** Sends one event of the kind and waits until the router has finished with it. */
    private void receive(EventKind kind) throws InterruptedException {
        if (kind == EventKind.HEALTH) {
            router.accept(topic(kind), message(kind, TIME, TIME, "{\"throttled\":false}"), () -> { });
        }
        receive(kind, message(kind, TIME, TIME, CameraMessages.payload(kind)));
    }

    private void receive(EventKind kind, byte[] payload) throws InterruptedException {
        router.accept(topic(kind), payload, acknowledged::incrementAndGet);
        router.drain(Duration.ofSeconds(20));
        router.resume();
    }

    /** @return the phones the alert was given to */
    private List<Installation> delivered() throws InterruptedException {
        ArgumentCaptor<List<Installation>> phones = ArgumentCaptor.captor();
        verify(dispatcher).deliver(any(), phones.capture(), anyLong());
        return phones.getValue();
    }

    private double suppressed(EventKind kind, String reason) {
        Counter counter = registry.find("push.suppressed").tags("kind", kind.topic(), "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    @ParameterizedTest
    @EnumSource(EventKind.class)
    void sendsToThoseWhoWantTheKind(EventKind kind) throws Exception {
        Recipient on = recipient(switched(kind, true));
        Recipient off = recipient(switched(kind, false));
        Recipient allOff = recipient(new PushPreferences(false, Map.of(kind, true), null, null));
        registered(on, off, allOff);

        receive(kind);

        assertThat(delivered()).containsExactly(on.installation());
        assertThat(suppressed(kind, "preference")).isEqualTo(2);
        assertThat(acknowledged).hasValue(1);
    }

    @ParameterizedTest
    @EnumSource(EventKind.class)
    void aUserWithoutPreferencesGetsTheDefaults(EventKind kind) throws Exception {
        registered(recipient(PushPreferences.DEFAULTS));
        receive(kind);
        if (kind == EventKind.MOTION || kind == EventKind.HEALTH) {
            verifyNoInteractions(dispatcher);
        } else {
            assertThat(delivered()).hasSize(1);
        }
    }

    @ParameterizedTest
    @EnumSource(EventKind.class)
    void quietHoursLetOnlyTamperThrough(EventKind kind) throws Exception {
        Recipient critical = recipient(quiet(true));
        registered(critical, recipient(quiet(false)));

        receive(kind);

        if (kind == EventKind.TAMPER) {
            assertThat(delivered()).containsExactly(critical.installation());
            assertThat(suppressed(kind, "quiet_hours")).isEqualTo(1);
        } else {
            verifyNoInteractions(dispatcher);
            assertThat(suppressed(kind, "quiet_hours")).isEqualTo(2);
        }
        assertThat(acknowledged).hasValue(1);
    }

    @Test
    void aCameraIsOnUnlessTheUserSwitchedItOff() throws Exception {
        Recipient all = recipient(cameras(null));
        Recipient other = recipient(cameras(Map.of(UUID.randomUUID(), false)));
        Recipient on = recipient(cameras(Map.of(DEVICE, true)));
        registered(all, other, on, recipient(cameras(Map.of(DEVICE, false))));

        receive(EventKind.AI);

        assertThat(delivered()).containsExactly(all.installation(), other.installation(), on.installation());
    }

    @Test
    void asksOnlyForThePhonesOfThoseWhoMaySeeTheCamera() throws Exception {
        registered();
        receive(EventKind.AI);

        verify(installations).findRecipients(ALLOWED);
        verifyNoInteractions(dispatcher);
        assertThat(suppressed(EventKind.AI, "no_recipient")).isEqualTo(1);
    }

    @Test
    void anUnknownCameraAlertsNobody() throws Exception {
        when(cameras.find(any(), any())).thenReturn(Optional.empty());
        receive(EventKind.TAMPER);

        verifyNoInteractions(installations, dispatcher);
        assertThat(suppressed(EventKind.TAMPER, "unregistered")).isEqualTo(1);
        assertThat(acknowledged).hasValue(1);
    }

    @ParameterizedTest
    @EnumSource(EventKind.class)
    void onlyTamperWaitsForALookup(EventKind kind) throws Exception {
        receive(kind);

        Duration expected = kind == EventKind.TAMPER ? Duration.ofSeconds(5) : Duration.ZERO;
        verify(cameras, atLeastOnce()).find(any(), eq(expected));
        verify(cameras, never()).find(any(), argThat(wait -> !wait.equals(expected)));
    }

    @Test
    void theAlertKeepsTheInstantOfReceipt() throws Exception {
        when(installations.findRecipients(any())).thenReturn(List.of(recipient(PushPreferences.DEFAULTS)));
        receive(EventKind.TAMPER);

        ArgumentCaptor<PushMessage> sent = ArgumentCaptor.captor();
        verify(dispatcher).deliver(sent.capture(), any(), anyLong());
        assertThat(sent.getValue().receivedAt()).isEqualTo(NOW);
        assertThat(sent.getValue().expiresAt()).isEqualTo(NOW.plus(Duration.ofHours(1)));
    }

    @Test
    void aFailedLookupAlertsNobody() throws Exception {
        when(cameras.find(any(), any())).thenThrow(mock(LookupFailedException.class));
        receive(EventKind.TAMPER);

        verifyNoInteractions(installations, dispatcher);
        assertThat(suppressed(EventKind.TAMPER, "lookup_failed")).isEqualTo(1);
        assertThat(acknowledged).hasValue(1);
    }

    @Test
    void tamperWaitsForTheDatabaseAndOtherKindsDoNot() throws Exception {
        when(installations.findRecipients(any()))
                .thenThrow(new DataAccessResourceFailureException("down"))
                .thenReturn(List.of(recipient(PushPreferences.DEFAULTS)));
        receive(EventKind.TAMPER);
        assertThat(delivered()).hasSize(1);

        when(installations.findRecipients(any())).thenThrow(new DataAccessResourceFailureException("down"));
        receive(EventKind.AI);
        assertThat(suppressed(EventKind.AI, "storage_failed")).isEqualTo(1);
        assertThat(acknowledged).hasValue(2);
    }

    @Test
    void aLateTamperCarriesTheTimeOfTheEvent() throws Exception {
        registered(recipient(PushPreferences.DEFAULTS));
        receive(EventKind.TAMPER, message(EventKind.TAMPER, TIME, TIME + 3_600_000, CameraMessages.TAMPER));

        ArgumentCaptor<PushMessage> sent = ArgumentCaptor.captor();
        verify(dispatcher).deliver(sent.capture(), any(), anyLong());
        assertThat(sent.getValue().lateSince()).isEqualTo(NOW.minus(Duration.ofHours(1)));
        assertThat(sent.getValue().title()).isEqualTo("Gate 2");
    }

    @Test
    void eventsThatAreNoAlertsReachNoOtherSystem() throws Exception {
        receive(EventKind.TAMPER, message(EventKind.TAMPER, TIME, TIME, "{\"kind\":\"freeze\",\"active\":false}"));
        receive(EventKind.AI, message(EventKind.AI, TIME, TIME + 61_000, CameraMessages.AI));
        receive(EventKind.AI, "not json".getBytes());

        verifyNoInteractions(cameras, installations, dispatcher);
        assertThat(suppressed(EventKind.TAMPER, "inactive")).isEqualTo(1);
        assertThat(suppressed(EventKind.AI, "stale")).isEqualTo(1);
        assertThat(suppressed(EventKind.AI, "malformed")).isEqualTo(1);
        assertThat(acknowledged).hasValue(3);
    }

    @Test
    void acknowledgesAfterTheLastAlertOfAMessage() throws Exception {
        registered(recipient(PushPreferences.DEFAULTS));
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch first = new CountDownLatch(1);
        doAnswer(call -> {
            PushMessage alert = call.getArgument(0);
            if (alert.text().contains("fence")) {
                first.countDown();
            } else {
                release.await();
            }
            return null;
        }).when(dispatcher).deliver(any(), any(), anyLong());

        router.accept(topic(EventKind.RULE), message(EventKind.RULE, TIME, TIME, "{\"rule\":\"fence\"}",
                "{\"rule\":\"door\"}"), acknowledged::incrementAndGet);
        assertThat(first.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(100);
        assertThat(acknowledged).hasValue(0);

        release.countDown();
        router.drain(Duration.ofSeconds(5));
        assertThat(acknowledged).hasValue(1);
    }

    @Test
    void countsTheAlertsInFlight() throws Exception {
        new PushMetrics(registry).registerLoad(router::alertsInFlight, () -> 0, () -> 0);
        registered(recipient(PushPreferences.DEFAULTS));
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(2);
        doAnswer(call -> {
            started.countDown();
            release.await();
            return null;
        }).when(dispatcher).deliver(any(), any(), anyLong());

        router.accept(topic(EventKind.RULE), message(EventKind.RULE, TIME, TIME, "{\"rule\":\"fence\"}",
                "{\"rule\":\"door\"}"), acknowledged::incrementAndGet);
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(registry.get("push.alerts.inflight").gauge().value()).isEqualTo(2);

        release.countDown();
        router.drain(Duration.ofSeconds(5));
        assertThat(registry.get("push.alerts.inflight").gauge().value()).isZero();
        assertThat(acknowledged).hasValue(1);
    }

    @Test
    void aMessageWhoseAlertWasInterruptedIsNotAcknowledged() throws Exception {
        registered(recipient(PushPreferences.DEFAULTS));
        doAnswer(call -> {
            throw new InterruptedException();
        }).when(dispatcher).deliver(any(), any(), anyLong());

        receive(EventKind.TAMPER);
        assertThat(acknowledged).hasValue(0);
    }

    @Test
    void takesNoMessagesWhileItStops() throws Exception {
        router.drain(Duration.ofSeconds(1));
        router.accept(topic(EventKind.TAMPER), message(EventKind.TAMPER, TIME, TIME, CameraMessages.TAMPER),
                acknowledged::incrementAndGet);

        assertThat(acknowledged).hasValue(0);
        verify(cameras, never()).find(any(), any());
    }
}
