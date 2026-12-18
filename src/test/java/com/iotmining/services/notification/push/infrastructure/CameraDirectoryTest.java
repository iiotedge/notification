package com.iotmining.services.notification.push.infrastructure;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.iotmining.services.notification.push.PushProperties;
import com.iotmining.services.notification.push.application.PushMetrics;
import com.iotmining.services.notification.push.domain.Camera;
import com.iotmining.services.notification.push.domain.CameraEvent.CameraRef;
import com.iotmining.services.notification.push.infrastructure.CameraDirectory.LookupFailedException;
import com.iotmining.services.notification.push.support.LogCapture;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CameraDirectoryTest {

    private static final CameraRef REF = new CameraRef("plant 7", "node&3", "cam-01");
    private static final UUID DEVICE = UUID.randomUUID();
    private static final UUID TENANT = UUID.randomUUID();
    private static final UUID CUSTOMER = UUID.randomUUID();

    @RegisterExtension
    static final WireMockExtension DEVICES = WireMockExtension.newInstance().build();

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private volatile long now;
    /** How long lookups waited for a free one. */
    private final List<Long> sleeps = new CopyOnWriteArrayList<>();
    private CameraDirectory directory;

    @BeforeEach
    void setUp() {
        directory = directory(DEVICES.baseUrl() + "/");
        answer(found(quoted(TENANT), quoted(CUSTOMER)));
    }

    private CameraDirectory directory(String url) {
        return directory(url, nanos -> {
            sleeps.add(nanos);
            now += nanos;
        });
    }

    private CameraDirectory directory(String url, CameraDirectory.Sleeper sleeper) {
        return new CameraDirectory(new PushProperties.DeviceManagement(url, "service-token"),
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofMillis(300)).build(),
                new PushMetrics(registry), () -> now, sleeper);
    }

    private static CameraRef camera(String name) {
        return new CameraRef("g", "n", name);
    }

    /** Lets device-management know the cameras whose name starts with {@code known-}, and no other. */
    private static void knowsOnlyKnownCameras() {
        answer(aResponse().withStatus(404));
        DEVICES.stubFor(any(anyUrl()).withQueryParam("firmwareId", matching("known-.*")).willReturn(found(quoted(TENANT))));
    }

    /** Looks up each camera once, five per second, so that each one is known afterwards. */
    private void lookUpOnce(int cameras) throws Exception {
        CameraRef[] refs = new CameraRef[cameras];
        for (int i = 0; i < cameras; i++) {
            refs[i] = camera("known-" + i);
        }
        lookUpOnce(refs);
    }

    private void lookUpOnce(CameraRef... refs) throws Exception {
        for (int i = 0; i < refs.length; i++) {
            if (i > 0 && i % CameraDirectory.UNKNOWN_LOOKUPS_PER_SECOND == 0) {
                advanceSeconds(1);
            }
            assertThat(directory.find(refs[i])).isPresent();
        }
    }

    /**
     * Makes {@code patient} and the cameras {@code known-0} to {@code known-14} known, lets their answers grow older
     * than ten minutes, and then uses up the lookups of known cameras for this second on {@code known-0} to
     * {@code known-14}.
     */
    private void useUpKnownLookups(CameraRef... patient) throws Exception {
        knowsOnlyKnownCameras();
        CameraRef[] refs = new CameraRef[CameraDirectory.KNOWN_LOOKUPS_PER_SECOND + patient.length];
        for (int i = 0; i < CameraDirectory.KNOWN_LOOKUPS_PER_SECOND; i++) {
            refs[i] = camera("known-" + i);
        }
        System.arraycopy(patient, 0, refs, CameraDirectory.KNOWN_LOOKUPS_PER_SECOND, patient.length);
        lookUpOnce(refs);
        advanceSeconds(11 * 60);
        for (int i = 0; i < CameraDirectory.KNOWN_LOOKUPS_PER_SECOND; i++) {
            assertThat(directory.find(camera("known-" + i))).isPresent();
        }
        DEVICES.resetRequests();
    }

    private static int lookupsOf(String prefix) {
        return DEVICES.findAll(anyRequestedFor(anyUrl()).withQueryParam("firmwareId", matching(prefix + ".*"))).size();
    }

    private static String quoted(Object value) {
        return "\"" + value + "\"";
    }

    private static ResponseDefinitionBuilder found(String... allowedIds) {
        return okJson("{\"deviceId\":\"" + DEVICE + "\",\"tenantId\":\"" + TENANT + "\",\"name\":\"Gate 2\","
                + "\"allowedIds\":[" + String.join(",", allowedIds) + "],\"more\":1}");
    }

    private static void answer(ResponseDefinitionBuilder response) {
        DEVICES.stubFor(any(anyUrl()).willReturn(response));
    }

    private void advanceSeconds(long seconds) {
        now += Duration.ofSeconds(seconds).toNanos();
    }

    private static void verifyLookups(int count) {
        DEVICES.verify(count, anyRequestedFor(anyUrl()));
    }

    @Test
    void asksWithAllThreeIdsAndTheServiceToken() throws Exception {
        assertThat(directory.find(REF)).contains(new Camera(DEVICE, TENANT, "Gate 2", Set.of(TENANT, CUSTOMER)));

        DEVICES.verify(getRequestedFor(urlPathEqualTo("/internal/v1/cameras/resolve"))
                .withQueryParam("groupId", equalTo("plant 7"))
                .withQueryParam("nodeId", equalTo("node&3"))
                .withQueryParam("firmwareId", equalTo("cam-01"))
                .withHeader("X-Service-Token", equalTo("service-token")));
    }

    @Test
    void remembersAnAnswerForAMinute() throws Exception {
        directory.find(REF);
        advanceSeconds(59);
        directory.find(REF);
        verifyLookups(1);
        advanceSeconds(1);
        directory.find(REF);
        verifyLookups(2);
    }

    @Test
    void remembersAnUnknownCameraForHalfAMinute() throws Exception {
        answer(aResponse().withStatus(404));
        assertThat(directory.find(REF)).isEmpty();
        advanceSeconds(29);
        assertThat(directory.find(REF)).isEmpty();
        verifyLookups(1);

        answer(found(quoted(TENANT)));
        advanceSeconds(1);
        assertThat(directory.find(REF)).isPresent();
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 500, 503, 302, 204})
    void everyOtherAnswerCountsAsUnreachable(int status) throws Exception {
        answer(aResponse().withStatus(status));
        assertThatThrownBy(() -> directory.find(REF)).isInstanceOf(LookupFailedException.class);

        answer(found(quoted(TENANT)));
        assertThat(directory.find(REF)).as("a failure is not remembered").isPresent();

        answer(aResponse().withStatus(status));
        advanceSeconds(599);
        assertThat(directory.find(REF)).as("the last answer is used for ten minutes").isPresent();
        advanceSeconds(1);
        assertThatThrownBy(() -> directory.find(REF)).isInstanceOf(LookupFailedException.class);
    }

    @Test
    void anUnregisteredCameraIsForgottenAtOnce() throws Exception {
        directory.find(REF);
        advanceSeconds(60);
        answer(aResponse().withStatus(404));
        assertThat(directory.find(REF)).isEmpty();
        advanceSeconds(30);
        answer(aResponse().withStatus(503));
        assertThatThrownBy(() -> directory.find(REF)).isInstanceOf(LookupFailedException.class);
    }

    @Test
    void waitsAtMostOneSecond() {
        answer(found(quoted(TENANT)).withFixedDelay(3_000));
        long start = System.nanoTime();
        assertThatThrownBy(() -> directory.find(REF)).isInstanceOf(LookupFailedException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
    }

    @Test
    void aBrokenOrUnreadableAnswerIsAFailure() {
        answer(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER));
        assertThatThrownBy(() -> directory.find(REF)).isInstanceOf(LookupFailedException.class);
        for (String body : List.of("", "[]", "{}", "{\"deviceId\":\"x\",\"tenantId\":\"y\",\"allowedIds\":[]}",
                "{\"deviceId\":\"" + DEVICE + "\",\"tenantId\":\"" + TENANT + "\"}")) {
            answer(okJson(body));
            assertThatThrownBy(() -> directory.find(REF)).isInstanceOf(LookupFailedException.class);
        }
    }

    @Test
    void skipsAndCountsAllowedIdsThatAreNotUuids() throws Exception {
        answer(found(quoted("not-a-uuid"), quoted(TENANT), "null", "7", quoted("1-1-1-1-1"),
                quoted(CUSTOMER.toString().toUpperCase())));
        assertThat(directory.find(REF)).hasValueSatisfying(camera ->
                assertThat(camera.allowedIds()).containsExactlyInAnyOrder(TENANT, CUSTOMER));
        assertThat(registry.get("push.allowed.id.skipped").counter().count()).isEqualTo(4);
    }

    @Test
    void withoutAnAddressEveryLookupFails() {
        directory = directory("");
        assertThatThrownBy(() -> directory.find(REF)).isInstanceOf(LookupFailedException.class);
    }

    @Test
    void namesThatAreNotKnownGetFiveLookupsPerSecond() throws Exception {
        answer(aResponse().withStatus(404));
        int refused = 0;
        for (int i = 0; i < 30; i++) {
            try {
                directory.find(camera("cam-" + i));
            } catch (LookupFailedException e) {
                refused++;
            }
        }
        assertThat(refused).isEqualTo(25);
        verifyLookups(5);
        advanceSeconds(1);
        assertThat(directory.find(REF)).isEmpty();
    }

    @Test
    void knownCamerasKeepFifteenLookupsPerSecondOfTheirOwn() throws Exception {
        knowsOnlyKnownCameras();
        lookUpOnce(16);
        advanceSeconds(11 * 60);
        DEVICES.resetRequests();

        int refusedUnknown = 0;
        for (int i = 0; i < 100; i++) {
            try {
                directory.find(camera("other-" + i));
            } catch (LookupFailedException e) {
                refusedUnknown++;
            }
        }
        int refusedKnown = 0;
        for (int i = 0; i < 16; i++) {
            try {
                directory.find(camera("known-" + i));
            } catch (LookupFailedException e) {
                refusedKnown++;
            }
        }

        assertThat(refusedUnknown).isEqualTo(95);
        assertThat(lookupsOf("other-")).isEqualTo(5);
        assertThat(lookupsOf("known-")).isEqualTo(15);
        assertThat(refusedKnown).as("the sixteenth in the same second, with no recent answer").isEqualTo(1);
    }

    @Test
    void aKnownCameraThatMayWaitGetsTheNextFreeLookup() throws Exception {
        CameraRef patient = camera("known-patient");
        useUpKnownLookups(patient);
        assertThatThrownBy(() -> directory.find(patient)).isInstanceOf(LookupFailedException.class);

        assertThat(directory.find(patient, Duration.ofSeconds(5))).isPresent();
        assertThat(sleeps).singleElement().satisfies(nanos ->
                assertThat(Duration.ofNanos(nanos)).isLessThanOrEqualTo(Duration.ofSeconds(1)));
        assertThat(lookupsOf("known-patient")).isEqualTo(1);
    }

    @Test
    void aCallerWaitsNoLongerThanItMay() throws Exception {
        CameraRef patient = camera("known-patient");
        useUpKnownLookups(patient);

        assertThatThrownBy(() -> directory.find(patient, Duration.ofMillis(400)))
                .isInstanceOf(LookupFailedException.class);
        assertThat(sleeps.stream().mapToLong(Long::longValue).sum()).isEqualTo(Duration.ofMillis(400).toNanos());
        assertThat(lookupsOf("known-patient")).isZero();
    }

    @Test
    void aNameNotRegisteredAtItsLastLookupQueuesForTheNextLookup() throws Exception {
        knowsOnlyKnownCameras();
        CameraRef cold = camera("known-cold");
        for (int i = 0; i < CameraDirectory.UNKNOWN_LOOKUPS_PER_SECOND; i++) {
            directory.find(camera("other-" + i));
        }
        assertThatThrownBy(() -> directory.find(cold)).as("without patience").isInstanceOf(LookupFailedException.class);

        assertThat(directory.find(cold, Duration.ofSeconds(5))).as("not remembered, registered").isPresent();
        assertThat(directory.find(camera("other-0"), Duration.ofSeconds(5))).as("remembered as not registered")
                .isEmpty();
        assertThat(sleeps).singleElement().satisfies(nanos ->
                assertThat(Duration.ofNanos(nanos)).isLessThanOrEqualTo(Duration.ofSeconds(1)));
        verifyLookups(CameraDirectory.UNKNOWN_LOOKUPS_PER_SECOND + 1);
    }

    @Test
    void atMostThirtyTwoCallersQueueForNamesNotKnownToBeRegistered() throws Exception {
        answer(aResponse().withStatus(404));
        CountDownLatch go = new CountDownLatch(1);
        directory = directory(DEVICES.baseUrl(), nanos -> {
            go.await();
            sleeps.add(nanos);
            now += nanos;
        });
        for (int i = 0; i < CameraDirectory.UNKNOWN_LOOKUPS_PER_SECOND; i++) {
            directory.find(camera("other-" + i));
        }

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < CameraDirectory.MAX_UNKNOWN_WAITERS; i++) {
                CameraRef ref = camera("queued-" + i);
                executor.submit(() -> directory.find(ref, Duration.ofSeconds(5)));
            }
            Awaitility.await().atMost(Duration.ofSeconds(5))
                    .until(() -> directory.unknownWaiters() == CameraDirectory.MAX_UNKNOWN_WAITERS);

            long start = System.nanoTime();
            assertThatThrownBy(() -> directory.find(camera("one-too-many"), Duration.ofSeconds(5)))
                    .isInstanceOf(LookupFailedException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
            assertThat(sleeps).isEmpty();
            go.countDown();
        }
        assertThat(directory.unknownWaiters()).isZero();
        assertThat(lookupsOf("one-too-many")).isZero();
    }

    @Test
    void waitingCallersAreServedInTheOrderTheyCame() {
        long second = Duration.ofSeconds(1).toNanos();
        CameraDirectory.Budget budget = new CameraDirectory.Budget(2, 3, 0);
        assertThat(budget.take(0)).isTrue();
        assertThat(budget.take(0)).isTrue();
        Object first = budget.join();
        Object second2 = budget.join();
        Object third = budget.join();
        assertThat(budget.join()).as("the queue is full").isNull();

        assertThat(budget.take(second)).as("not while others queue").isFalse();
        assertThat(budget.takeInTurn(second2, second)).as("not before the first").isFalse();
        assertThat(budget.takeInTurn(first, second)).isTrue();
        assertThat(budget.takeInTurn(second2, second)).isTrue();
        assertThat(budget.takeInTurn(third, second)).as("this second is used up").isFalse();
        assertThat(budget.takeInTurn(third, 2 * second)).isTrue();
        assertThat(budget.waiting()).isZero();

        Object late = budget.join();
        budget.leave(late);
        assertThat(budget.take(2 * second)).as("a caller that gave up does not block others").isTrue();
    }

    @Test
    void whileACallerWaitsTheOthersGetNoLookup() throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        directory = directory(DEVICES.baseUrl(), nanos -> {
            waiting.countDown();
            go.await();
            now += nanos;
        });
        CameraRef patient = camera("known-patient");
        CameraRef other = otherLockThan(patient);
        useUpKnownLookups(patient, other);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Optional<Camera>> waited = executor.submit(() -> directory.find(patient, Duration.ofSeconds(5)));
            assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue();
            advanceSeconds(1);
            assertThatThrownBy(() -> directory.find(other)).isInstanceOf(LookupFailedException.class);
            go.countDown();
            assertThat(waited.get(5, TimeUnit.SECONDS)).isPresent();
        }
        assertThat(lookupsOf("known-patient")).isEqualTo(1);
        assertThat(lookupsOf("known-impatient")).isZero();
    }

    @Test
    void aWaitingCallerDoesNotHoldUpOtherNamesOfTheSameLock() throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        directory = directory(DEVICES.baseUrl(), nanos -> {
            waiting.countDown();
            go.await();
            now += nanos;
        });
        CameraRef patient = camera("known-patient");
        useUpKnownLookups(patient);
        CameraRef neighbour = sameLockAs(patient);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Optional<Camera>> waited = executor.submit(() -> directory.find(patient, Duration.ofSeconds(5)));
            assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue();

            Future<Optional<Camera>> other = executor.submit(() -> directory.find(neighbour));
            assertThat(other.get(5, TimeUnit.SECONDS)).as("answered while the other caller still waits").isEmpty();
            assertThat(waited).isNotDone();

            go.countDown();
            assertThat(waited.get(5, TimeUnit.SECONDS)).isPresent();
        }
    }

    @Test
    void aWaitingCallerWhoseCameraWasLookedUpMeanwhileUsesNoLookup() throws Exception {
        long poll = Duration.ofMillis(50).toNanos();
        CountDownLatch firstWaits = new CountDownLatch(1);
        CountDownLatch secondWaits = new CountDownLatch(1);
        CountDownLatch goFirst = new CountDownLatch(1);
        CountDownLatch goSecond = new CountDownLatch(1);
        directory = directory(DEVICES.baseUrl(), nanos -> {
            if (nanos > poll) {
                firstWaits.countDown();
                goFirst.await();
            } else {
                secondWaits.countDown();
                goSecond.await();
            }
            now += nanos;
        });
        CameraRef patient = camera("known-patient");
        CameraRef[] spares = new CameraRef[CameraDirectory.KNOWN_LOOKUPS_PER_SECOND];
        for (int i = 0; i < spares.length; i++) {
            spares[i] = camera("known-spare-" + i);
        }
        CameraRef[] patientAndSpares = new CameraRef[spares.length + 1];
        patientAndSpares[0] = patient;
        System.arraycopy(spares, 0, patientAndSpares, 1, spares.length);
        useUpKnownLookups(patientAndSpares);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Optional<Camera>> first = executor.submit(() -> directory.find(patient, Duration.ofSeconds(5)));
            assertThat(firstWaits.await(5, TimeUnit.SECONDS)).isTrue();
            Future<Optional<Camera>> second = executor.submit(() -> directory.find(patient, Duration.ofSeconds(5)));
            assertThat(secondWaits.await(5, TimeUnit.SECONDS)).isTrue();

            goFirst.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isPresent();
            goSecond.countDown();
            assertThat(second.get(5, TimeUnit.SECONDS)).as("the answer the first caller got").isPresent();
        }
        assertThat(lookupsOf("known-patient")).isEqualTo(1);

        for (int i = 0; i < spares.length - 1; i++) {
            assertThat(directory.find(spares[i])).as("lookup %d of this second", i + 2).isPresent();
        }
        assertThatThrownBy(() -> directory.find(spares[spares.length - 1])).as("all fifteen used")
                .isInstanceOf(LookupFailedException.class);
    }

    /** A camera whose lookups do not wait for those of {@code ref}. */
    private static CameraRef otherLockThan(CameraRef ref) {
        for (int i = 0; ; i++) {
            CameraRef other = camera("known-impatient-" + i);
            if (Math.floorMod(other.hashCode(), 64) != Math.floorMod(ref.hashCode(), 64)) {
                return other;
            }
        }
    }

    /** A name that device-management does not know and that shares the lock of {@code ref}. */
    private static CameraRef sameLockAs(CameraRef ref) {
        for (int i = 0; ; i++) {
            CameraRef other = camera("neighbour-" + i);
            if (!other.equals(ref) && Math.floorMod(other.hashCode(), 64) == Math.floorMod(ref.hashCode(), 64)) {
                return other;
            }
        }
    }

    @Test
    void namesThatAreNotKnownDoNotPushKnownCamerasOutOfMemory() throws Exception {
        knowsOnlyKnownCameras();
        lookUpOnce(1);
        for (int i = 0; i < 2_100; i++) {
            if (i % CameraDirectory.UNKNOWN_LOOKUPS_PER_SECOND == 0) {
                now += Duration.ofMillis(1_001).toNanos();
            }
            assertThat(directory.find(camera("other-" + i))).isEmpty();
        }
        answer(aResponse().withStatus(503));

        assertThat(directory.find(camera("known-0"))).as("the last answer, from less than ten minutes ago")
                .isPresent();
    }

    @Test
    void reportsFailuresAtMostEveryTenSeconds() {
        answer(aResponse().withStatus(503));
        String text;
        try (LogCapture log = new LogCapture()) {
            for (int i = 0; i < 30; i++) {
                CameraRef ref = camera("cam-" + i);
                assertThatThrownBy(() -> directory.find(ref)).isInstanceOf(LookupFailedException.class);
            }
            text = log.text();
        }
        assertThat(text.lines().filter(line -> line.startsWith(CameraDirectory.class.getName() + " Camera lookup failed")))
                .hasSize(1);
    }

    @Test
    void eventsThatArriveTogetherShareOneLookup() throws Exception {
        answer(found(quoted(TENANT)).withFixedDelay(200));
        List<Future<?>> finds = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 20; i++) {
                finds.add(executor.submit(() -> directory.find(REF)));
            }
        }
        for (Future<?> find : finds) {
            assertThat(find.get()).isNotNull();
        }
        verifyLookups(1);
    }
}
