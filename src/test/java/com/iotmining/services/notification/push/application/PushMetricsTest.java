package com.iotmining.services.notification.push.application;

import com.iotmining.services.notification.push.domain.EventKind;
import com.iotmining.services.notification.push.domain.Platform;
import com.iotmining.services.notification.push.domain.SendResult;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class PushMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final PushMetrics metrics = new PushMetrics(registry);

    private Collection<Counter> counters(String name) {
        return registry.find(name).counters();
    }

    private Set<String> values(Collection<? extends Meter> meters, String tag) {
        return meters.stream().map(meter -> meter.getId().getTag(tag)).collect(Collectors.toSet());
    }

    @Test
    void everySeriesOfTheCountersExistsFromTheStart() {
        int kinds = EventKind.values().length;
        assertThat(counters("push.sent"))
                .hasSize(Platform.values().length * kinds * SendResult.Outcome.values().length)
                .allSatisfy(counter -> assertThat(counter.count()).isZero());
        assertThat(counters("push.suppressed"))
                .hasSize((kinds + 1) * PushMetrics.Reason.values().length)
                .allSatisfy(counter -> assertThat(counter.count()).isZero());
        assertThat(values(counters("push.suppressed"), "kind")).contains("unknown", "tamper_event");
        assertThat(counters("push.binding.dropped")).hasSize(kinds * 2 * 2)
                .allSatisfy(counter -> assertThat(counter.count()).isZero());
        assertThat(values(counters("push.binding.dropped"), "reason")).containsOnly("unregistered", "storage_failed");
        assertThat(values(counters("push.binding.dropped"), "attempt")).containsOnly("first", "retry");
        assertThat(values(counters("push.retries.dropped"), "reason")).containsOnly("overflow", "shutdown");
    }

    @Test
    void countsIntoTheSeriesThatExistAlready() {
        int before = registry.getMeters().size();

        metrics.sent(Platform.IOS, EventKind.TAMPER, SendResult.Outcome.SENT);
        metrics.suppressed(null, PushMetrics.Reason.MALFORMED);
        metrics.bindingDropped(EventKind.AI, PushMetrics.BindingDrop.UNREGISTERED, false);
        metrics.retryDropped(PushMetrics.RetryDrop.OVERFLOW);

        assertThat(registry.getMeters()).hasSize(before);
        assertThat(registry.get("push.sent").tags("platform", "ios", "kind", "tamper_event", "result", "sent")
                .counter().count()).isEqualTo(1);
        assertThat(registry.get("push.suppressed").tags("kind", "unknown", "reason", "malformed")
                .counter().count()).isEqualTo(1);
        assertThat(registry.get("push.binding.dropped").tags("kind", "ai_event", "reason", "unregistered",
                "attempt", "retry").counter().count()).isEqualTo(1);
        assertThat(registry.get("push.retries.dropped").tag("reason", "overflow").counter().count()).isEqualTo(1);
    }

    @Test
    void theLoadGaugesReadTheirSourcesWhenAsked() {
        AtomicInteger alerts = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger retries = new AtomicInteger();
        metrics.registerLoad(alerts::get, calls::get, retries::get);
        System.gc();

        alerts.set(64);
        calls.set(100);
        retries.set(1_000);

        assertThat(registry.get("push.alerts.inflight").gauge().value()).isEqualTo(64);
        assertThat(registry.get("push.provider.calls.inflight").gauge().value()).isEqualTo(100);
        assertThat(registry.get("push.retries.pending").gauge().value()).isEqualTo(1_000);
    }
}
