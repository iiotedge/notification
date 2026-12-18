package com.iotmining.services.notification.push.api;

import com.iotmining.services.notification.push.ConditionalOnPush;
import com.iotmining.services.notification.push.application.Registration;
import com.iotmining.services.notification.push.application.RegistryService;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.InputStream;
import java.util.UUID;

/** The phones of the signed-in user. */
@RestController
@RequestMapping("/api/notifications/push")
@ConditionalOnPush
public class PushDeviceController {

    private final RegistryService registry;

    public PushDeviceController(RegistryService registry) {
        this.registry = registry;
    }

    /**
     * Registers a phone or refreshes it. The app calls this at every start and when its token changes.
     *
     * <p>Only a token that the app on this installation signed in with may register it ({@code did} equals the id).
     * When another user signs in on the same phone, the installation moves to that user.
     */
    @PutMapping("/devices/{installationId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void register(@PathVariable("installationId") String installationId, InputStream body,
                         @AuthenticationPrincipal PushUser user) {
        registry.requireStarted();
        UUID id = PushRequests.id("installationId", installationId);
        if (!user.isSessionOf(id)) {
            throw new ForbiddenRequestException(
                    "Only a sign-in of the app on this installation can register it.");
        }
        Registration registration = Registration.parse(PushRequests.json(body));
        registry.register(id, user.userId(), user.tenantId(), registration);
    }

    /** Removes a phone of the caller; any valid user token may do so. */
    @DeleteMapping("/devices/{installationId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unregister(@PathVariable("installationId") String installationId,
                           @AuthenticationPrincipal PushUser user) {
        registry.requireStarted();
        registry.unregister(user.userId(), PushRequests.id("installationId", installationId), null);
    }

    /** Sets the user's number of unread alerts to zero. */
    @PostMapping("/read-all")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void readAll(@AuthenticationPrincipal PushUser user) {
        registry.requireStarted();
        registry.markAllRead(user.userId());
    }
}
