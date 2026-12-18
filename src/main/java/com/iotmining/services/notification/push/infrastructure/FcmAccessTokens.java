package com.iotmining.services.notification.push.infrastructure;

import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.auth.oauth2.ServiceAccountCredentials;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

/** OAuth access tokens of the service account. The library caches them and renews them before they expire. */
class FcmAccessTokens {

    private static final String SCOPE = "https://www.googleapis.com/auth/firebase.messaging";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final GoogleCredentials credentials;
    private final String projectId;
    private final Executor executor;
    private final ReentrantLock renewal = new ReentrantLock();

    FcmAccessTokens(byte[] serviceAccount, Executor executor) throws IOException {
        ServiceAccountCredentials account =
                ServiceAccountCredentials.fromStream(new ByteArrayInputStream(serviceAccount));
        this.projectId = account.getProjectId();
        this.credentials = account.createScoped(List.of(SCOPE));
        this.executor = executor;
    }

    String projectId() {
        return projectId;
    }

    String current() throws IOException, InterruptedException {
        return withinTimeout(() -> {
            credentials.refreshIfExpired();
            return credentials.getAccessToken();
        });
    }

    /** Fetches a new token unless another thread has already replaced the refused one. */
    String renew(String refused) throws IOException, InterruptedException {
        return withinTimeout(() -> {
            renewal.lock();
            try {
                if (refused.equals(credentials.getAccessToken().getTokenValue())) {
                    credentials.refresh();
                }
                return credentials.getAccessToken();
            } finally {
                renewal.unlock();
            }
        });
    }

    private interface TokenCall {
        AccessToken get() throws IOException;
    }

    private String withinTimeout(TokenCall call) throws IOException, InterruptedException {
        CompletableFuture<AccessToken> result = new CompletableFuture<>();
        executor.execute(() -> {
            try {
                result.complete(call.get());
            } catch (IOException | RuntimeException e) {
                result.completeExceptionally(e);
            }
        });
        try {
            return result.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).getTokenValue();
        } catch (ExecutionException e) {
            throw new IOException("no access token", e.getCause());
        } catch (TimeoutException e) {
            throw new IOException("no access token in time");
        }
    }
}
