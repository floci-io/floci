package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static io.floci.aws.services.dms.migration.MappingRules.rules;
import static io.floci.aws.services.dms.migration.MappingRules.selection;
import static io.floci.aws.services.dms.migration.MappingRules.selectionOfType;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TableMappingsTest {

    @Test
    void includeWithPercentSelectsEveryTableOfTheSchema() {
        TableMappings mappings = TableMappings.parse(rules(selection("1", "include", "app", "%")));

        assertTrue(mappings.selects("app", "orders", false));
        assertTrue(mappings.selects("app", "order_items", false));
        assertFalse(mappings.selects("audit", "orders", false));
    }

    @Test
    void onlyTablesNarrowsTheSelectionToTheNamedTablesItStillSelects() {
        TableMappings mappings = TableMappings.parse(rules(selection("1", "include", "app", "%")))
                .onlyTables(Set.of(new TableName("app", "orders"), new TableName("audit", "events")));

        assertTrue(mappings.selects("app", "orders", false));
        assertFalse(mappings.selects("app", "customers", false));
        assertFalse(mappings.selects("audit", "events", false));
    }

    @Test
    void underscoreMatchesExactlyOneCharacter() {
        TableMappings mappings = TableMappings.parse(rules(selection("1", "include", "app", "t_")));

        assertTrue(mappings.selects("app", "t1", false));
        assertFalse(mappings.selects("app", "t", false));
        assertFalse(mappings.selects("app", "t12", false));
    }

    @Test
    void wildcardsMatchAnyRunOrOneCharacterAnywhereInTheName() {
        assertTrue(TableMappings.wildcardMatches("%", ""));
        assertTrue(TableMappings.wildcardMatches("o%s", "orders"));
        assertTrue(TableMappings.wildcardMatches("%der%", "orders"));
        assertTrue(TableMappings.wildcardMatches("_r%_", "orders"));
        assertTrue(TableMappings.wildcardMatches("%%s", "orders"));
        assertFalse(TableMappings.wildcardMatches("o%x", "orders"));
        assertFalse(TableMappings.wildcardMatches("_", ""));
        assertFalse(TableMappings.wildcardMatches("orders_", "orders"));
    }

    @Test
    void manyPercentsMatchALongNameWithoutBacktrackingBlowup() {
        String pattern = "%a".repeat(30) + "b";
        String name = "a".repeat(5_000);

        long started = System.nanoTime();
        assertFalse(TableMappings.wildcardMatches(pattern, name));
        assertTrue(System.nanoTime() - started < 2_000_000_000L);
    }

    @Test
    void namesCompareCaseSensitively() {
        TableMappings mappings = TableMappings.parse(rules(selection("1", "include", "App", "Orders")));

        assertTrue(mappings.selects("App", "Orders", false));
        assertFalse(mappings.selects("app", "orders", false));
    }

    @Test
    void excludeWinsOverIncludeWhateverTheOrder() {
        TableMappings mappings = TableMappings.parse(rules(
                selection("1", "exclude", "app", "tmp%"),
                selection("2", "include", "app", "%")));

        assertTrue(mappings.selects("app", "orders", false));
        assertFalse(mappings.selects("app", "tmp_orders", false));
    }

    @Test
    void explicitNamesOneTableAndReadsUnderscoreLiterally() {
        TableMappings mappings = TableMappings.parse(rules(selection("1", "explicit", "app", "order_items")));

        assertTrue(mappings.selects("app", "order_items", false));
        assertFalse(mappings.selects("app", "orderXitems", false));
    }

    @Test
    void explicitRuleWithPercentIsRejected() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TableMappings.parse(rules(selection("1", "explicit", "app", "%"))));

        assertThat(error.getMessage(), containsString("explicit"));
    }

    @Test
    void tableTypeDecidesWhetherViewsAreSelected() {
        TableMappings tablesOnly = TableMappings.parse(rules(selection("1", "include", "app", "%")));
        TableMappings views = TableMappings.parse(rules(selectionOfType("1", "include", "app", "%", "view")));
        TableMappings all = TableMappings.parse(rules(selectionOfType("1", "include", "app", "%", "all")));

        assertFalse(tablesOnly.selects("app", "v_orders", true));
        assertTrue(views.selects("app", "v_orders", true));
        assertFalse(views.selects("app", "orders", false));
        assertTrue(all.selects("app", "orders", false));
        assertTrue(all.selects("app", "v_orders", true));
    }

    @Test
    void loadOrderIsTheHighestAmongTheIncludingRules() {
        TableMappings mappings = TableMappings.parse(rules(
                "{\"rule-type\":\"selection\",\"rule-id\":\"1\",\"rule-name\":\"all\","
                        + "\"object-locator\":{\"schema-name\":\"app\",\"table-name\":\"%\"},"
                        + "\"rule-action\":\"include\",\"load-order\":1}",
                "{\"rule-type\":\"selection\",\"rule-id\":\"2\",\"rule-name\":\"orders\","
                        + "\"object-locator\":{\"schema-name\":\"app\",\"table-name\":\"orders\"},"
                        + "\"rule-action\":\"include\",\"load-order\":\"5\"}"));

        assertEquals(5, mappings.loadOrder("app", "orders", false));
        assertEquals(1, mappings.loadOrder("app", "customers", false));
    }

    @Test
    void rulesOfOtherTypesAreKeptAsSent() {
        TableMappings mappings = TableMappings.parse(rules(selection("1", "include", "app", "%"),
                "{\"rule-type\":\"transformation\",\"rule-id\":\"2\",\"rule-name\":\"lower\","
                        + "\"rule-target\":\"table\",\"object-locator\":{\"schema-name\":\"app\","
                        + "\"table-name\":\"%\"},\"rule-action\":\"convert-lowercase\"}"));

        assertEquals(1, mappings.selectionRules().size());
        assertEquals(1, mappings.otherRules().size());
        assertEquals("convert-lowercase", mappings.otherRules().getFirst().path("rule-action").asString());
    }

    @Test
    void mappingsWithoutSelectionRuleAreRejected() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TableMappings.parse("{\"rules\":[]}"));

        assertThat(error.getMessage(), containsString("at least one selection rule"));
    }

    @Test
    void unknownRuleActionIsRejected() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TableMappings.parse(rules(selection("1", "select", "app", "%"))));

        assertThat(error.getMessage(), containsString("include, exclude or explicit"));
    }

    @Test
    void missingLocatorAndMalformedDocumentsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> TableMappings.parse("not json"));
        assertThrows(IllegalArgumentException.class, () -> TableMappings.parse("{}"));
        assertThrows(IllegalArgumentException.class, () -> TableMappings.parse(rules(
                "{\"rule-type\":\"selection\",\"rule-id\":\"1\",\"rule-name\":\"1\",\"rule-action\":\"include\"}")));
        assertThrows(IllegalArgumentException.class, () -> TableMappings.parse(rules(
                "{\"rule-type\":\"selection\",\"rule-id\":\"1\",\"rule-name\":\"1\",\"rule-action\":\"include\","
                        + "\"object-locator\":{\"schema-name\":\"app\",\"table-name\":\"%\"},"
                        + "\"load-order\":\"soon\"}")));
    }
}
