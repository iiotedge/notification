package com.iotmining.services.notification.push.application;

import com.iotmining.services.notification.push.domain.DeviceToken;
import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.domain.Installation;
import com.iotmining.services.notification.push.domain.Platform;
import com.iotmining.services.notification.push.domain.PushMessage;
import com.iotmining.services.notification.push.domain.SendResult;
import com.iotmining.services.notification.push.infrastructure.DeliveryClaims;
import com.iotmining.services.notification.push.infrastructure.DeliveryClaims.Claim;
import com.iotmining.services.notification.push.infrastructure.InstallationRepository;
import com.iotmining.services.notification.push.infrastructure.SnapshotUrlClient;
import com.iotmining.services.notification.push.support.Alerts;
import com.iotmining.services.notification.push.support.LogCapture;
import com.iotmining.services.notification.push.support.MutableClock;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PushDispatcherTest {

    private record Call(Installation phone, PushMessage message, OptionalInt badge) {
    }

    private record Scheduled(Duration delay, Runnable task) {
    }

    private final DeliveryClaims claims = mock(DeliveryClaims.class);
    private final SnapshotUrlClient snapshots = mock(SnapshotUrlClient.class);
    private final InstallationRepository installations = mock(InstallationRepository.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final MutableClock clock = new MutableClock(Alerts.RECEIVED);
    /** Retries wait here until a test runs them. */
    private final Queue<Scheduled> timer = new ConcurrentLinkedQueue<>();

    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private final BlockingQueue<SendResult> results = new LinkedBlockingQueue<>();
    private final PushProvider provider = (phone, message, badge) -> {
        calls.add(new Call(phone, message, badge));
        SendResult next = results.poll();
        return next == null ? SendResult.sent("id") : next;
    };

    private PushDispatcher dispatcher;

    @BeforeEach
    void setUp() throws Exception {
        dispatcher = dispatcher(provider);
        when(claims.claim(any(), any())).thenReturn(Claim.GRANTED);
        when(claims.incrementBadge(any())).thenReturn(OptionalInt.of(4));
        when(snapshots.find(any())).thenReturn(Optional.empty());
        when(installations.isBound(any())).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    private PushDispatcher dispatcher(PushProvider provider) {
        return new PushDispatcher(Map.of(Platform.IOS, provider, Platform.ANDROID, provider), claims, snapshots,
                installations, new PushMetrics(registry), executor,
                (delay, task) -> timer.add(new Scheduled(delay, task)), Duration.ofSeconds(60), clock, () -> 0);
    }

    /** Lets the clock reach the first waiting retry, runs it and waits until it has a result or a next retry. */
    private void retryNext() {
        Scheduled next = timer.remove();
        double before = ended();
        clock.advance(next.delay());
        next.task().run();
        Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> ended() > before || !timer.isEmpty());
    }

    /** Attempts with a final result, and attempts that ended because the phone was no longer bound. */
    private double ended() {
        return total("push.sent") + total("push.binding.dropped");
    }

    private double bindingDropped(EventKind kind, String reason, String attempt) {
        return registry.get("push.binding.dropped").tags("kind", kind.topic(), "reason", reason, "attempt", attempt)
                .counter().count();
    }

    private double retriesDropped(String reason) {
        return registry.get("push.retries.dropped").tag("reason", reason).counter().count();
    }

    private double total(String name) {
        return registry.find(name).counters().stream().mapToDouble(Counter::count).sum();
    }

    private double retries(EventKind kind) {
        Counter counter = registry.find("push.retries").tags("platform", "android", "kind", kind.topic()).counter();
        return counter == null ? 0 : counter.count();
    }

    private static Installation phone(UUID userId) {
        return new Installation(UUID.randomUUID(), userId, UUID.randomUUID(), Platform.ANDROID, false,
                new DeviceToken(UUID.randomUUID().toString()), null);
    }

    private void deliver(EventKind kind, Installation... phones) throws InterruptedException {
        dispatcher.deliver(Alerts.alert(kind), List.of(phones), System.nanoTime());
    }

    private double sent(EventKind kind, String result) {
        Counter counter = registry.find("push.sent")
                .tags("platform", "android", "kind", kind.topic(), "result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    private double suppressed(EventKind kind, String reason) {
        Counter counter = registry.find("push.suppressed").tags("kind", kind.topic(), "reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void callsTheProviderOncePerPhone() throws Exception {
        Installation[] phones = new Installation[500];
        Arrays.setAll(phones, i -> phone(UUID.randomUUID()));

        deliver(EventKind.AI, phones);

        assertThat(calls).extracting(Call::phone).containsExactlyInAnyOrder(phones);
        assertThat(sent(EventKind.AI, "sent")).isEqualTo(500);
        assertThat(registry.get("push.latency").timer().count()).isEqualTo(500);
    }

    @Test
    void atMostOneHundredCallsRunAtTheSameTime() throws Exception {
        AtomicInteger open = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        dispatcher = dispatcher((phone, message, badge) -> {
            most.accumulateAndGet(open.incrementAndGet(), Math::max);
            Thread.sleep(20);
            open.decrementAndGet();
            return SendResult.sent("id");
        });
        Installation[] phones = new Installation[300];
        Arrays.setAll(phones, i -> phone(UUID.randomUUID()));
        deliver(EventKind.AI, phones);
        assertThat(most).hasValueBetween(2, 100);
    }

    @Test
    void aPhoneThatWasClaimedBeforeIsLeftOut() throws Exception {
        Installation claimed = phone(UUID.randomUUID());
        Installation other = phone(UUID.randomUUID());
        when(claims.claim(any(), eq(claimed.installationId())))
                .thenReturn(Claim.DUPLICATE);

        deliver(EventKind.TAMPER, claimed, other);

        assertThat(calls).extracting(Call::phone).containsExactly(other);
        assertThat(suppressed(EventKind.TAMPER, "duplicate")).isEqualTo(1);
        verify(claims, never()).incrementBadge(claimed.userId());
    }

    @ParameterizedTest
    @EnumSource(EventKind.class)
    void withoutClaimsOnlyTamperIsSent(EventKind kind) throws Exception {
        when(claims.claim(any(), any())).thenReturn(Claim.UNAVAILABLE);
        when(claims.incrementBadge(any())).thenReturn(OptionalInt.empty());

        deliver(kind, phone(UUID.randomUUID()));

        if (kind == EventKind.TAMPER) {
            assertThat(calls).singleElement().satisfies(call -> assertThat(call.badge()).isEmpty());
            assertThat(registry.get("push.claim.bypassed").counter().count()).isEqualTo(1);
        } else {
            assertThat(calls).isEmpty();
            assertThat(suppressed(kind, "claim_failed")).isEqualTo(1);
        }
    }

    @Test
    void theBadgeCountsOncePerUserAndTheImageIsLookedUpOnce() throws Exception {
        UUID user = UUID.randomUUID();
        when(snapshots.find(Alerts.DEVICE)).thenReturn(Optional.of("https://example.com/i.jpg"));

        deliver(EventKind.AI, phone(user), phone(user), phone(user));

        assertThat(calls).hasSize(3).allSatisfy(call -> {
            assertThat(call.badge()).hasValue(4);
            assertThat(call.message().snapshotUrl()).isEqualTo("https://example.com/i.jpg");
        });
        verify(claims, times(1)).incrementBadge(user);
        verify(snapshots, times(1)).find(any());
    }

    @Test
    void anAlertThatGoesToNobodyCountsNothing() throws Exception {
        when(claims.claim(any(), any())).thenReturn(Claim.DUPLICATE);
        deliver(EventKind.AI, phone(UUID.randomUUID()));
        verify(claims, never()).incrementBadge(any());
        verifyNoInteractions(snapshots);
    }

    @Test
    void aRetryIsScheduledApartFromTheDeliveryAndNeedsNoOtherClaim() throws Exception {
        results.addAll(List.of(SendResult.retryable("a", null), SendResult.sent("id")));

        deliver(EventKind.AI, phone(UUID.randomUUID()));

        assertThat(calls).hasSize(1);
        assertThat(timer).singleElement().extracting(Scheduled::delay).isEqualTo(Duration.ofMillis(500));
        assertThat(sent(EventKind.AI, "failed") + sent(EventKind.AI, "sent")).isZero();

        retryNext();

        assertThat(calls).hasSize(2);
        assertThat(sent(EventKind.AI, "sent")).isEqualTo(1);
        assertThat(sent(EventKind.AI, "failed")).isZero();
        assertThat(retries(EventKind.AI)).isEqualTo(1);
        assertThat(registry.find("push.latency").timer()).as("latency of first attempts only").isNull();
        verify(claims, times(1)).claim(any(), any());
        verify(claims, times(1)).incrementBadge(any());
        assertThat(calls.get(1).badge()).isEqualTo(calls.get(0).badge());
    }

    @ParameterizedTest
    @CsvSource({
            ",      0, 0,   PT0.5S",
            ",      1, 0,   PT2S",
            ",      2, 0,   PT5S",
            ",      3, 0,   PT15S",
            ",      9, 0,   PT15S",
            "PT0.1S, 0, 0,  PT0.5S",
            "PT1S,  1, 0,   PT2S",
            "PT10S, 0, 0,   PT10S",
            "PT10S, 1, 0,   PT20S",
            "PT10S, 3, 0,   PT1M20S",
            "PT60S, 2, 0,   PT4M",
            "PT15M, 1, 0,   PT30M",
            ",      0, 0.5, PT0.5625S",
            "PT10S, 0, 0.5, PT11.25S"})
    void waitsForTheLargestOfTheDoubledHintAndItsOwnStep(Duration hint, int retries, double random,
                                                         Duration expected) {
        assertThat(PushDispatcher.waitBefore(hint, retries, random)).isEqualTo(expected);
    }

    @Test
    void randomnessLengthensAWaitByAQuarterAtMost() {
        for (double random : new double[]{0, 0.1, 0.5, 0.999_999}) {
            assertThat(PushDispatcher.waitBefore(Duration.ofSeconds(60), 0, random))
                    .isBetween(Duration.ofSeconds(60), Duration.ofSeconds(75));
        }
        assertThat(PushDispatcher.waitBefore(null, 4, 0.999_999)).isLessThan(Duration.ofMillis(18_750));
    }

    @Test
    void waitsAsLongAsTheProviderAsksFor() throws Exception {
        results.add(SendResult.retryable("a", Duration.ofMillis(900)));
        deliver(EventKind.TAMPER, phone(UUID.randomUUID()));
        assertThat(timer).singleElement().extracting(Scheduled::delay).isEqualTo(Duration.ofMillis(900));
    }

    @Test
    void stopsAfterFourRetries() throws Exception {
        for (int i = 0; i < 6; i++) {
            results.add(SendResult.retryable("a", null));
        }
        deliver(EventKind.TAMPER, phone(UUID.randomUUID()));
        List<Duration> waits = new ArrayList<>();
        while (!timer.isEmpty()) {
            waits.add(timer.peek().delay());
            retryNext();
        }

        assertThat(waits).containsExactly(Duration.ofMillis(500), Duration.ofSeconds(2), Duration.ofSeconds(5),
                Duration.ofSeconds(15));
        assertThat(calls).hasSize(5);
        assertThat(retries(EventKind.TAMPER)).isEqualTo(4);
        assertThat(sent(EventKind.TAMPER, "failed")).isEqualTo(1);
        verify(claims, times(1)).claim(any(), any());
    }

    @Test
    void noRetryStartsAfterTheAlertExpired() throws Exception {
        clock.advance(Duration.ofMinutes(9));
        results.add(SendResult.retryable("a", Duration.ofSeconds(61)));

        deliver(EventKind.AI, phone(UUID.randomUUID()));

        assertThat(timer).isEmpty();
        assertThat(calls).hasSize(1);
        assertThat(sent(EventKind.AI, "failed")).isEqualTo(1);
    }

    @Test
    void aCriticalAlertIsRetriedForAnHour() throws Exception {
        clock.advance(Duration.ofMinutes(9));
        results.addAll(List.of(SendResult.retryable("a", Duration.ofMinutes(15)), SendResult.sent("id")));

        deliver(EventKind.TAMPER, phone(UUID.randomUUID()));
        retryNext();

        assertThat(calls).hasSize(2);
        assertThat(sent(EventKind.TAMPER, "sent")).isEqualTo(1);
    }

    @ParameterizedTest
    @EnumSource(value = EventKind.class, names = {"MOTION", "HEALTH"})
    void lessUrgentAlertsAreTriedOnce(EventKind kind) throws Exception {
        results.add(SendResult.retryable("a", null));
        deliver(kind, phone(UUID.randomUUID()));
        assertThat(timer).isEmpty();
        assertThat(calls).hasSize(1);
        assertThat(sent(kind, "failed")).isEqualTo(1);
    }

    @Test
    void aRetryKeepsTheReceiptAndTakesTheLateFormAfterTheMaximumAge() throws Exception {
        results.addAll(List.of(SendResult.retryable("a", Duration.ofSeconds(30)),
                SendResult.retryable("b", Duration.ofSeconds(30)), SendResult.sent("id")));

        deliver(EventKind.TAMPER, phone(UUID.randomUUID()));
        retryNext();
        retryNext();

        assertThat(calls).extracting(call -> call.message().late()).containsExactly(false, false, true);
        assertThat(calls).extracting(call -> call.message().receivedAt()).containsOnly(Alerts.RECEIVED);
        assertThat(calls.get(2).message().lateSince()).isEqualTo(Alerts.RECEIVED);
        assertThat(calls.get(2).message().expiresAt()).isEqualTo(calls.get(0).message().expiresAt());
    }

    @Test
    void atMostOneThousandRetriesWait() throws Exception {
        Installation[] phones = new Installation[PushDispatcher.MAX_PENDING_RETRIES + 1];
        Arrays.setAll(phones, i -> phone(UUID.randomUUID()));
        dispatcher = dispatcher((phone, message, badge) -> {
            calls.add(new Call(phone, message, badge));
            return SendResult.retryable("a", null);
        });

        String text;
        try (LogCapture log = new LogCapture()) {
            deliver(EventKind.AI, phones);
            text = log.text();
        }

        assertThat(dispatcher.pendingRetries()).isEqualTo(PushDispatcher.MAX_PENDING_RETRIES);
        assertThat(timer).hasSize(PushDispatcher.MAX_PENDING_RETRIES);
        assertThat(sent(EventKind.AI, "failed")).isEqualTo(1);
        assertThat(retriesDropped("overflow")).isEqualTo(1);
        assertThat(retriesDropped("shutdown")).isZero();
        assertThat(text).contains("reason=retry_dropped");
    }

    @Test
    void stoppingEndsEveryWaitingRetry() throws Exception {
        dispatcher = dispatcher((phone, message, badge) -> {
            calls.add(new Call(phone, message, badge));
            return SendResult.retryable("a", null);
        });
        deliver(EventKind.TAMPER, phone(UUID.randomUUID()), phone(UUID.randomUUID()));

        dispatcher.stopRetries();

        assertThat(dispatcher.pendingRetries()).isZero();
        assertThat(sent(EventKind.TAMPER, "failed")).isEqualTo(2);
        assertThat(retriesDropped("shutdown")).isEqualTo(2);
        timer.forEach(scheduled -> scheduled.task().run());
        timer.clear();
        deliver(EventKind.TAMPER, phone(UUID.randomUUID()));
        assertThat(timer).isEmpty();
        assertThat(calls).hasSize(3);
        assertThat(sent(EventKind.TAMPER, "failed")).isEqualTo(3);
        assertThat(retriesDropped("shutdown")).isEqualTo(3);
        assertThat(retriesDropped("overflow")).isZero();

        dispatcher.resumeRetries();
        deliver(EventKind.TAMPER, phone(UUID.randomUUID()));
        assertThat(timer).hasSize(1);
    }

    @Test
    void aTimerThatTakesNoMoreTasksEndsTheAttempt() throws Exception {
        dispatcher = new PushDispatcher(Map.of(Platform.ANDROID, provider), claims, snapshots, installations,
                new PushMetrics(registry), executor, (delay, task) -> {
            throw new RejectedExecutionException("stopped");
        }, Duration.ofSeconds(60), clock, () -> 0);
        results.add(SendResult.retryable("a", null));

        deliver(EventKind.TAMPER, phone(UUID.randomUUID()));

        assertThat(dispatcher.pendingRetries()).isZero();
        assertThat(sent(EventKind.TAMPER, "failed")).isEqualTo(1);
        assertThat(retriesDropped("shutdown")).isEqualTo(1);
    }

    @Test
    void aWaitIsNeverLongerThanADayAndAQuarter() {
        for (int retries = 0; retries < 64; retries++) {
            assertThat(PushDispatcher.waitBefore(Duration.ofSeconds(Long.MAX_VALUE), retries, 0.999_999))
                    .isLessThanOrEqualTo(Duration.ofDays(1).plusHours(6));
        }
    }

    @Test
    void aProviderWaitBeyondTheExpiryEndsTheFirstAttempt() throws Exception {
        results.add(SendResult.retryable("a", Duration.ofSeconds(Long.MAX_VALUE)));

        deliver(EventKind.TAMPER, phone(UUID.randomUUID()));

        assertThat(timer).isEmpty();
        assertThat(calls).hasSize(1);
        assertThat(sent(EventKind.TAMPER, "failed")).isEqualTo(1);
    }

    @Test
    void aProviderWaitBeyondTheExpiryEndsARetry() throws Exception {
        results.addAll(List.of(SendResult.retryable("a", null),
                SendResult.retryable("b", Duration.ofSeconds(Long.MAX_VALUE))));

        deliver(EventKind.TAMPER, phone(UUID.randomUUID()));
        retryNext();

        assertThat(timer).isEmpty();
        assertThat(calls).hasSize(2);
        assertThat(sent(EventKind.TAMPER, "failed")).isEqualTo(1);
        assertThat(dispatcher.pendingRetries()).isZero();
    }

    @Test
    void aRetryGoesOnlyToAPhoneStillRegisteredToTheSameUserWithTheSameToken() throws Exception {
        Installation phone = phone(UUID.randomUUID());
        results.addAll(List.of(SendResult.retryable("a", null), SendResult.sent("id")));
        deliver(EventKind.TAMPER, phone);
        when(installations.isBound(phone)).thenReturn(false);

        try (LogCapture log = new LogCapture()) {
            retryNext();
            Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(log.text())
                    .contains(PushDispatcher.class.getName() + " push result=dropped").contains("reason=unregistered"));
        }

        verify(installations).isBound(phone);
        assertThat(calls).hasSize(1);
        assertThat(timer).isEmpty();
        assertThat(retries(EventKind.TAMPER)).isZero();
        assertThat(bindingDropped(EventKind.TAMPER, "unregistered", "retry")).isEqualTo(1);
        assertThat(total("push.sent")).as("not counted as a result").isZero();
    }

    @Test
    void aRetryEndsWhenTheRegistrationCannotBeRead() throws Exception {
        Installation phone = phone(UUID.randomUUID());
        results.addAll(List.of(SendResult.retryable("a", null), SendResult.sent("id")));
        deliver(EventKind.TAMPER, phone);
        when(installations.isBound(phone)).thenThrow(new DataAccessResourceFailureException("down"));

        try (LogCapture log = new LogCapture()) {
            retryNext();
            Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(log.text())
                    .contains(PushDispatcher.class.getName() + " push result=dropped").contains("reason=storage_failed"));
        }

        assertThat(calls).hasSize(1);
        assertThat(timer).isEmpty();
        assertThat(bindingDropped(EventKind.TAMPER, "storage_failed", "retry")).isEqualTo(1);
        assertThat(total("push.sent")).isZero();
    }

    @Test
    void aTimerThatFailsOnALaterRetryEndsTheAttempt() throws Exception {
        AtomicInteger scheduled = new AtomicInteger();
        dispatcher = new PushDispatcher(Map.of(Platform.ANDROID, provider), claims, snapshots, installations,
                new PushMetrics(registry), executor, (delay, task) -> {
            if (scheduled.incrementAndGet() > 1) {
                throw new IllegalStateException("broken");
            }
            timer.add(new Scheduled(delay, task));
        }, Duration.ofSeconds(60), clock, () -> 0);
        results.addAll(List.of(SendResult.retryable("a", null), SendResult.retryable("b", null)));

        deliver(EventKind.TAMPER, phone(UUID.randomUUID()));
        retryNext();

        assertThat(calls).hasSize(2);
        assertThat(timer).isEmpty();
        assertThat(dispatcher.pendingRetries()).isZero();
        assertThat(sent(EventKind.TAMPER, "failed")).isEqualTo(1);
        assertThat(retriesDropped("shutdown")).isEqualTo(1);
    }

    @Test
    void aPhoneThatWaitedLongForAFreeCallIsCheckedAgainFirst() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        dispatcher = dispatcher((phone, message, badge) -> {
            calls.add(new Call(phone, message, badge));
            release.await();
            return SendResult.sent("id");
        });
        Installation[] phones = new Installation[101];
        Arrays.setAll(phones, i -> phone(UUID.randomUUID()));

        try (ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> delivery = caller.submit(() -> {
                deliver(EventKind.TAMPER, phones);
                return null;
            });
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> calls.size() == 100);
            Thread.sleep(300);
            when(installations.isBound(any())).thenReturn(false);
            clock.advance(PushDispatcher.LONG_CALL_WAIT.plusMillis(1));
            release.countDown();
            delivery.get(5, TimeUnit.SECONDS);
        }

        assertThat(calls).hasSize(100);
        verify(installations, times(1)).isBound(any());
        verify(claims, times(100)).claim(any(), any());
        assertThat(sent(EventKind.TAMPER, "sent")).isEqualTo(100);
        assertThat(sent(EventKind.TAMPER, "failed")).isZero();
        assertThat(bindingDropped(EventKind.TAMPER, "unregistered", "first")).isEqualTo(1);
    }

    @Test
    void aPhoneThatWaitedLongAndIsStillBoundIsReached() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        dispatcher = dispatcher((phone, message, badge) -> {
            calls.add(new Call(phone, message, badge));
            release.await();
            return SendResult.sent("id");
        });
        Installation[] phones = new Installation[101];
        Arrays.setAll(phones, i -> phone(UUID.randomUUID()));

        try (ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> delivery = caller.submit(() -> {
                deliver(EventKind.TAMPER, phones);
                return null;
            });
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> calls.size() == 100);
            Thread.sleep(300);
            clock.advance(PushDispatcher.LONG_CALL_WAIT.plusMillis(1));
            release.countDown();
            delivery.get(5, TimeUnit.SECONDS);
        }

        assertThat(calls).hasSize(101);
        verify(installations, times(1)).isBound(any());
        assertThat(sent(EventKind.TAMPER, "sent")).isEqualTo(101);
    }

    @Test
    void countsTheCallsWithoutAnswerAndTheWaitingRetries() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        dispatcher = dispatcher((phone, message, badge) -> {
            calls.add(new Call(phone, message, badge));
            release.await();
            return SendResult.retryable("a", null);
        });
        PushDispatcher counted = dispatcher;
        new PushMetrics(registry).registerLoad(() -> 0, counted::callsInFlight, counted::pendingRetries);

        try (ExecutorService caller = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> delivery = caller.submit(() -> {
                deliver(EventKind.TAMPER, phone(UUID.randomUUID()), phone(UUID.randomUUID()),
                        phone(UUID.randomUUID()));
                return null;
            });
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> calls.size() == 3);
            assertThat(registry.get("push.provider.calls.inflight").gauge().value()).isEqualTo(3);
            assertThat(registry.get("push.retries.pending").gauge().value()).isZero();

            release.countDown();
            delivery.get(5, TimeUnit.SECONDS);
        }
        assertThat(registry.get("push.provider.calls.inflight").gauge().value()).isZero();
        assertThat(registry.get("push.retries.pending").gauge().value()).isEqualTo(3);
    }

    @Test
    void anEventProcessedAgainDoesNotReachAPhoneWhoseRetryWaits() throws Exception {
        Installation phone = phone(UUID.randomUUID());
        results.addAll(List.of(SendResult.retryable("a", null), SendResult.sent("id")));
        PushMessage alert = Alerts.alert(EventKind.TAMPER);

        dispatcher.deliver(alert, List.of(phone), System.nanoTime());
        when(claims.claim(alert.eventId(), phone.installationId())).thenReturn(Claim.DUPLICATE);
        dispatcher.deliver(alert, List.of(phone), System.nanoTime());
        retryNext();

        assertThat(calls).hasSize(2);
        assertThat(sent(EventKind.TAMPER, "sent")).isEqualTo(1);
        assertThat(suppressed(EventKind.TAMPER, "duplicate")).isEqualTo(1);
    }

    @Test
    void anUnexpectedErrorInARetryEndsIt() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        dispatcher = dispatcher((phone, message, badge) -> {
            if (attempts.incrementAndGet() == 1) {
                return SendResult.retryable("a", null);
            }
            throw new IllegalStateException("broken");
        });

        deliver(EventKind.TAMPER, phone(UUID.randomUUID()));
        retryNext();

        assertThat(attempts).hasValue(2);
        assertThat(timer).isEmpty();
        assertThat(sent(EventKind.TAMPER, "unknown")).isEqualTo(1);
    }

    @Test
    void otherResultsAreFinal() throws Exception {
        for (SendResult result : List.of(SendResult.unknown("timeout"), SendResult.rejected("BadDeviceToken"),
                SendResult.authFailed("a"), SendResult.failed("off"), SendResult.dryRun())) {
            results.add(result);
            deliver(EventKind.TAMPER, phone(UUID.randomUUID()));
            assertThat(sent(EventKind.TAMPER, result.outcome().label())).isEqualTo(1);
        }
        assertThat(calls).hasSize(5);
        verifyNoInteractions(installations);
        assertThat(registry.find("push.latency").timer()).isNull();
    }

    @Test
    void anInvalidTokenRemovesThePhone() throws Exception {
        Installation phone = phone(UUID.randomUUID());
        Instant since = Instant.now();
        results.add(SendResult.invalidToken("Unregistered", since));
        doThrow(new DataAccessResourceFailureException("down")).when(installations).deleteInvalid(any(), any());

        deliver(EventKind.AI, phone);

        verify(installations).deleteInvalid(phone, since);
        assertThat(sent(EventKind.AI, "invalid_token")).isEqualTo(1);
    }

    @Test
    void anUnexpectedErrorAtOnePhoneDoesNotStopTheOthers() throws Exception {
        List<Installation> reached = new ArrayList<>();
        Installation broken = phone(UUID.randomUUID());
        Installation other = phone(UUID.randomUUID());
        dispatcher = dispatcher((phone, message, badge) -> {
            if (phone == broken) {
                throw new IllegalStateException("broken");
            }
            reached.add(phone);
            return SendResult.sent("id");
        });

        deliver(EventKind.AI, broken, other);

        assertThat(reached).containsExactly(other);
        assertThat(sent(EventKind.AI, "unknown")).isEqualTo(1);
    }

    @Test
    void reportsThatItWasInterrupted() {
        dispatcher = dispatcher((phone, message, badge) -> {
            throw new InterruptedException();
        });
        assertThatThrownBy(() -> deliver(EventKind.AI, phone(UUID.randomUUID())))
                .isInstanceOf(InterruptedException.class);
    }
}
