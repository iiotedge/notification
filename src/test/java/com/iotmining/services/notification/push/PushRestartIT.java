package com.iotmining.services.notification.push;

import com.iotmining.services.notification.NotificationApplication;
import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.domain.Platform;
import com.iotmining.services.notification.push.support.CameraMessages;
import com.iotmining.services.notification.push.support.PushEnvironment;
import com.iotmining.services.notification.push.support.TestTls;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.iotmining.services.notification.push.support.CameraMessages.TAMPER;
import static com.iotmining.services.notification.push.support.CameraMessages.TIME;
import static com.iotmining.services.notification.push.support.PushEnvironment.SERVICES;
import static com.iotmining.services.notification.push.support.PushEnvironment.callCount;
import static com.iotmining.services.notification.push.support.PushEnvironment.calls;
import static com.iotmining.services.notification.push.support.PushEnvironment.provisionCamera;
import static com.iotmining.services.notification.push.support.PushEnvironment.providersAnswer;
import static com.iotmining.services.notification.push.support.PushEnvironment.publish;
import static com.iotmining.services.notification.push.support.PushEnvironment.register;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** An alert neither gets lost nor comes twice when the service stops or dies. */
class PushRestartIT {

    private final String camera = "cam-" + UUID.randomUUID();
    private final UUID tenant = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        PushEnvironment.reset();
        provisionCamera(camera, tenant);
    }

    private static List<String> registerPhones(ConfigurableApplicationContext service, UUID tenant, int count) {
        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            tokens.add(register(service, tenant, i % 2 == 0 ? Platform.IOS : Platform.ANDROID).token());
        }
        return tokens;
    }

    /** Waits until the number of calls has not changed for a while: every phone that is claimed has its call. */
    private static void awaitPause(long moreThan) {
        long[] last = {-1, System.nanoTime()};
        await().pollInterval(Duration.ofMillis(50)).atMost(Duration.ofSeconds(60)).until(() -> {
            long count = callCount();
            if (count != last[0]) {
                last[0] = count;
                last[1] = System.nanoTime();
            }
            return count > moreThan && System.nanoTime() - last[1] > Duration.ofMillis(600).toNanos();
        });
    }

    private static void assertEachOnce(List<String> tokens) throws InterruptedException {
        await().atMost(Duration.ofSeconds(60)).until(() -> calls().size() == tokens.size());
        Thread.sleep(2_000);
        assertThat(calls()).containsOnlyKeys(tokens);
        assertThat(calls().values()).containsOnly(1L);
    }

    @Test
    void tamperWaitsAtTheBrokerWhileTheServiceIsAway() throws Exception {
        List<String> tokens;
        try (ConfigurableApplicationContext service = PushEnvironment.start()) {
            tokens = registerPhones(service, tenant, 2);
        }
        publish(camera, EventKind.TAMPER, TIME, TIME, TAMPER);
        publish(camera, EventKind.AI, TIME, TIME, CameraMessages.AI);
        Thread.sleep(500);
        assertThat(callCount()).isZero();

        try (ConfigurableApplicationContext ignored = PushEnvironment.start()) {
            assertEachOnce(tokens);
        }
    }

    /**
     * The stop waits ten seconds for the alerts in flight, and the web server then takes up to a few seconds more to
     * close. The fan-out needs 25 seconds (one call alone on the new connection, then four rounds of 100 calls of five
     * seconds each), so the next start has to finish it.
     */
    @Test
    void aStopInTheMiddleOfAFanOutContinuesAfterTheStart() throws Exception {
        List<String> tokens;
        try (ConfigurableApplicationContext service = PushEnvironment.start()) {
            tokens = registerPhones(service, tenant, 400);
            providersAnswer(aResponse().withFixedDelay(5_000));
            publish(camera, EventKind.TAMPER, TIME, TIME, TAMPER);
            awaitPause(50);
        }
        assertThat(callCount()).isBetween(51L, 399L);

        providersAnswer(aResponse());
        try (ConfigurableApplicationContext ignored = PushEnvironment.start()) {
            assertEachOnce(tokens);
        }
    }

    /** The service runs in a process of its own here, as in production: HTTPS to the providers, and a hard kill. */
    @Test
    void aCrashInTheMiddleOfAFanOutContinuesAfterTheStart() throws Exception {
        List<String> tokens;
        try (ConfigurableApplicationContext service = PushEnvironment.start()) {
            tokens = registerPhones(service, tenant, 350);
        }
        providersAnswer(aResponse().withFixedDelay(2_500));
        Process crashing = startProcess();
        try {
            publish(camera, EventKind.TAMPER, TIME, TIME, TAMPER);
            awaitPause(50);
        } finally {
            crashing.destroyForcibly();
            assertThat(crashing.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(callCount()).isBetween(51L, 349L);
        assertThat(SERVICES.getAllServeEvents()).filteredOn(event -> event.getRequest().getUrl().startsWith("/3/"))
                .isNotEmpty().allMatch(event -> event.getRequest().getProtocol().equals("HTTP/2.0"));

        providersAnswer(aResponse());
        try (ConfigurableApplicationContext ignored = PushEnvironment.start()) {
            assertEachOnce(tokens);
        }
    }

    private static Process startProcess() throws IOException {
        String https = "https://localhost:" + SERVICES.httpsPort();
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-Xmx512m");
        command.addAll(TestTls.trustArguments());
        command.addAll(List.of("-cp", System.getProperty("surefire.test.class.path",
                System.getProperty("java.class.path")), NotificationApplication.class.getName()));
        command.addAll(PushEnvironment.settings(
                "--iiotedge.notification.push.apns.production-url=" + https,
                "--iiotedge.notification.push.fcm.url=" + https));
        ProcessBuilder process = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(Path.of("target", "push-crash.log").toFile());
        process.environment().putAll(PushEnvironment.variables());
        return process.start();
    }
}
