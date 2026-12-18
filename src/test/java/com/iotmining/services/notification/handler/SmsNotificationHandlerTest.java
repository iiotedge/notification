package com.iotmining.services.notification.handler;

import com.iotmining.common.base.notifications.dto.NotificationResponse;
import com.iotmining.common.base.notifications.dto.NotificationWrapper;
import com.iotmining.common.base.notifications.dto.payload.SmsPayload;
import com.iotmining.common.interfaces.notification.SmsProvider;
import com.iotmining.services.notification.push.support.LogCapture;
import com.iotmining.services.notification.ratelimiter.Bucket4jRateLimiterService;
import com.iotmining.services.notification.services.RateLimitMetricsService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class SmsNotificationHandlerTest {

    private final SmsProvider provider = mock(SmsProvider.class);
    private final SmsNotificationHandler handler = new SmsNotificationHandler(provider,
            mock(RateLimitMetricsService.class), mock(Bucket4jRateLimiterService.class));

    private static NotificationWrapper<SmsPayload> sms(String number, String content) {
        SmsPayload payload = new SmsPayload();
        payload.setPhoneNumber(number);
        payload.setContent(content);
        NotificationWrapper<SmsPayload> request = new NotificationWrapper<>();
        request.setUserId(UUID.randomUUID());
        request.setCorrelationId(UUID.randomUUID());
        request.setPayload(payload);
        return request;
    }

    private String logOf(NotificationWrapper<SmsPayload> request) {
        try (LogCapture log = new LogCapture()) {
            NotificationResponse response = handler.handle(request);
            assertThat(response.isDelivered()).isTrue();
            return log.text();
        }
    }

    @Test
    void theLogShowsTheLengthOfTheTextAndTheLastTwoDigitsOnly() {
        NotificationWrapper<SmsPayload> request = sms("+91 98765 43210", "Your login code is 482913");

        String text = logOf(request);

        verify(provider).send(request);
        assertThat(text).contains("To: ***10, Content: 25 characters")
                .doesNotContain("482913", "login code", "98765", "43210", "3210");
    }

    @ParameterizedTest
    @CsvSource(value = {"'', ''", "12345, ''", "NULL, ''", "+1 (555) 010-0199, 99"}, nullValues = "NULL")
    void aShortOrMissingNumberShowsNoDigits(String number, String shown) {
        String text = logOf(sms(number, null));
        assertThat(text).contains("To: ***" + shown + ", Content: 0 characters");
        if (number != null && number.length() > 2) {
            assertThat(text).doesNotContain(number);
        }
    }
}
