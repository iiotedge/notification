package com.iotmining.services.notification.push.infrastructure;

import com.iotmining.services.notification.push.PushProperties;
import com.iotmining.services.notification.push.application.PushJson;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * Asks media-ingestion for a recent image of a camera. An alert never waits long for it and never needs it. Phones fetch
 * the image themselves, so only an {@code https} address on the configured media host is passed on.
 */
public class SnapshotUrlClient {

    private static final Duration TIMEOUT = Duration.ofMillis(150);
    private static final int MAX_URL_LENGTH = 2_000;
    private static final int HTTPS_PORT = 443;

    private final PushProperties.Media settings;
    private final HttpClient http;

    public SnapshotUrlClient(PushProperties.Media settings, HttpClient http) {
        this.settings = settings;
        this.http = http;
    }

    public Optional<String> find(UUID deviceId) throws InterruptedException {
        if (settings.url().isBlank() || settings.snapshotHost().isBlank()) {
            return Optional.empty();
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(CameraDirectory.trimSlash(settings.url())
                            + "/internal/cameras/" + deviceId + "/snapshot-url?maxAgeSec=60&ttlSec=600"))
                    .header("X-Service-Token", settings.token()).GET().build();
            HttpResponse<byte[]> response = HttpCalls.send(http, request, TIMEOUT);
            if (response.statusCode() != 200) {
                return Optional.empty();
            }
            return PushJson.read(response.body()).map(body -> body.path("url").asText(null))
                    .filter(url -> url.length() <= MAX_URL_LENGTH && isOnMediaHost(url));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /** {@code https}, no user part, and exactly the configured host, with its port if one is configured. */
    private boolean isOnMediaHost(String url) {
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            return false;
        }
        if (!"https".equals(uri.getScheme()) || uri.getRawUserInfo() != null || uri.getHost() == null) {
            return false;
        }
        String host = settings.snapshotHost();
        int colon = host.indexOf(':');
        String name = colon < 0 ? host : host.substring(0, colon);
        int port = colon < 0 ? HTTPS_PORT : Integer.parseInt(host.substring(colon + 1));
        int actual = uri.getPort() < 0 ? HTTPS_PORT : uri.getPort();
        return name.equalsIgnoreCase(uri.getHost()) && port == actual;
    }
}
