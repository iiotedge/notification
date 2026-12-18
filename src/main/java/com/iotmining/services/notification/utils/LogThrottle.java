package com.iotmining.services.notification.utils;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** Lets a repeated log message through at most once per interval, and counts the ones it held back. */
public final class LogThrottle {

    /** Returned by {@link #admit()} for a message that is not to be written. */
    public static final long HOLD = -1;

    private final long intervalNanos;
    private final LongSupplier clock;
    private final AtomicLong due;
    private final AtomicLong held = new AtomicLong();

    public LogThrottle(Duration interval) {
        this(interval, System::nanoTime);
    }

    /** @param clock nanoseconds, as {@link System#nanoTime()} */
    public LogThrottle(Duration interval, LongSupplier clock) {
        this.intervalNanos = interval.toNanos();
        this.clock = clock;
        this.due = new AtomicLong(clock.getAsLong());
    }

    /**
     * @return {@link #HOLD} if the message is not to be written; otherwise the number of messages held back since the
     * last one that was written
     */
    public long admit() {
        long now = clock.getAsLong();
        long next = due.get();
        if (now - next >= 0 && due.compareAndSet(next, now + intervalNanos)) {
            return held.getAndSet(0);
        }
        held.incrementAndGet();
        return HOLD;
    }
}
