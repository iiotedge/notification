package com.iotmining.services.notification.push.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.iotmining.services.notification.push.application.InvalidRequestException.Violation;

import java.util.ArrayList;
import java.util.List;

/** Reads typed fields of a JSON object and collects what is wrong with their values. */
final class RequestFields {

    private final JsonNode node;
    private final String path;
    private final List<Violation> violations;

    private RequestFields(JsonNode node, String path, List<Violation> violations) {
        this.node = node;
        this.path = path;
        this.violations = violations;
    }

    static RequestFields of(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw InvalidRequestException.malformed("The body must be a JSON object.");
        }
        return new RequestFields(node, "", new ArrayList<>());
    }

    /** @return the nested object, or {@code null} if it is absent */
    RequestFields object(String name) {
        JsonNode value = value(name);
        if (value == null) {
            return null;
        }
        if (!value.isObject()) {
            throw wrongType(name, "an object");
        }
        return new RequestFields(value, path + "/" + name, violations);
    }

    String text(String name) {
        JsonNode value = value(name);
        if (value != null && !value.isTextual()) {
            throw wrongType(name, "a string");
        }
        return value == null ? null : value.textValue();
    }

    Boolean bool(String name) {
        JsonNode value = value(name);
        if (value != null && !value.isBoolean()) {
            throw wrongType(name, "a boolean");
        }
        return value == null ? null : value.booleanValue();
    }

    JsonNode node() {
        return node;
    }

    void reject(String name, String detail) {
        violations.add(new Violation(name.isEmpty() ? path : path + "/" + name, detail));
    }

    void throwIfInvalid() {
        if (!violations.isEmpty()) {
            throw InvalidRequestException.invalid(violations);
        }
    }

    private JsonNode value(String name) {
        JsonNode value = node.get(name);
        return value == null || value.isNull() ? null : value;
    }

    private InvalidRequestException wrongType(String name, String expected) {
        return InvalidRequestException.malformed(path + "/" + name + " must be " + expected + ".");
    }
}
