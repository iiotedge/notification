package com.iotmining.services.notification.push.api;

import com.iotmining.services.notification.push.ConditionalOnPush;
import com.iotmining.services.notification.push.application.PreferencesCodec;
import com.iotmining.services.notification.push.application.PushJson;
import com.iotmining.services.notification.push.application.RegistryService;
import com.iotmining.services.notification.push.domain.PushPreferences;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.InputStream;

/** The push preferences of the signed-in user. */
@RestController
@RequestMapping("/api/notifications/push/preferences")
@ConditionalOnPush
public class PushPreferenceController {

    private final RegistryService registry;

    public PushPreferenceController(RegistryService registry) {
        this.registry = registry;
    }

    @GetMapping
    public ResponseEntity<byte[]> read(@AuthenticationPrincipal PushUser user) {
        registry.requireStarted();
        return document(registry.preferences(user.userId()));
    }

    /** Replaces the whole document. */
    @PutMapping
    public ResponseEntity<byte[]> replace(InputStream body, @AuthenticationPrincipal PushUser user) {
        registry.requireStarted();
        PushPreferences preferences = PreferencesCodec.parse(PushRequests.json(body));
        registry.savePreferences(user.userId(), user.tenantId(), preferences);
        return document(preferences);
    }

    private static ResponseEntity<byte[]> document(PushPreferences preferences) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                .body(PushJson.bytes(PreferencesCodec.write(preferences)));
    }
}
