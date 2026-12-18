package com.iotmining.services.notification.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.iotmining.services.notification.push.domain.DeviceToken;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The start of a request body for the log. Device tokens show their last characters only; addresses, phone numbers
 * and message texts are replaced as a whole. Names are compared without case, {@code _} and {@code -}.
 */
public final class RequestSnippet {

    private static final int MAX_LENGTH = 200;
    private static final String MASK = "***";
    private static final String TOKEN = "devicetoken";
    private static final Set<String> HIDDEN = Set.of(
            // addresses and numbers
            "to", "cc", "bcc", "email", "phone", "phonenumber", "mobile", "chatid",
            // message texts
            "subject", "body", "content", "message", "text", "title");

    private RequestSnippet() {
    }

    public static String of(JsonNode body) {
        JsonNode copy = body.deepCopy();
        mask(copy);
        String text = copy.toString();
        return text.substring(0, Math.min(text.length(), MAX_LENGTH));
    }

    private static void mask(JsonNode node) {
        if (node instanceof ObjectNode object) {
            List<String> names = new ArrayList<>();
            object.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                String key = name.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
                JsonNode value = object.get(name);
                if (key.equals(TOKEN)) {
                    object.put(name, DeviceToken.mask(value.isValueNode() ? value.asText() : null));
                } else if (HIDDEN.contains(key) && !value.isNull()) {
                    object.put(name, MASK);
                } else {
                    mask(value);
                }
            }
        } else if (node instanceof ArrayNode array) {
            array.forEach(RequestSnippet::mask);
        }
    }
}
