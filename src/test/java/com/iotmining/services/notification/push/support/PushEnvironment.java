package com.iotmining.services.notification.push.support;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5BlockingClient;
import com.iotmining.services.notification.NotificationApplication;
import com.iotmining.services.notification.push.application.PushJson;
import com.iotmining.services.notification.push.application.PushStatus;
import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.domain.Platform;
import org.awaitility.Awaitility;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;

/**
 * Everything the push module talks to: a broker, a database with tables of other services and Redis in containers; the
 * push services and device-management in WireMock. The containers are shared by all tests and removed with the JVM.
 */
public final class PushEnvironment {

    private static final String APNS_PATH = "/3/device/";
    public static final String FCM_PATH = "/v1/projects/test-project/messages:send";

    private static final Duration START_TIMEOUT = Duration.ofMinutes(3);

    private static final GenericContainer<?> BROKER = new GenericContainer<>("eclipse-mosquitto:2")
            .withExposedPorts(1883)
            .withCopyToContainer(Transferable.of("listener 1883\nallow_anonymous true\n"),
                    "/mosquitto/config/mosquitto.conf")
            .waitingFor(Wait.forLogMessage(".*mosquitto version .* running.*", 1).withStartupTimeout(START_TIMEOUT));
    private static final PostgreSQLContainer DATABASE = new PostgreSQLContainer("postgres:17")
            .withStartupTimeout(START_TIMEOUT);
    private static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379)
            .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1).withStartupTimeout(START_TIMEOUT));

    public static final TcpProxy BROKER_PROXY;
    public static final TcpProxy DATABASE_PROXY;
    public static final TcpProxy REDIS_PROXY;

    /** APNs, FCM with its token endpoint, and device-management. */
    public static final WireMockServer SERVICES = new WireMockServer(TestTls.wireMock().containerThreads(300));
    public static final FakeSmtpServer MAIL = new FakeSmtpServer();
    /** The signing key of this environment: a new one per run, as real sends refuse a key that is part of the code. */
    public static final String SECRET = Tokens.newSecret();
    public static final Tokens TOKENS = new Tokens(SECRET);

    private static final String SERVICE_ACCOUNT;

    static {
        Stream.of(BROKER, DATABASE, REDIS).parallel().forEach(GenericContainer::start);
        SERVICES.start();
        BROKER_PROXY = new TcpProxy(BROKER.getHost(), BROKER.getMappedPort(1883));
        DATABASE_PROXY = new TcpProxy(DATABASE.getHost(), DATABASE.getMappedPort(5432));
        REDIS_PROXY = new TcpProxy(REDIS.getHost(), REDIS.getMappedPort(6379));
        SERVICE_ACCOUNT = TestKeys.serviceAccount("http://localhost:" + SERVICES.port() + "/token");
        jdbc().sql("""
                CREATE TABLE device (id uuid PRIMARY KEY);
                CREATE TABLE flyway_schema_history (installed_rank int PRIMARY KEY, version varchar(50));
                INSERT INTO flyway_schema_history VALUES (1, '203001010000')""").update();
    }

    /** A phone that the test registered. */
    public record Phone(UUID installationId, UUID userId, UUID tenantId, Platform platform, String token) {
    }

    private PushEnvironment() {
    }

    /** Puts everything back into service and forgets phones, claims and calls. */
    public static void reset() {
        Stream.of(BROKER_PROXY, DATABASE_PROXY, REDIS_PROXY).forEach(TcpProxy::restore);
        SERVICES.resetAll();
        MAIL.mails.clear();
        SERVICES.stubFor(post(urlEqualTo("/token"))
                .willReturn(okJson("{\"access_token\":\"access\",\"expires_in\":3600,\"token_type\":\"Bearer\"}")));
        providersAnswer(aResponse());
        if (hasTables()) {
            jdbc().sql("TRUNCATE ntf_push_installation, ntf_push_preference").update();
        }
        try {
            REDIS.execInContainer("redis-cli", "FLUSHALL");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Runs a command of {@code redis-cli} against the Redis of the service and returns its output. */
    public static String redis(String... command) {
        String[] line = new String[command.length + 1];
        line[0] = "redis-cli";
        System.arraycopy(command, 0, line, 1, command.length);
        try {
            return REDIS.execInContainer(line).getStdout().trim();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    public static boolean hasTables() {
        return jdbc().sql("SELECT to_regclass('ntf_push_installation') IS NOT NULL").query(Boolean.class).single();
    }

    /** Both providers accept every alert, with the delay or headers of {@code response}. */
    public static void providersAnswer(ResponseDefinitionBuilder response) {
        SERVICES.stubFor(post(urlPathMatching(APNS_PATH + ".*")).willReturn(response));
        SERVICES.stubFor(post(urlEqualTo(FCM_PATH))
                .willReturn(response.withBody("{\"name\":\"projects/test-project/messages/1\"}")));
    }

    /** Tells device-management who may see a camera. */
    public static UUID provisionCamera(String firmwareId, UUID tenantId, UUID... alsoAllowed) {
        UUID deviceId = UUID.randomUUID();
        String allowed = Stream.concat(Stream.of(tenantId), Stream.of(alsoAllowed))
                .map(id -> "\"" + id + "\"").collect(Collectors.joining(","));
        SERVICES.stubFor(get(urlPathEqualTo("/internal/v1/cameras/resolve"))
                .withQueryParam("groupId", equalTo(CameraMessages.GROUP))
                .withQueryParam("nodeId", equalTo(CameraMessages.NODE))
                .withQueryParam("firmwareId", equalTo(firmwareId))
                .willReturn(okJson("{\"deviceId\":\"%s\",\"tenantId\":\"%s\",\"name\":\"Gate 2\",\"allowedIds\":[%s]}"
                        .formatted(deviceId, tenantId, allowed))));
        return deviceId;
    }

    /** The settings of the service in this environment; {@code more} replaces settings of the same name. */
    public static List<String> settings(String... more) {
        String push = "--iiotedge.notification.push.";
        List<String> settings = new ArrayList<>(List.of(
                "--spring.profiles.active=test", "--server.port=0",
                "--jwt.secret=" + SECRET,
                "--spring.mail.port=" + MAIL.port(),
                "--spring.data.redis.port=" + REDIS_PROXY.port(),
                push + "enabled=true", push + "dry-run=false", push + "retry-interval=500ms",
                push + "datasource.url=" + DATABASE.getJdbcUrl()
                        .replace(":" + DATABASE.getMappedPort(5432) + "/", ":" + DATABASE_PROXY.port() + "/"),
                push + "datasource.username=" + DATABASE.getUsername(),
                push + "datasource.password=" + DATABASE.getPassword(),
                push + "mqtt.url=tcp://localhost:" + BROKER_PROXY.port(),
                push + "device-management.url=http://localhost:" + SERVICES.port(),
                push + "device-management.token=service-token",
                push + "apns.key-p8-b64=" + TestKeys.p8(TestKeys.APNS),
                push + "apns.key-id=KEY1234567", push + "apns.team-id=TEAM123456",
                push + "apns.production-url=http://localhost:" + SERVICES.port(),
                push + "apns.sandbox-url=http://localhost:" + SERVICES.port(),
                push + "fcm.service-account-b64=" + SERVICE_ACCOUNT,
                push + "fcm.url=http://localhost:" + SERVICES.port()));
        for (String setting : more) {
            String name = setting.substring(0, setting.indexOf('=') + 1);
            settings.removeIf(existing -> existing.startsWith(name));
            settings.add(setting);
        }
        return settings;
    }

    /** Starts the service and waits until push is ready. */
    public static ConfigurableApplicationContext start(String... more) {
        ConfigurableApplicationContext service = startWithoutWaiting(more);
        awaitReady(service);
        return service;
    }

    /** Starts the service with {@code JWT_SECRET} set in its environment, as a deployment does. */
    public static ConfigurableApplicationContext startWithoutWaiting(String... more) {
        return startWithKey(SECRET, more);
    }

    /** Starts the service with {@code key} as its signing key, from the command line and from {@code JWT_SECRET}. */
    public static ConfigurableApplicationContext startWithKey(String key, String... more) {
        List<String> settings = new ArrayList<>(settings(more));
        settings.removeIf(setting -> setting.startsWith("--jwt.secret="));
        settings.add("--jwt.secret=" + key);
        return new SpringApplicationBuilder(NotificationApplication.class).initializers(new JwtSecretVariable(key))
                .run(settings.toArray(String[]::new));
    }

    /** Starts the service with the signing key from the command line only, and no {@code JWT_SECRET} variable. */
    public static ConfigurableApplicationContext startWithoutKeyVariable(String... more) {
        return new SpringApplicationBuilder(NotificationApplication.class)
                .initializers(JwtSecretVariable.absent())
                .run(settings(more).toArray(String[]::new));
    }

    /** The environment variables a deployment sets for a service that runs in a process of its own. */
    public static Map<String, String> variables() {
        return Map.of("JWT_SECRET", SECRET);
    }

    public static void awaitReady(ConfigurableApplicationContext service) {
        Awaitility.await().atMost(Duration.ofSeconds(30)).until(service.getBean(PushStatus.class)::isStarted);
    }

    public static HttpResponse<String> call(ConfigurableApplicationContext service, String method, String path,
                                            String token, String body) {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:"
                        + service.getEnvironment().getProperty("local.server.port") + path))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .header("X-Prospect-ID", UUID.randomUUID().toString())
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Sends a login code as auth-service does, with an internal token signed with the key of the service. */
    public static boolean deliversLoginCode(ConfigurableApplicationContext service) {
        return deliversLoginCode(service, TOKENS);
    }

    /** Sends a login code as auth-service does, with an internal token signed with {@code tokens}. */
    public static boolean deliversLoginCode(ConfigurableApplicationContext service, Tokens tokens) {
        MAIL.mails.clear();
        HttpResponse<String> response = call(service, "POST", "/api/notifications/internal/send",
                tokens.internal("notification-service", Duration.ofMinutes(10)), """
                {"type":"EMAIL","payload":{"to":"user@example.com","subject":"Your code","body":"482913"}}""");
        return response.statusCode() == 200 && response.body().contains("\"delivered\":true")
                && MAIL.mails.size() == 1;
    }

    public static Phone newPhone(UUID userId, UUID tenantId, Platform platform) {
        byte[] random = new byte[32];
        ThreadLocalRandom.current().nextBytes(random);
        return new Phone(UUID.randomUUID(), userId, tenantId, platform, HexFormat.of().formatHex(random));
    }

    /** Registers a phone through the API, as the app on it does after its user signed in. */
    public static Phone register(ConfigurableApplicationContext service, Phone phone) {
        HttpResponse<String> response = call(service, "PUT",
                "/api/notifications/push/devices/" + phone.installationId(),
                TOKENS.mobile(phone.userId(), phone.tenantId(), phone.installationId()),
                "{\"platform\":\"" + phone.platform().value() + "\",\"token\":\"" + phone.token() + "\"}");
        if (response.statusCode() != 204) {
            throw new IllegalStateException(response.statusCode() + " " + response.body());
        }
        return phone;
    }

    public static Phone register(ConfigurableApplicationContext service, UUID tenantId, Platform platform) {
        return register(service, newPhone(UUID.randomUUID(), tenantId, platform));
    }

    /** Publishes as a camera does: with QoS 1. */
    public static void publish(String firmwareId, EventKind kind, long timestampMs, long sentAtMs, String payload) {
        Mqtt5BlockingClient camera = MqttClient.builder().useMqttVersion5().serverHost(BROKER.getHost())
                .serverPort(BROKER.getMappedPort(1883)).buildBlocking();
        camera.connect();
        camera.publishWith().topic(CameraMessages.topic(firmwareId, kind)).qos(MqttQos.AT_LEAST_ONCE)
                .payload(CameraMessages.message(firmwareId, kind, timestampMs, sentAtMs, payload)).send();
        camera.disconnect();
    }

    /** @return how often each phone token was handed to its push service */
    public static Map<String, Long> calls() {
        return requests().collect(Collectors.groupingBy(token -> token, LinkedHashMap::new, Collectors.counting()));
    }

    private static Stream<String> requests() {
        Stream<String> apns = SERVICES.findAll(postRequestedFor(urlPathMatching(APNS_PATH + ".*"))).stream()
                .map(request -> request.getUrl().substring(APNS_PATH.length()));
        Stream<String> fcm = SERVICES.findAll(postRequestedFor(urlEqualTo(FCM_PATH))).stream()
                .map(LoggedRequest::getBody)
                .map(body -> PushJson.read(body).orElseThrow().path("message").path("token").asText());
        return Stream.concat(apns, fcm);
    }

    public static long callCount() {
        return requests().count();
    }

    public static JdbcClient jdbc() {
        return JdbcClient.create(new DriverManagerDataSource(
                DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword()));
    }
}
