package com.iotmining.services.notification.push;

import com.iotmining.services.notification.push.application.PushDispatcher;
import com.iotmining.services.notification.push.application.PushMetrics;
import com.iotmining.services.notification.push.application.PushRouter;
import com.iotmining.services.notification.push.application.PushStatus;
import com.iotmining.services.notification.push.infrastructure.CameraEventSubscriber;
import com.iotmining.services.notification.push.infrastructure.InstallationRepository;
import com.iotmining.services.notification.push.infrastructure.PushDatabase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import java.time.Duration;
import java.util.List;

/**
 * Starts the push module in the background, after the application. A step that fails is tried again later; the rest of
 * the service is not affected.
 */
public class PushLifecycle implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(PushLifecycle.class);
    private static final Duration SUBSCRIBE_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration POLL = Duration.ofMillis(100);
    private static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration UPKEEP_INTERVAL = Duration.ofSeconds(30);
    private static final Duration PURGE_INTERVAL = Duration.ofDays(1);

    private final PushProperties settings;
    private final PushDatabase database;
    private final CameraEventSubscriber subscriber;
    private final PushRouter router;
    private final PushDispatcher dispatcher;
    private final InstallationRepository installations;
    private final PushMetrics metrics;
    private final PushStatus status;

    private volatile Thread worker;

    public PushLifecycle(PushProperties settings, PushDatabase database, CameraEventSubscriber subscriber,
                         PushRouter router, PushDispatcher dispatcher, InstallationRepository installations,
                         PushMetrics metrics, PushStatus status) {
        this.settings = settings;
        this.database = database;
        this.subscriber = subscriber;
        this.router = router;
        this.dispatcher = dispatcher;
        this.installations = installations;
        this.metrics = metrics;
        this.status = status;
        metrics.registerReady(() -> status.isStarted() && subscriber.isSubscribed());
        metrics.registerLoad(router::alertsInFlight, dispatcher::callsInFlight, dispatcher::pendingRetries);
    }

    @Override
    public synchronized void start() {
        if (worker == null) {
            dispatcher.resumeRetries();
            router.resume();
            worker = Thread.ofVirtual().name("push-lifecycle").start(this::run);
        }
    }

    @Override
    public synchronized void stop() {
        Thread current = worker;
        if (current == null) {
            return;
        }
        worker = null;
        status.setStarted(false);
        current.interrupt();
        try {
            current.join(Duration.ofSeconds(5));
            router.drain(DRAIN_TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // Pending retries end as failed; their claims stay, so a redelivered event cannot send twice.
        dispatcher.stopRetries();
        subscriber.stop();
    }

    @Override
    public boolean isRunning() {
        return worker != null;
    }

    private void run() {
        try {
            while (!startUp()) {
                Thread.sleep(settings.retryInterval());
            }
            upkeep();
        } catch (InterruptedException e) {
            log.debug("Push lifecycle ended");
        }
    }

    private boolean startUp() throws InterruptedException {
        String step = "settings";
        try {
            List<String> problems = settings.problems();
            if (!problems.isEmpty()) {
                throw new IllegalStateException(String.join("; ", problems));
            }
            step = "database";
            database.migrate();
            step = "MQTT";
            subscriber.start();
            awaitSubscription();
            if (settings.deviceManagement().url().isBlank()) {
                log.warn("DMS_URL is not set: cameras cannot be looked up and no event becomes an alert");
            }
            if (!settings.media().url().isBlank() && settings.media().snapshotHost().isBlank()) {
                log.warn("PUSH_SNAPSHOT_HOST is not set: alerts carry no image");
            }
            status.setStarted(true);
            log.info("Push is ready (dry run: {})", settings.dryRun());
            return true;
        } catch (IllegalStateException e) {
            log.error("Push cannot start ({}): {}", step, e.getMessage());
        } catch (RuntimeException e) {
            // Messages of the driver can contain connection settings.
            log.error("Push cannot start ({}): {}", step, e.getClass().getSimpleName());
        }
        return false;
    }

    private void awaitSubscription() throws InterruptedException {
        long deadline = System.nanoTime() + SUBSCRIBE_TIMEOUT.toNanos();
        while (!subscriber.isSubscribed()) {
            if (System.nanoTime() >= deadline) {
                throw new IllegalStateException("no subscription to camera events yet");
            }
            Thread.sleep(POLL);
        }
    }

    private void upkeep() throws InterruptedException {
        long purgedAt = System.nanoTime() - PURGE_INTERVAL.toNanos();
        while (true) {
            try {
                subscriber.ensureSubscribed();
                if (System.nanoTime() - purgedAt >= PURGE_INTERVAL.toNanos()) {
                    int purged = installations.purge();
                    purgedAt = System.nanoTime();
                    log.info("Purged {} stale installations", purged);
                }
                metrics.activeTokens(installations.countByPlatform());
            } catch (RuntimeException e) {
                log.warn("Push upkeep failed: {}", e.getClass().getSimpleName());
            }
            Thread.sleep(UPKEEP_INTERVAL);
        }
    }
}
