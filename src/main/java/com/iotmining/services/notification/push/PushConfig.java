package com.iotmining.services.notification.push;

import com.iotmining.services.notification.push.application.EventAge;
import com.iotmining.services.notification.push.application.EventParser;
import com.iotmining.services.notification.push.application.MessageFormatter;
import com.iotmining.services.notification.push.application.PushDispatcher;
import com.iotmining.services.notification.push.application.PushMetrics;
import com.iotmining.services.notification.push.application.PushProvider;
import com.iotmining.services.notification.push.application.PushRouter;
import com.iotmining.services.notification.push.application.PushStatus;
import com.iotmining.services.notification.push.application.RegistryService;
import com.iotmining.services.notification.push.application.SourceGate;
import com.iotmining.services.notification.push.domain.Platform;
import com.iotmining.services.notification.push.infrastructure.ApnsClient;
import com.iotmining.services.notification.push.infrastructure.CameraDirectory;
import com.iotmining.services.notification.push.infrastructure.CameraEventSubscriber;
import com.iotmining.services.notification.push.infrastructure.DeliveryClaims;
import com.iotmining.services.notification.push.infrastructure.DryRunClient;
import com.iotmining.services.notification.push.infrastructure.FcmClient;
import com.iotmining.services.notification.push.infrastructure.InstallationRepository;
import com.iotmining.services.notification.push.infrastructure.PreferenceRepository;
import com.iotmining.services.notification.push.infrastructure.ProviderHttp;
import com.iotmining.services.notification.push.infrastructure.PushDatabase;
import com.iotmining.services.notification.push.infrastructure.SnapshotUrlClient;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.PropertySource;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * The push module. Nothing here connects to another system or rejects a setting while the application starts; that is
 * the task of {@link PushLifecycle}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnPush
@PropertySource("classpath:push/push-enabled.properties")
public class PushConfig {

    private static final Logger log = LoggerFactory.getLogger(PushConfig.class);

    @Bean
    PushProperties pushProperties(Environment environment) {
        return PushProperties.load(environment);
    }

    @Bean(destroyMethod = "shutdownNow", defaultCandidate = false)
    ExecutorService pushExecutor() {
        return Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("push-", 0).factory());
    }

    @Bean
    PushStatus pushStatus() {
        return new PushStatus();
    }

    @Bean
    PushMetrics pushMetrics(ObjectProvider<MeterRegistry> registry) {
        return new PushMetrics(registry.getIfAvailable(SimpleMeterRegistry::new));
    }

    @Bean
    PushDatabase pushDatabase(PushProperties settings) {
        return new PushDatabase(settings.datasource());
    }

    @Bean
    InstallationRepository pushInstallationRepository(PushDatabase database) {
        return new InstallationRepository(database);
    }

    @Bean
    PreferenceRepository pushPreferenceRepository(PushDatabase database) {
        return new PreferenceRepository(database);
    }

    @Bean
    DeliveryClaims pushDeliveryClaims(RedisConnectionFactory connectionFactory) {
        return new DeliveryClaims(connectionFactory);
    }

    @Bean
    RegistryService pushRegistryService(InstallationRepository installations, PreferenceRepository preferences,
                                        DeliveryClaims claims, PushStatus status) {
        return new RegistryService(installations, preferences, claims, status);
    }

    /** Holds the retries of alerts until they are due; they are sent on the push executor. */
    @Bean(destroyMethod = "shutdownNow", defaultCandidate = false)
    ScheduledExecutorService pushRetryTimer() {
        return Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("push-retries").daemon().factory());
    }

    @Bean
    PushDispatcher pushDispatcher(PushProperties settings, DeliveryClaims claims, InstallationRepository installations,
                                  PushMetrics metrics, @Qualifier("pushExecutor") ExecutorService executor,
                                  @Qualifier("pushRetryTimer") ScheduledExecutorService retryTimer) {
        return new PushDispatcher(providers(settings, executor), claims,
                new SnapshotUrlClient(settings.media(), internalHttp(executor)), installations, metrics, executor,
                (delay, task) -> retryTimer.schedule(task, delay.toNanos(), TimeUnit.NANOSECONDS),
                settings.maxAge(), Clock.systemUTC(), () -> ThreadLocalRandom.current().nextDouble());
    }

    @Bean
    PushRouter pushRouter(PushProperties settings, InstallationRepository installations, PushDispatcher dispatcher,
                          PushMetrics metrics, @Qualifier("pushExecutor") ExecutorService executor) {
        return new PushRouter(new EventParser(), new EventAge(settings.maxAge(), settings.tamperMaxAge()),
                new SourceGate(settings.gate(), System::nanoTime),
                new CameraDirectory(settings.deviceManagement(), internalHttp(executor), metrics, System::nanoTime),
                installations, new MessageFormatter(), dispatcher, metrics, executor, Clock.systemUTC());
    }

    @Bean
    CameraEventSubscriber pushCameraEventSubscriber(PushProperties settings, PushRouter router) {
        return new CameraEventSubscriber(settings.mqtt(), router);
    }

    @Bean
    PushLifecycle pushLifecycle(PushProperties settings, PushDatabase database, CameraEventSubscriber subscriber,
                                PushRouter router, PushDispatcher dispatcher, InstallationRepository installations,
                                PushMetrics metrics, PushStatus status) {
        return new PushLifecycle(settings, database, subscriber, router, dispatcher, installations, metrics, status);
    }

    private static Map<Platform, PushProvider> providers(PushProperties settings, ExecutorService executor) {
        if (settings.dryRun()) {
            PushProvider dryRun = new DryRunClient();
            return Map.of(Platform.IOS, dryRun, Platform.ANDROID, dryRun);
        }
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2)
                .connectTimeout(Duration.ofSeconds(2)).executor(executor).build();
        ProviderHttp http = new ProviderHttp(client);
        ApnsClient apns = new ApnsClient(settings.apns(), http, Clock.systemUTC());
        FcmClient fcm = new FcmClient(settings.fcm(), http, Clock.systemUTC(), executor);
        if (!apns.isConfigured()) {
            log.warn("APNs is not configured: iPhones with release builds get no alerts");
        }
        switch (apns.sandboxKey()) {
            case PRODUCTION -> {
                if (apns.isConfigured()) {
                    log.info("APNs sandbox uses the production key");
                }
            }
            case NONE -> log.warn("APNs sandbox is off (APNS_SANDBOX_KEY_P8_B64 and APNS_SANDBOX_KEY_ID are not "
                    + "usable together): iPhones with development builds get no alerts");
            case OWN -> log.info("APNs sandbox uses its own key");
        }
        if (!fcm.isConfigured()) {
            log.warn("FCM is not configured: Android phones get no alerts");
        }
        return Map.of(Platform.IOS, apns, Platform.ANDROID, fcm);
    }

    private static HttpClient internalHttp(ExecutorService executor) {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(300)).executor(executor).build();
    }
}
