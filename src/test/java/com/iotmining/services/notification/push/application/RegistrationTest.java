package com.iotmining.services.notification.push.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.iotmining.services.notification.push.application.InvalidRequestException.Violation;
import com.iotmining.services.notification.push.domain.DeviceToken;
import com.iotmining.services.notification.push.domain.Platform;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistrationTest {

    private static final String IOS_TOKEN = "ABCDEF0123456789".repeat(4); // gitleaks:allow
    private static final String ANDROID_TOKEN = "dEv1ce-id_1:APA91b" + "x".repeat(120);

    private static JsonNode json(String text) {
        return PushJson.read(text.getBytes(StandardCharsets.UTF_8)).orElseThrow();
    }

    @Test
    void readsAnIphone() {
        assertThat(Registration.parse(json("""
                {"platform":"ios","token":"%s","environment":"dev","appVersion":"1.4.0","locale":"en-IN",
                 "timezone":"Asia/Kolkata","tenantId":"ignored","other":{"a":1}}""".formatted(IOS_TOKEN))))
                .isEqualTo(new Registration(Platform.IOS, true, new DeviceToken(IOS_TOKEN.toLowerCase()), "1.4.0",
                        "en-IN", "Asia/Kolkata"));
    }

    @Test
    void readsAnAndroidPhone() {
        assertThat(Registration.parse(json("""
                {"platform":"android","token":"%s","environment":"anything"}""".formatted(ANDROID_TOKEN))))
                .isEqualTo(new Registration(Platform.ANDROID, false, new DeviceToken(ANDROID_TOKEN), null, null, null));
    }

    @ParameterizedTest
    @CsvSource({"prod", "null"})
    void anIphoneIsInProductionUnlessItSaysOtherwise(String environment) {
        String value = "null".equals(environment) ? "null" : "\"" + environment + "\"";
        assertThat(Registration.parse(json("{\"platform\":\"ios\",\"token\":\"" + IOS_TOKEN + "\",\"environment\":"
                + value + "}")).sandbox()).isFalse();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "/platform    | \"platform\":\"web\",\"token\":\"x\"",
            "/platform    | \"token\":\"x\"",
            "/token       | \"platform\":\"ios\"",
            "/token       | \"platform\":\"ios\",\"token\":\"abc\"",
            "/token       | \"platform\":\"ios\",\"token\":\"zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz\"",
            "/token       | \"platform\":\"ios\",\"token\":\"\"",
            "/token       | \"platform\":\"ios\",\"token\":\"ab cd\"",
            "/token       | \"platform\":\"android\",\"token\":\"\"",
            "/token       | \"platform\":\"android\",\"token\":\"two words\"",
            "/token       | \"platform\":\"android\",\"token\":\"tab\\there\"",
            "/token       | \"platform\":\"android\",\"token\":\"caf\u00e9\"",
            "/environment | \"platform\":\"ios\",\"token\":\"TOKEN\",\"environment\":\"staging\"",
            "/appVersion  | \"platform\":\"ios\",\"token\":\"TOKEN\",\"appVersion\":\"123456789012345678901234567890123\"",
            "/locale      | \"platform\":\"ios\",\"token\":\"TOKEN\",\"locale\":\"a\\nb\"",
            "/timezone    | \"platform\":\"ios\",\"token\":\"TOKEN\",\"timezone\":\"Mars/Base\""})
    void namesTheInvalidField(String pointer, String fields) {
        assertThatThrownBy(() -> Registration.parse(json("{" + fields.replace("TOKEN", IOS_TOKEN) + "}")))
                .isInstanceOfSatisfying(InvalidRequestException.class, e -> {
                    assertThat(e.malformed()).isFalse();
                    assertThat(e.violations()).extracting(Violation::pointer).containsExactly(pointer);
                });
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 8, 32, 64, 100, 200, 512})
    void anIphoneTokenIsAnyEvenNumberOfHexDigitsUpTo1024(int bytes) {
        String token = "aB".repeat(bytes);
        assertThat(Registration.parse(json("{\"platform\":\"ios\",\"token\":\"" + token + "\"}")).token().value())
                .isEqualTo(token.toLowerCase());
    }

    @ParameterizedTest
    @ValueSource(strings = {"a", "abc", "0g", "TOO_LONG"})
    void anIphoneTokenOfAnotherFormIsRefused(String token) {
        String value = token.equals("TOO_LONG") ? "ab".repeat(513) : token;
        assertThatThrownBy(() -> Registration.parse(json("{\"platform\":\"ios\",\"token\":\"" + value + "\"}")))
                .isInstanceOfSatisfying(InvalidRequestException.class, e -> assertThat(e.violations())
                        .singleElement().satisfies(violation -> assertThat(violation.pointer()).isEqualTo("/token")));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 22, 163, 4096})
    void anAndroidTokenIsOpaqueVisibleText(int length) {
        String token = "fid:APA91b-_/~!".repeat(300).substring(0, length);
        assertThat(Registration.parse(json("{\"platform\":\"android\",\"token\":\"" + token + "\"}")).token()
                .value()).isEqualTo(token);
    }

    @Test
    void anAndroidTokenOfMoreThan4096CharactersIsRefused() {
        String token = "x".repeat(4097);
        assertThatThrownBy(() -> Registration.parse(json("{\"platform\":\"android\",\"token\":\"" + token + "\"}")))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void reportsAllInvalidFieldsTogetherAndNeverTheirValues() {
        String token = "not a token ".repeat(5);
        assertThatThrownBy(() -> Registration.parse(json(
                "{\"platform\":\"ios\",\"token\":\"" + token + "\",\"timezone\":\"Nowhere\"}")))
                .isInstanceOfSatisfying(InvalidRequestException.class, e -> {
                    assertThat(e.violations()).extracting(Violation::pointer).containsExactly("/token", "/timezone");
                    assertThat(e.getMessage() + e.violations()).doesNotContain("not a token", "Nowhere");
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "\"text\"", "null", "{\"platform\":1}", "{\"platform\":\"ios\",\"token\":[\"x\"]}"})
    void refusesAnotherShape(String body) {
        assertThatThrownBy(() -> Registration.parse(json(body)))
                .isInstanceOfSatisfying(InvalidRequestException.class, e -> assertThat(e.malformed()).isTrue());
    }
}
