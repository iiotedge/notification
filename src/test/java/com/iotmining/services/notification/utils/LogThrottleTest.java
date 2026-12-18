package com.iotmining.services.notification.utils;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class LogThrottleTest {

    private final AtomicLong now = new AtomicLong(1_000);
    private final LogThrottle throttle = new LogThrottle(Duration.ofSeconds(10), now::get);

    @Test
    void writesTheFirstMessageAndThenOnePerInterval() {
        assertThat(throttle.admit()).isZero();
        assertThat(throttle.admit()).isEqualTo(LogThrottle.HOLD);
        assertThat(throttle.admit()).isEqualTo(LogThrottle.HOLD);

        now.addAndGet(Duration.ofSeconds(10).toNanos() - 1);
        assertThat(throttle.admit()).isEqualTo(LogThrottle.HOLD);
        now.addAndGet(1);
        assertThat(throttle.admit()).as("the messages held back since the last one").isEqualTo(3);
        assertThat(throttle.admit()).isEqualTo(LogThrottle.HOLD);
    }

    @Test
    void writesOnlyOneOfManyMessagesAtTheSameTime() throws Exception {
        AtomicInteger written = new AtomicInteger();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 1_000; i++) {
                executor.execute(() -> {
                    if (throttle.admit() != LogThrottle.HOLD) {
                        written.incrementAndGet();
                    }
                });
            }
        }
        assertThat(written).hasValue(1);
    }
}
