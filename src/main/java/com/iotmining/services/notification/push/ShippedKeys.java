package com.iotmining.services.notification.push;

import com.iotmining.services.notification.utils.ShippedKey;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Signing keys that are part of the service itself: the one written in the bundled {@code application-dev.yml}. Anyone
 * with the code has it, so real sends do not start with it.
 */
final class ShippedKeys {

    private static final String DEV_PROFILE = "application-dev.yml";
    private static final String PROPERTY = "jwt.secret";

    private ShippedKeys() {
    }

    static boolean contains(String secret) {
        for (String written : devProfileKeys()) {
            if (ShippedKey.sameKey(secret, written)) {
                return true;
            }
        }
        return false;
    }

    /** The values of {@code jwt.secret} in the bundled development profile; a placeholder counts by its default. */
    private static List<String> devProfileKeys() {
        ClassPathResource file = new ClassPathResource(DEV_PROFILE);
        List<String> keys = new ArrayList<>();
        if (!file.exists()) {
            return keys;
        }
        try {
            for (PropertySource<?> source : new YamlPropertySourceLoader().load(DEV_PROFILE, file)) {
                Object value = source.getProperty(PROPERTY);
                if (value != null) {
                    keys.add(withoutPlaceholder(value.toString()));
                }
            }
        } catch (IOException | RuntimeException e) {
            return keys;
        }
        return keys;
    }

    private static String withoutPlaceholder(String value) {
        String text = value.trim();
        if (text.startsWith("${") && text.endsWith("}")) {
            int colon = text.indexOf(':');
            return colon < 0 ? "" : text.substring(colon + 1, text.length() - 1);
        }
        return text;
    }
}
