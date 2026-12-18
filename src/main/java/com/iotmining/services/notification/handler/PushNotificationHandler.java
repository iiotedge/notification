package com.iotmining.services.notification.handler;


import com.iotmining.common.base.notifications.dto.NotificationWrapper;
import com.iotmining.common.base.notifications.dto.payload.PushPayload;
import com.iotmining.common.base.notifications.enums.NotificationType;
import com.iotmining.common.base.notifications.dto.NotificationResponse;
import com.iotmining.services.notification.push.domain.DeviceToken;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Slf4j
@Component
public class PushNotificationHandler implements NotificationHandler<PushPayload> {

    @Override
    public NotificationType getType() {
        return NotificationType.PUSH;
    }

    @Override
    public NotificationResponse handle(NotificationWrapper<PushPayload> request) {
        UUID userId = request.getUserId();
        PushPayload payload = request.getPayload();

        if (userId == null) throw new IllegalArgumentException("userId is required for Push");

        // Push goes to registered phones only (package push); this endpoint cannot deliver it.
        log.info("[PUSH] Not sent: userId={} token={}", userId, DeviceToken.mask(payload.getDeviceToken()));

        NotificationResponse res = new NotificationResponse();
        res.setDelivered(false);
        res.setChannel("PUSH");
        return res;
    }

    @Override
    public Class<PushPayload> payloadType() {
        return PushPayload.class;
    }
}
