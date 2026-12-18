package com.iotmining.services.notification.push;

import com.iotmining.services.notification.push.support.Tokens;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.PropertySource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Without {@code PUSH_ENABLED} the module does not exist, even if everything it needs is configured. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class PushDisabledTest {

    private static final String SECRET = Tokens.newSecret();
    private static final AtomicInteger CONNECTIONS = new AtomicInteger();
    private static final ServerSocket LISTENER = listen();

    @LocalServerPort
    private int port;

    @Autowired
    private ConfigurableApplicationContext context;

    private static ServerSocket listen() {
        try {
            ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread.ofVirtual().start(() -> {
                while (true) {
                    try {
                        socket.accept().close();
                        CONNECTIONS.incrementAndGet();
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            return socket;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @DynamicPropertySource
    static void environment(DynamicPropertyRegistry registry) {
        String address = "localhost:" + LISTENER.getLocalPort();
        registry.add("jwt.secret", () -> SECRET);
        registry.add("SPRING_DATASOURCE_URL", () -> "jdbc:postgresql://" + address + "/test");
        registry.add("PUSH_MQTT_URL", () -> "tcp://" + address);
        registry.add("DMS_URL", () -> "http://" + address);
        registry.add("DMS_INTERNAL_TOKEN", Tokens::newSecret);
    }

    @AfterAll
    static void tearDown() throws IOException {
        LISTENER.close();
    }

    @Test
    void thereIsNoBeanOfTheModule() {
        assertThat(Arrays.stream(context.getBeanDefinitionNames())
                .filter(name -> name.toLowerCase().contains("push")
                        || String.valueOf(context.getType(name)).contains("notification.push.")))
                .containsExactly("pushNotificationHandler");
        for (Class<?> type : List.of(DataSource.class, HikariDataSource.class, Flyway.class,
                PrometheusMeterRegistry.class)) {
            assertThat(context.getBeanNamesForType(type)).as(type.getSimpleName()).isEmpty();
        }
        assertThat(context.getEnvironment().getPropertySources()).extracting(PropertySource::getName)
                .noneMatch(name -> name.contains("push-enabled"));
    }

    @ParameterizedTest
    @CsvSource({
            "PUT,    /api/notifications/push/devices/ID",
            "DELETE, /api/notifications/push/devices/ID",
            "GET,    /api/notifications/push/preferences",
            "PUT,    /api/notifications/push/preferences",
            "POST,   /api/notifications/push/read-all",
            "DELETE, /api/notifications/internal/push/users/ID/installations",
            "DELETE, /api/notifications/internal/push/users/ID/installations/ID",
            "GET,    /actuator/prometheus"})
    void itsEndpointsDoNotExist(String method, String path) throws Exception {
        String id = UUID.randomUUID().toString();
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + path.replace("ID", id)))
                .header("Authorization", "Bearer " + new Tokens(SECRET).user(UUID.randomUUID(), UUID.randomUUID()))
                .method(method, HttpRequest.BodyPublishers.ofString("{}")).build();
        assertThat(HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode())
                .isEqualTo(404);
    }

    @Test
    void nothingIsConnected() throws Exception {
        Thread.sleep(2_000);
        assertThat(CONNECTIONS).as("connections to database, broker and device-management").hasValue(0);
    }
}
