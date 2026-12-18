package com.iotmining.services.notification.push.infrastructure;

import com.iotmining.services.notification.push.support.StreamLimitedServer;
import com.iotmining.services.notification.push.support.TestTls;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class ProviderHttpTest {

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    private static HttpRequest request(StreamLimitedServer server, long delay) {
        return HttpRequest.newBuilder(URI.create(server.url() + "/x"))
                .header(StreamLimitedServer.DELAY, Long.toString(delay))
                .POST(HttpRequest.BodyPublishers.ofString("body")).build();
    }

    private List<Future<HttpResponse<byte[]>>> sendTogether(ProviderHttp http, StreamLimitedServer server, int count) {
        List<Future<HttpResponse<byte[]>>> answers = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            answers.add(executor.submit(() -> http.send(request(server, 100))));
        }
        return answers;
    }

    @Test
    void parallelRequestsShareOneConnection() throws Exception {
        try (StreamLimitedServer server = new StreamLimitedServer(1_000)) {
            for (Future<HttpResponse<byte[]>> answer
                    : sendTogether(new ProviderHttp(TestTls.client(), Duration.ofSeconds(5)), server, 50)) {
                assertThat(answer.get().statusCode()).isEqualTo(200);
                assertThat(answer.get().version()).isEqualTo(HttpClient.Version.HTTP_2);
            }
            assertThat(server.connections).hasValue(1);
            assertThat(server.requests).hasValue(50);
        }
    }

    @Test
    void waitsForAFreeStream() throws Exception {
        try (StreamLimitedServer server = new StreamLimitedServer(5)) {
            for (Future<HttpResponse<byte[]>> answer
                    : sendTogether(new ProviderHttp(TestTls.client(), Duration.ofSeconds(5)), server, 50)) {
                assertThat(answer.get().statusCode()).isEqualTo(200);
            }
            assertThat(server.requests).as("no request is sent twice").hasValue(50);
            assertThat(server.mostOpen).hasValueLessThanOrEqualTo(5);
            assertThat(server.connections).hasValue(1);
        }
    }

    @Test
    void aRequestThatNeverGotAStreamMayBeRepeated() throws Exception {
        try (StreamLimitedServer server = new StreamLimitedServer(1)) {
            HttpClient client = TestTls.client();
            ProviderHttp patient = new ProviderHttp(client, Duration.ofSeconds(5));
            ProviderHttp http = new ProviderHttp(client, Duration.ofMillis(500));
            http.send(request(server, 0));
            Future<HttpResponse<byte[]>> slow = executor.submit(() -> patient.send(request(server, 2_000)));
            while (server.requests.get() < 2) {
                Thread.sleep(10);
            }

            IOException refused = catchThrowableOfType(IOException.class, () -> http.send(request(server, 0)));

            assertThat(Attempts.failure(refused).retryable()).isTrue();
            assertThat(server.requests).as("it did not reach the server").hasValue(2);
            assertThat(slow.get().statusCode()).isEqualTo(200);
        }
    }
}
