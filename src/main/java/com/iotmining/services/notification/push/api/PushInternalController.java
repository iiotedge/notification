package com.iotmining.services.notification.push.api;

import com.iotmining.services.notification.push.ConditionalOnPush;
import com.iotmining.services.notification.push.application.RegistryService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Removes phones for other services, for example when a session ends. With {@code registeredBefore} (epoch
 * milliseconds), only phones last registered before that instant are removed, so a phone that signed in again
 * meanwhile keeps its registration.
 */
@RestController
@RequestMapping("/api/notifications/internal/push/users/{userId}/installations")
@ConditionalOnPush
public class PushInternalController {

    private static final String REGISTERED_BEFORE = "registeredBefore";

    private final RegistryService registry;

    public PushInternalController(RegistryService registry) {
        this.registry = registry;
    }

    @DeleteMapping("/{installationId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(@PathVariable("userId") String userId, @PathVariable("installationId") String installationId,
                       @RequestParam(name = REGISTERED_BEFORE, required = false) String registeredBefore) {
        registry.requireStarted();
        registry.unregister(PushRequests.id("userId", userId), PushRequests.id("installationId", installationId),
                PushRequests.epochMillis(REGISTERED_BEFORE, registeredBefore));
    }

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeAll(@PathVariable("userId") String userId,
                          @RequestParam(name = REGISTERED_BEFORE, required = false) String registeredBefore) {
        registry.requireStarted();
        registry.unregisterAll(PushRequests.id("userId", userId),
                PushRequests.epochMillis(REGISTERED_BEFORE, registeredBefore));
    }
}
