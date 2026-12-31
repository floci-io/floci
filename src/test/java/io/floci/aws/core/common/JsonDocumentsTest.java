package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonDocumentsTest {

    @Test
    void anObjectIsOne() {
        assertTrue(JsonDocuments.isObject("{\"Version\": \"2012-10-17\", \"Statement\": []}"));
        assertTrue(JsonDocuments.isObject(" {} "));
    }

    @Test
    void textThatIsNotOneObjectIsNot() {
        assertFalse(JsonDocuments.isObject(null));
        assertFalse(JsonDocuments.isObject(" "));
        assertFalse(JsonDocuments.isObject("not-json"));
        assertFalse(JsonDocuments.isObject("[]"));
        assertFalse(JsonDocuments.isObject("\"text\""));
        assertFalse(JsonDocuments.isObject("{\"a\": 1"));
        assertFalse(JsonDocuments.isObject("{} {}"));
    }
}
