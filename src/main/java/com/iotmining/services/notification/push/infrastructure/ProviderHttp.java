package com.iotmining.services.notification.push.infrastructure;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * HTTP/2 to the push services.
 *
 * <p>A new connection carries one request first: APNs allows a single stream until it has accepted a provider
 * token, and parallel first requests would each open a connection of their own.
 */
public class ProviderHttp {

    /** Google asks for at least 10 s; Apple names no figure. */
    private static final Duration ANSWER_TIMEOUT = Duration.ofSeconds(10);
    /** Shorter than the time after which the client closes an idle connection. */
    private static final long WARM = Duration.ofSeconds(25).toNanos();
    private static final Duration STREAM_LIMIT_WAIT = Duration.ofMillis(50);
    private static final int HTTP_FORBIDDEN = 403;

    private static final class Origin {
        private final ReentrantLock first = new ReentrantLock(true);
        private volatile long usedAt;
        private volatile boolean used;

        private boolean isWarm() {
            return used && System.nanoTime() - usedAt < WARM;
        }

        private void markUsed() {
            usedAt = System.nanoTime();
            used = true;
        }
    }

    private final HttpClient http;
    private final Duration answerTimeout;
    private final Map<String, Origin> origins = new ConcurrentHashMap<>();

    public ProviderHttp(HttpClient http) {
        this(http, ANSWER_TIMEOUT);
    }

    ProviderHttp(HttpClient http, Duration answerTimeout) {
        this.http = http;
        this.answerTimeout = answerTimeout;
    }

    HttpResponse<byte[]> send(HttpRequest request) throws IOException, InterruptedException {
        Origin origin = origins.computeIfAbsent(request.uri().getScheme() + "://" + request.uri().getAuthority(),
                ignored -> new Origin());
        boolean alone = false;
        if (!origin.isWarm()) {
            // After this wait the request goes out anyway: a slow first request must not hold up all others.
            alone = origin.first.tryLock(answerTimeout.toMillis(), TimeUnit.MILLISECONDS);
            if (alone && origin.isWarm()) {
                origin.first.unlock();
                alone = false;
            }
        }
        try {
            HttpResponse<byte[]> response = sendWithinStreamLimit(request);
            if (response.statusCode() != HTTP_FORBIDDEN) {
                origin.markUsed();
            }
            return response;
        } finally {
            if (alone) {
                origin.first.unlock();
            }
        }
    }

    /** Waits for a free stream. A request that the stream limit holds back has not been sent. */
    private HttpResponse<byte[]> sendWithinStreamLimit(HttpRequest request) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + answerTimeout.toNanos();
        while (true) {
            try {
                return HttpCalls.send(http, request, answerTimeout);
            } catch (IOException e) {
                if (!HttpCalls.isStreamLimit(e) || System.nanoTime() >= deadline) {
                    throw e;
                }
                Thread.sleep(STREAM_LIMIT_WAIT);
            }
        }
    }
}
