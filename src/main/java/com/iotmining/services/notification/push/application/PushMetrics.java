package com.iotmining.services.notification.push.application;

import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.domain.Platform;
import com.iotmining.services.notification.push.domain.SendResult;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

/** Counters and timers of the push module. Labels never carry a tenant, user or device. */
public class PushMetrics {

    /** Why an event or an alert was not sent. */
    public enum Reason {
        MALFORMED, INACTIVE, STALE, GATE, CAP, UNREGISTERED, NO_RECIPIENT, PREFERENCE, QUIET_HOURS, DUPLICATE,
        LOOKUP_FAILED, STORAGE_FAILED, CLAIM_FAILED;

        String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** Why an attempt ended before it reached the provider: the phone no longer belongs to the same user and token. */
    public enum BindingDrop {
        /** The phone was removed, or registered again for another user, tenant or token. */
        UNREGISTERED,
        /** The registration could not be read. */
        STORAGE_FAILED;

        String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** Why a retry that the provider's answer allowed was not scheduled or not made. */
    public enum RetryDrop {
        /** As many retries as allowed were waiting already. */
        OVERFLOW,
        /** The module was stopping. */
        SHUTDOWN;

        String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private static final String KIND_UNKNOWN = "unknown";
    private static final String[] ATTEMPTS = {"first", "retry"};

    private static final Duration[] LATENCY_BUCKETS = {
            Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500), Duration.ofSeconds(1),
            Duration.ofMillis(1500), Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(15),
            Duration.ofSeconds(60)};

    private final MeterRegistry registry;
    private final Counter claimBypassed;
    private final Counter allowedIdSkipped;
    private final Map<Platform, AtomicLong> activeTokens = new EnumMap<>(Platform.class);

    public PushMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.claimBypassed = Counter.builder("push.claim.bypassed")
                .description("Alerts sent without a claim because Redis did not answer").register(registry);
        this.allowedIdSkipped = Counter.builder("push.allowed.id.skipped")
                .description("Entries of allowedIds that are not a UUID").register(registry);
        for (Platform platform : Platform.values()) {
            AtomicLong active = new AtomicLong();
            activeTokens.put(platform, active);
            Gauge.builder("push.tokens.active", active, AtomicLong::doubleValue)
                    .description("Registered installations").tag("platform", platform.value()).register(registry);
        }
        registerZeros();
    }

    /** Every series of the counters exists from the start, so that rates and alerts see their first increase. */
    private void registerZeros() {
        for (EventKind kind : EventKind.values()) {
            for (Platform platform : Platform.values()) {
                for (SendResult.Outcome outcome : SendResult.Outcome.values()) {
                    sentCounter(platform, kind, outcome);
                }
            }
            for (BindingDrop reason : BindingDrop.values()) {
                for (String attempt : ATTEMPTS) {
                    bindingDroppedCounter(kind, reason, attempt);
                }
            }
        }
        for (String kind : kindLabels()) {
            for (Reason reason : Reason.values()) {
                suppressedCounter(kind, reason);
            }
        }
        for (RetryDrop reason : RetryDrop.values()) {
            retryDroppedCounter(reason);
        }
    }

    private static String[] kindLabels() {
        EventKind[] kinds = EventKind.values();
        String[] labels = new String[kinds.length + 1];
        for (int i = 0; i < kinds.length; i++) {
            labels[i] = kinds[i].topic();
        }
        labels[kinds.length] = KIND_UNKNOWN;
        return labels;
    }

    private Counter sentCounter(Platform platform, EventKind kind, SendResult.Outcome outcome) {
        return Counter.builder("push.sent").description("Final results of alerts, one per phone")
                .tags("platform", platform.value(), "kind", kind.topic(), "result", outcome.label())
                .register(registry);
    }

    private Counter suppressedCounter(String kind, Reason reason) {
        return Counter.builder("push.suppressed").description("Events and alerts that were not sent, by reason")
                .tags("kind", kind, "reason", reason.label()).register(registry);
    }

    private Counter bindingDroppedCounter(EventKind kind, BindingDrop reason, String attempt) {
        return Counter.builder("push.binding.dropped")
                .description("Attempts that ended because the phone was no longer registered as before")
                .tags("kind", kind.topic(), "reason", reason.label(), "attempt", attempt).register(registry);
    }

    private Counter retryDroppedCounter(RetryDrop reason) {
        return Counter.builder("push.retries.dropped").description("Retries that were not scheduled or not made")
                .tag("reason", reason.label()).register(registry);
    }

    /**
     * @param alertsInFlight  events between receipt and the end of their delivery (at most 64)
     * @param callsInFlight   calls to the providers that have not answered yet (at most 100)
     * @param retriesPending  retries waiting for their time (at most 1,000)
     */
    public void registerLoad(IntSupplier alertsInFlight, IntSupplier callsInFlight, IntSupplier retriesPending) {
        gauge("push.alerts.inflight", "Events being routed or delivered", alertsInFlight);
        gauge("push.provider.calls.inflight", "Calls to the push providers without an answer yet", callsInFlight);
        gauge("push.retries.pending", "Retries waiting for their time", retriesPending);
    }

    private void gauge(String name, String description, IntSupplier value) {
        Gauge.builder(name, value, IntSupplier::getAsInt).description(description).strongReference(true)
                .register(registry);
    }

    public void registerReady(BooleanSupplier ready) {
        Gauge.builder("push.ready", ready, supplier -> supplier.getAsBoolean() ? 1 : 0)
                .description("1 while the module receives events").strongReference(true).register(registry);
    }

    public void sent(Platform platform, EventKind kind, SendResult.Outcome outcome) {
        sentCounter(platform, kind, outcome).increment();
    }

    /** An attempt that ended before the provider because the phone is no longer registered as it was. */
    public void bindingDropped(EventKind kind, BindingDrop reason, boolean firstAttempt) {
        bindingDroppedCounter(kind, reason, firstAttempt ? ATTEMPTS[0] : ATTEMPTS[1]).increment();
    }

    /** A retry that was not scheduled or not made; the alert also counts as {@code failed} in {@code push.sent}. */
    public void retryDropped(RetryDrop reason) {
        retryDroppedCounter(reason).increment();
    }

    /** One more attempt for a phone whose provider did not take the alert before. */
    public void retried(Platform platform, EventKind kind) {
        registry.counter("push.retries", "platform", platform.value(), "kind", kind.topic()).increment();
    }

    /** @param latency from the receipt of the event to the provider's confirmation, first attempts only */
    public void latency(Platform platform, EventKind kind, Duration latency) {
        Timer.builder("push.latency").description("Event received to alert accepted by the provider")
                .serviceLevelObjectives(LATENCY_BUCKETS)
                .tags("platform", platform.value(), "kind", kind.topic())
                .register(registry).record(latency);
    }

    /** @param kind {@code null} if the message does not name one */
    public void suppressed(EventKind kind, Reason reason) {
        suppressedCounter(kind == null ? KIND_UNKNOWN : kind.topic(), reason).increment();
    }

    public void claimBypassed() {
        claimBypassed.increment();
    }

    public void allowedIdSkipped() {
        allowedIdSkipped.increment();
    }

    public void activeTokens(Map<Platform, Long> counts) {
        activeTokens.forEach((platform, active) -> active.set(counts.getOrDefault(platform, 0L)));
    }
}
