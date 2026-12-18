package com.iotmining.services.notification.push.infrastructure;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.lifecycle.MqttClientDisconnectedContext;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.Mqtt5ClientBuilder;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import com.iotmining.services.notification.push.PushProperties;
import com.iotmining.services.notification.push.application.PushRouter;
import com.iotmining.services.notification.push.domain.EventKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Receives the camera events from the broker.
 *
 * <p>The session outlives a short restart, so tamper events (QoS 1) wait at the broker. They are acknowledged by hand
 * once every phone has a final result or a scheduled retry; a retry never holds the acknowledgement. All other kinds
 * use QoS 0 and are not queued.
 */
public class CameraEventSubscriber {

    private static final Logger log = LoggerFactory.getLogger(CameraEventSubscriber.class);
    private static final String SHARE = "$share/notification-push/";
    private static final long SESSION_EXPIRY_SECONDS = 900;
    private static final int RECEIVE_MAXIMUM = 64;
    private static final int MAX_PACKET_BYTES = 64 * 1024;
    private static final int PLAIN_PORT = 1883;
    private static final int TLS_PORT = 8883;

    private final PushProperties.Mqtt settings;
    private final PushRouter router;

    private Mqtt5AsyncClient client;
    private ExecutorService messages;
    private volatile boolean subscribed;

    public CameraEventSubscriber(PushProperties.Mqtt settings, PushRouter router) {
        this.settings = settings;
        this.router = router;
    }

    /** Starts to connect. The client keeps trying on its own until {@link #stop()}. */
    public synchronized void start() {
        if (client != null) {
            return;
        }
        URI uri = URI.create(settings.url());
        boolean tls = "ssl".equals(uri.getScheme()) || "mqtts".equals(uri.getScheme());
        Mqtt5ClientBuilder builder = MqttClient.builder().useMqttVersion5()
                .identifier(settings.clientId())
                .serverHost(uri.getHost())
                .serverPort(uri.getPort() > 0 ? uri.getPort() : tls ? TLS_PORT : PLAIN_PORT)
                .transportConfig()
                    .socketConnectTimeout(5, TimeUnit.SECONDS)
                    .mqttConnectTimeout(5, TimeUnit.SECONDS)
                    .applyTransportConfig()
                .automaticReconnect()
                    .initialDelay(1, TimeUnit.SECONDS)
                    .maxDelay(30, TimeUnit.SECONDS)
                    .applyAutomaticReconnect()
                .addConnectedListener(context -> subscribe())
                .addDisconnectedListener(this::disconnected);
        if (tls) {
            builder = builder.sslWithDefaultConfig();
        }
        if (!settings.username().isBlank()) {
            builder = builder.simpleAuth().username(settings.username())
                    .password(settings.password().getBytes(StandardCharsets.UTF_8)).applySimpleAuth();
        }
        messages = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("push-events").daemon().factory());
        client = builder.buildAsync();
        // Registered before the connection: the broker sends queued messages as soon as the session resumes.
        client.publishes(MqttGlobalPublishFilter.ALL, this::received, messages, true);
        client.connectWith()
                .cleanStart(false)
                .sessionExpiryInterval(SESSION_EXPIRY_SECONDS)
                .keepAlive(30)
                .restrictions().receiveMaximum(RECEIVE_MAXIMUM).maximumPacketSize(MAX_PACKET_BYTES).applyRestrictions()
                .send();
    }

    /** @return whether events are being received */
    public boolean isSubscribed() {
        return subscribed;
    }

    /** Subscribes again if the broker refused it at first. */
    public synchronized void ensureSubscribed() {
        if (!subscribed && client != null && client.getState().isConnected()) {
            subscribe();
        }
    }

    /** Disconnects and keeps the session at the broker. */
    public synchronized void stop() {
        if (client == null) {
            return;
        }
        try {
            client.disconnect().get(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.debug("MQTT disconnect: {}", e.getClass().getSimpleName());
        }
        messages.shutdownNow();
        client = null;
        subscribed = false;
    }

    static String filter(EventKind kind, String topicPrefix) {
        return SHARE + topicPrefix + "/+/+/camera/+/" + kind.topic();
    }

    private void subscribe() {
        Mqtt5AsyncClient current = client;
        var subscription = current.subscribeWith().addSubscription()
                .topicFilter(filter(EventKind.TAMPER, settings.topicPrefix())).qos(MqttQos.AT_LEAST_ONCE)
                .applySubscription();
        for (EventKind kind : EventKind.values()) {
            if (kind != EventKind.TAMPER) {
                subscription = subscription.addSubscription()
                        .topicFilter(filter(kind, settings.topicPrefix())).qos(MqttQos.AT_MOST_ONCE)
                        .applySubscription();
            }
        }
        subscription.send().whenComplete((ack, error) -> {
            if (error == null) {
                subscribed = true;
                log.info("Receiving camera events");
            } else {
                log.error("Subscription to camera events failed: {}", error.getClass().getSimpleName());
            }
        });
    }

    private void disconnected(MqttClientDisconnectedContext context) {
        subscribed = false;
        log.warn("Disconnected from the MQTT broker: {}", context.getCause().getClass().getSimpleName());
    }

    /** Must not throw: an exception would end the stream of messages. */
    private void received(Mqtt5Publish message) {
        try {
            router.accept(message.getTopic().toString(), message.getPayloadAsBytes(), () -> acknowledge(message));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            log.error("Camera message could not be handled: {}", e.getClass().getSimpleName());
            acknowledge(message);
        }
    }

    private static void acknowledge(Mqtt5Publish message) {
        try {
            message.acknowledge();
            log.debug("Camera message acknowledged (QoS {})", message.getQos().getCode());
        } catch (RuntimeException e) {
            log.debug("MQTT acknowledgement: {}", e.getClass().getSimpleName());
        }
    }
}
