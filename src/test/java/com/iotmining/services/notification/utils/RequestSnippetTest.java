package com.iotmining.services.notification.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class RequestSnippetTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static String snippet(String body) throws Exception {
        JsonNode node = JSON.readTree(body);
        String text = RequestSnippet.of(node);
        assertThat(node.toString()).as("the request itself stays as it is").isEqualTo(JSON.readTree(body).toString());
        return text;
    }

    @Test
    void hidesAddressesNumbersAndTextsOfEveryChannel() throws Exception {
        String text = snippet("""
                {"type":"EMAIL","userId":"u-1","payload":{"to":"person@example.com","cc":"a@example.com",
                 "bcc":"b@example.com","subject":"Your code","body":"482913","isHtml":false}}""");
        assertThat(text).doesNotContain("example.com", "Your code", "482913")
                .contains("\"type\":\"EMAIL\"", "\"to\":\"***\"", "\"body\":\"***\"", "\"isHtml\":false");

        assertThat(snippet("""
                {"type":"SMS","payload":{"phoneNumber":"+91 98765 43210","content":"Code 482913"}}"""))
                .doesNotContain("98765", "482913");
        assertThat(snippet("""
                {"type":"TELEGRAM","payload":{"chatId":"123456789","message":"Gate 2 is open","markdown":true}}"""))
                .doesNotContain("123456789", "Gate 2");
        assertThat(snippet("""
                {"type":"PUSH","payload":{"title":"Gate 2","message":"Door open","deviceToken":"abcdef0123456789xyz"}}""")) // gitleaks:allow
                .doesNotContain("Gate 2", "Door open", "abcdef0123456789")
                .contains("\"deviceToken\":\"***789xyz\"");
    }

    @ParameterizedTest
    @ValueSource(strings = {"phone_number", "Phone-Number", "EMAIL", "e_mail", "Mobile", "chat_id", "TEXT"})
    void namesAreComparedWithoutCaseOrSeparators(String name) throws Exception {
        assertThat(snippet("{\"" + name + "\":\"private value\"}")).doesNotContain("private value");
    }

    @Test
    void looksIntoNestedObjectsAndArrays() throws Exception {
        assertThat(snippet("""
                {"batch":[{"payload":{"to":"one@example.com"}},{"payload":{"email":["two@example.com"]}}],
                 "meta":{"recipient":{"phone":"+1 555 0100"}}}"""))
                .doesNotContain("example.com", "555");
    }

    @Test
    void leavesEmptyValuesAndOtherFieldsAlone() throws Exception {
        assertThat(snippet("{\"to\":null,\"priority\":\"HIGH\",\"retryCount\":2}"))
                .isEqualTo("{\"to\":null,\"priority\":\"HIGH\",\"retryCount\":2}");
    }

    @Test
    void isCutAfter200Characters() throws Exception {
        assertThat(snippet("{\"note\":\"" + "x".repeat(500) + "\"}")).hasSize(200);
    }
}
