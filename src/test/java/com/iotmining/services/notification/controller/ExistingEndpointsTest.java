package com.iotmining.services.notification.controller;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The service as it runs by default, without push. */
class ExistingEndpointsTest extends ExistingEndpointsContract {

    @Test
    void theActuatorExposesHealthOnly() throws Exception {
        assertThat(get("/actuator").body()).contains("/actuator/health").doesNotContain("/actuator/info", "prometheus");
        assertThat(get("/actuator/info").statusCode()).isEqualTo(404);
        assertThat(get("/actuator/prometheus").statusCode()).isEqualTo(404);
    }
}
