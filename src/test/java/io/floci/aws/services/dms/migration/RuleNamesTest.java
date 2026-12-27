package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RuleNamesTest {

    @Test
    void wildcardsMatchAnyRunOrOneCharacterAnywhereInTheName() {
        assertTrue(RuleNames.wildcardMatches("%", "", true));
        assertTrue(RuleNames.wildcardMatches("o%s", "orders", true));
        assertTrue(RuleNames.wildcardMatches("%der%", "orders", true));
        assertTrue(RuleNames.wildcardMatches("_r%_", "orders", true));
        assertTrue(RuleNames.wildcardMatches("%%s", "orders", true));
        assertFalse(RuleNames.wildcardMatches("o%x", "orders", true));
        assertFalse(RuleNames.wildcardMatches("_", "", true));
        assertFalse(RuleNames.wildcardMatches("orders_", "orders", true));
    }

    @Test
    void underscoreIsItselfWhenNotAWildcard() {
        assertTrue(RuleNames.wildcardMatches("order_items", "order_items", false));
        assertTrue(RuleNames.wildcardMatches("%_items", "order_items", false));
        assertFalse(RuleNames.wildcardMatches("t_", "t1", false));
        assertFalse(RuleNames.wildcardMatches("_r%", "orders", false));
        assertTrue(RuleNames.wildcardMatches("o%s", "orders", false));
    }

    @Test
    void manyPercentsMatchALongNameWithoutBacktrackingBlowup() {
        String pattern = "%a".repeat(30) + "b";
        String name = "a".repeat(5_000);

        long started = System.nanoTime();
        assertFalse(RuleNames.wildcardMatches(pattern, name, true));
        assertFalse(RuleNames.wildcardMatches(pattern, name, false));
        assertTrue(System.nanoTime() - started < 2_000_000_000L);
    }

    @Test
    void labelPrefersRuleNameThenRuleId() {
        assertEquals("\"keep\"", RuleNames.label(json("{\"rule-name\":\"keep\",\"rule-id\":\"7\"}")));
        assertEquals("\"7\"", RuleNames.label(json("{\"rule-name\":\" \",\"rule-id\":7}")));
        assertEquals("without a rule-name", RuleNames.label(json("{}")));
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }
}
