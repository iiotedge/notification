package com.iotmining.services.notification.push.infrastructure;

import com.iotmining.services.notification.push.application.PushProvider;
import com.iotmining.services.notification.push.domain.Installation;
import com.iotmining.services.notification.push.domain.PushMessage;
import com.iotmining.services.notification.push.domain.SendResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.OptionalInt;

/** Writes an alert to the log instead of sending it. */
public class DryRunClient implements PushProvider {

    private static final Logger log = LoggerFactory.getLogger(DryRunClient.class);

    @Override
    public SendResult send(Installation installation, PushMessage message, OptionalInt badge) {
        log.info("dry_run platform={} token={} title=\"{}\" body=\"{}\" badge={} data={}",
                installation.platform().value(), installation.token(), message.title(),
                message.body(installation.timezone()), badge.isPresent() ? badge.getAsInt() : "none", message.data());
        return SendResult.dryRun();
    }
}
