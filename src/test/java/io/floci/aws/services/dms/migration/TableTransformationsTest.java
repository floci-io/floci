package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsDataType.Name;
import io.floci.aws.services.dms.migration.TableTransformations.TargetColumn;
import io.floci.aws.services.dms.migration.TableTransformations.TargetTable;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.dms.migration.MappingRules.include;
import static io.floci.aws.services.dms.migration.MappingRules.rules;
import static io.floci.aws.services.dms.migration.MappingRules.transformation;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TableTransformationsTest {

    private static final List<TargetColumn> ACTOR_COLUMNS = List.of(
            TargetColumn.of("actor_id", DmsDataType.of(Name.INT4), false, 1),
            TargetColumn.of("first_name", DmsDataType.wstring(45), false, 0),
            TargetColumn.of("last_name", DmsDataType.wstring(45), false, 0),
            TargetColumn.of("col_a", DmsDataType.of(Name.INT2), true, 0),
            TargetColumn.of("col_b", DmsDataType.of(Name.INT2), true, 0));

    private static String locator(String schema, String table, String column) {
        StringBuilder locator = new StringBuilder("\"schema-name\":\"" + schema + "\"");
        if (table != null) {
            locator.append(",\"table-name\":\"").append(table).append('"');
        }
        if (column != null) {
            locator.append(",\"column-name\":\"").append(column).append('"');
        }
        return locator.toString();
    }

    private static TableTransformations transformations(String... rules) {
        String[] all = new String[rules.length + 1];
        all[0] = include("1", "%", "%", 0);
        System.arraycopy(rules, 0, all, 1, rules.length);
        return TableTransformations.from(TableMappings.parse(rules(all)));
    }

    private static TargetTable actor(TableTransformations transformations) {
        return transformations.apply("Test", "Actor", ACTOR_COLUMNS);
    }

    private static List<String> names(TargetTable table) {
        return table.columns().stream().map(TargetColumn::name).toList();
    }

    @Test
    void withoutRulesATableKeepsItsNamesAndColumns() {
        TableTransformations none = transformations();

        TargetTable table = actor(none);

        assertTrue(none.isEmpty());
        assertEquals("Test", table.schema());
        assertEquals("Actor", table.table());
        assertEquals(ACTOR_COLUMNS, table.columns());
    }

    @Test
    void schemaTableAndColumnRenamesFollowTheGuideExamples() {
        TargetTable table = actor(transformations(
                transformation("2", "schema", "rename", locator("Test", null, null), ",\"value\":\"Test1\""),
                transformation("3", "table", "rename", locator("Test", "Actor", null), ",\"value\":\"Actor1\""),
                transformation("4", "column", "rename", locator("Test", "Actor", "first_name"),
                        ",\"value\":\"fname\"")));

        assertEquals("Test1", table.schema());
        assertEquals("Actor1", table.table());
        assertEquals(List.of("actor_id", "fname", "last_name", "col_a", "col_b"), names(table));
        assertEquals("first_name", table.columns().get(1).sourceName());
    }

    @Test
    void caseAndPrefixAndSuffixActionsChangeTheMatchedNames() {
        assertEquals("actor", actor(transformations(transformation("2", "table", "convert-lowercase",
                locator("%", "%", null), ""))).table());
        assertEquals(List.of("ACTOR_ID", "FIRST_NAME", "LAST_NAME", "COL_A", "COL_B"),
                names(actor(transformations(transformation("2", "column", "convert-uppercase",
                        locator("%", "%", "%"), "")))));
        assertEquals("DMS_Actor", actor(transformations(transformation("2", "table", "add-prefix",
                locator("%", "%", null), ",\"value\":\"DMS_\""))).table());
        assertEquals("Actor_DMS", actor(transformations(transformation("2", "table", "add-suffix",
                locator("%", "%", null), ",\"value\":\"_DMS\""))).table());
        assertEquals(List.of("actor_id", "first_name", "last_name", "new_a", "new_b"),
                names(actor(transformations(transformation("2", "column", "replace-prefix",
                        locator("%", "%", "%"), ",\"old-value\":\"col_\",\"value\":\"new_\"")))));
        assertEquals(List.of("actor", "first_nm", "last_nm", "col_a", "col_b"),
                names(actor(transformations(transformation("2", "column", "remove-suffix",
                        locator("%", "%", "%_id"), ",\"value\":\"_id\""),
                        transformation("3", "column", "replace-suffix", locator("%", "%", "%_name"),
                                ",\"old-value\":\"_name\",\"value\":\"_nm\"")))));
    }

    @Test
    void removePrefixLeavesANameThatIsOnlyThePrefix() {
        assertEquals("Actor", TableTransformations.renamed("Actor", rule("remove-prefix", "Actor", null)));
        assertEquals("tor", TableTransformations.renamed("Actor", rule("remove-prefix", "Ac", null)));
        assertEquals("Actor", TableTransformations.renamed("Actor", rule("remove-suffix", "Actor", null)));
        assertEquals("Actor", TableTransformations.renamed("Actor", rule("replace-prefix", "X", "Z")));
    }

    @Test
    void namesAreMatchedCaseSensitivelyAndOnlyPercentIsAWildcard() {
        assertEquals("Actor", actor(transformations(transformation("2", "table", "rename",
                locator("Test", "actor", null), ",\"value\":\"x\""))).table());
        assertEquals("Actor", actor(transformations(transformation("2", "table", "rename",
                locator("Test", "A_tor", null), ",\"value\":\"x\""))).table());
        assertEquals("x", actor(transformations(transformation("2", "table", "rename",
                locator("T%", "A%r", null), ",\"value\":\"x\""))).table());
    }

    @Test
    void theRuleWithTheHigherRuleIdWinsForTheSameObject() {
        TargetTable table = actor(transformations(
                transformation("9", "table", "rename", locator("%", "%", null), ",\"value\":\"nine\""),
                transformation("3", "table", "rename", locator("%", "Actor", null), ",\"value\":\"three\""),
                transformation("5", "column", "rename", locator("%", "%", "col_a"), ",\"value\":\"five\""),
                transformation("4", "column", "convert-uppercase", locator("%", "%", "col_a"), "")));

        assertEquals("nine", table.table());
        assertEquals("five", table.columns().get(3).name());
    }

    @Test
    void aColumnTakesBothARenameAndATypeChange() {
        TargetTable table = actor(transformations(
                transformation("2", "column", "rename", locator("Test", "Actor", "col_a"), ",\"value\":\"amount\""),
                transformation("3", "column", "change-data-type", locator("Test", "Actor", "col_a"),
                        ",\"data-type\":{\"type\":\"int8\"}"),
                transformation("4", "column", "change-data-type", locator("Test", "Actor", "col_a"),
                        ",\"data-type\":{\"type\":\"numeric\",\"precision\":\"12\",\"scale\":2}")));

        TargetColumn amount = table.columns().get(3);
        assertEquals("amount", amount.name());
        assertEquals(DmsDataType.numeric(12, 2), amount.type());
    }

    @Test
    void changeDataTypeCanMatchColumnsByTheirDataType() {
        TargetTable table = actor(transformations(transformation("2", "column", "change-data-type",
                "\"schema-name\":\"%\",\"table-name\":\"%\",\"column-name\":\"%\",\"data-type\":\"int2\"",
                ",\"data-type\":{\"type\":\"string\",\"length\":10}")));

        assertEquals(DmsDataType.string(10), table.columns().get(3).type());
        assertEquals(DmsDataType.string(10), table.columns().get(4).type());
        assertEquals(DmsDataType.of(Name.INT4), table.columns().get(0).type());
    }

    @Test
    void removeColumnDropsMatchingColumnsAndIncludeColumnKeepsOnlyTheNamedOnes() {
        assertEquals(List.of("actor_id", "first_name", "last_name"), names(actor(transformations(
                transformation("2", "column", "remove-column", locator("Test", "Actor", "col%"), "")))));
        assertEquals(List.of("actor_id", "last_name"), names(actor(transformations(
                transformation("2", "column", "include-column", locator("Test", "Actor", "actor_id"), ""),
                transformation("3", "column", "include-column", locator("Test", "Actor", "last_name"), "")))));
    }

    @Test
    void addColumnAppendsANullableColumnInRuleIdOrder() {
        TargetTable table = actor(transformations(
                transformation("5", "column", "add-column", locator("Test", "Actor", null),
                        ",\"value\":\"source\",\"expression\":\"'mysql'\","
                                + "\"data-type\":{\"type\":\"string\",\"length\":10}"),
                transformation("2", "column", "add-column", locator("Test", "Actor", null),
                        ",\"value\":\"last_updated\",\"data-type\":{\"type\":\"datetime\",\"precision\":6}")));

        assertEquals(List.of("actor_id", "first_name", "last_name", "col_a", "col_b", "last_updated", "source"),
                names(table));
        TargetColumn updated = table.columns().get(5);
        assertNull(updated.sourceName());
        assertTrue(updated.nullable());
        assertEquals(DmsDataType.datetime(6), updated.type());
        assertEquals("'mysql'", table.columns().get(6).expression());
    }

    @Test
    void aTableIsNotGivenTwoColumnsOfOneName() {
        TableTransformations clash = transformations(transformation("2", "column", "rename",
                locator("%", "%", "col_b"), ",\"value\":\"COL_A\""));
        IllegalArgumentException renamed = assertThrows(IllegalArgumentException.class, () -> actor(clash));
        assertEquals("Transformation rules give two columns of Test.Actor the name COL_A: source column col_a, "
                + "and source column col_b, renamed by rule \"2\".", renamed.getMessage());

        TableTransformations added = transformations(transformation("2", "column", "add-column",
                locator("%", "%", null), ",\"value\":\"ACTOR_ID\",\"data-type\":{\"type\":\"int4\"}"));
        IllegalArgumentException duplicate = assertThrows(IllegalArgumentException.class, () -> actor(added));
        assertEquals("Transformation rules give two columns of Test.Actor the name ACTOR_ID: source column actor_id, "
                + "and the column rule \"2\" adds.", duplicate.getMessage());
    }

    @Test
    void twoSourceTablesCannotShareATargetTable() {
        TableTransformations merge = transformations(transformation("2", "table", "rename",
                locator("%", "%", null), ",\"value\":\"all\""));
        TargetTable first = merge.apply("s", "a", ACTOR_COLUMNS);
        TargetTable second = merge.apply("s", "b", ACTOR_COLUMNS);

        assertThrows(IllegalArgumentException.class,
                () -> TableTransformations.requireDistinctTargets(List.of(first, second)));
        TableTransformations.requireDistinctTargets(List.of(first, merge.apply("t", "a", ACTOR_COLUMNS)));
    }

    @Test
    void targetTablesWhoseNamesDifferOnlyByCaseAreOneTable() {
        TargetTable lower = new TargetTable("sales", "orders", ACTOR_COLUMNS);
        TargetTable upper = new TargetTable("SALES", "Orders", ACTOR_COLUMNS);

        assertThrows(IllegalArgumentException.class,
                () -> TableTransformations.requireDistinctTargets(List.of(lower, upper)));
    }

    private static String definePrimaryKey(String id, String... columns) {
        return transformation(id, "table", "define-primary-key", locator("Test", "Actor", null),
                ",\"primary-key-def\":{\"name\":\"pk\",\"columns\":[\"" + String.join("\",\"", columns) + "\"]}");
    }

    private static Map<String, Integer> keyPositions(TargetTable table) {
        Map<String, Integer> positions = new LinkedHashMap<>();
        for (TargetColumn column : table.columns()) {
            if (column.primaryKeyPosition() > 0) {
                positions.put(column.name(), column.primaryKeyPosition());
            }
        }
        return positions;
    }

    @Test
    void definePrimaryKeyReplacesTheSourceKeyInTheRuleOrder() {
        TargetTable table = actor(transformations(definePrimaryKey("2", "last_name", "first_name")));

        assertEquals(Map.of("last_name", 1, "first_name", 2), keyPositions(table));
    }

    @Test
    void definePrimaryKeyNamesColumnsBySourceNameOrByTheirRenamedName() {
        TargetTable table = actor(transformations(
                transformation("2", "column", "rename", locator("Test", "Actor", "first_name"), ",\"value\":\"given\""),
                definePrimaryKey("3", "first_name", "LAST_NAME")));

        assertEquals(Map.of("given", 1, "last_name", 2), keyPositions(table));
        assertEquals(Map.of("given", 1), keyPositions(actor(transformations(
                transformation("2", "column", "rename", locator("Test", "Actor", "first_name"), ",\"value\":\"given\""),
                definePrimaryKey("3", "given")))));
    }

    @Test
    void definePrimaryKeyWithUniqueIndexOriginLeavesTheSourceKeyAndRecordsNoDefinedKey() {
        String uniqueIndex = transformation("2", "table", "define-primary-key", locator("Test", "Actor", null),
                ",\"primary-key-def\":{\"name\":\"idx\",\"origin\":\"unique-index\",\"columns\":[\"last_name\"]}");
        TargetTable table = actor(transformations(uniqueIndex));

        assertEquals(keyPositions(actor(transformations())), keyPositions(table));
        assertNull(table.definedKeyName());
    }

    @Test
    void definePrimaryKeyWithPrimaryKeyOriginDefinesTheKey() {
        String explicit = transformation("2", "table", "define-primary-key", locator("Test", "Actor", null),
                ",\"primary-key-def\":{\"name\":\"pk\",\"origin\":\"primary-key\",\"columns\":[\"last_name\"]}");
        TargetTable table = actor(transformations(explicit));

        assertEquals(Map.of("last_name", 1), keyPositions(table));
        assertEquals("pk", table.definedKeyName());
    }

    @Test
    void definePrimaryKeyOfTheHigherRuleIdWins() {
        TargetTable table = actor(transformations(definePrimaryKey("2", "first_name"),
                definePrimaryKey("3", "last_name")));

        assertEquals(Map.of("last_name", 1), keyPositions(table));
    }

    @Test
    void aTableThatLosesAKeyColumnLosesItsKeyUnlessARuleDefinesOne() {
        String removeKey = transformation("2", "column", "remove-column", locator("Test", "Actor", "actor_id"), "");

        assertEquals(Map.of(), keyPositions(actor(transformations(removeKey))));
        assertEquals(Map.of("last_name", 1), keyPositions(actor(transformations(removeKey,
                definePrimaryKey("3", "last_name")))));
        assertEquals(Map.of("actor_id", 1), keyPositions(actor(transformations(
                transformation("2", "column", "remove-column", locator("Test", "Actor", "col_a"), "")))));
    }

    @Test
    void definePrimaryKeyRefusesAColumnTheTargetTableDoesNotHave() {
        TableTransformations unknown = transformations(definePrimaryKey("2", "missing"));
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> actor(unknown));
        assertTrue(error.getMessage().contains("missing"), error.getMessage());

        TableTransformations removed = transformations(
                transformation("2", "column", "remove-column", locator("Test", "Actor", "last_name"), ""),
                definePrimaryKey("3", "last_name"));
        assertThrows(IllegalArgumentException.class, () -> actor(removed));
        assertThrows(IllegalArgumentException.class,
                () -> actor(transformations(definePrimaryKey("2", "first_name", "FIRST_NAME"))));
    }

    @Test
    void aSchemaRuleIsReportedForTheSchemaItRenames() {
        TableTransformations renamed = transformations(
                transformation("2", "schema", "rename", locator("Test", null, null), ",\"value\":\"Test1\""));

        assertTrue(renamed.renamesSchema("Test"));
        assertFalse(renamed.renamesSchema("Other"));
        assertFalse(transformations().renamesSchema("Test"));
    }

    @Test
    void rulesForFeaturesAFullLoadDoesNotWriteAreKeptAsIgnored() {
        TableTransformations transformations = transformations(
                transformation("2", "table-tablespace", "rename",
                        "\"schema-name\":\"%\",\"table-tablespace-name\":\"SetSpace\"", ",\"value\":\"Scene\""),
                transformation("4", "column", "add-before-image-columns", locator("%", "%", null),
                        ",\"before-image-def\":{\"column-prefix\":\"BI_\",\"column-filter\":\"pk-only\"}"),
                transformation("5", "column", "data-masking-hash-mask", locator("%", "%", "ssn"), ""));

        assertEquals(3, transformations.ignoredRules().size());
        assertTrue(transformations.isEmpty());
    }

    @Test
    void malformedRulesAreRefusedWithTheirLabel() {
        assertRefused("must have a numeric rule-id", "{\"rule-type\":\"transformation\",\"rule-id\":\"x\","
                + "\"rule-target\":\"table\",\"object-locator\":{\"schema-name\":\"%\",\"table-name\":\"%\"},"
                + "\"rule-action\":\"convert-lowercase\"}");
        assertRefused("rule-target \"view\"", transformation("2", "view", "rename", locator("%", "%", null),
                ",\"value\":\"v\""));
        assertRefused("not a transformation rule action", transformation("2", "table", "explode",
                locator("%", "%", null), ""));
        assertRefused("needs a value", transformation("2", "table", "rename", locator("%", "%", null), ""));
        assertRefused("needs an old-value", transformation("2", "table", "replace-prefix", locator("%", "%", null),
                ",\"value\":\"a\""));
        assertRefused("must have a table-name", transformation("2", "table", "rename", locator("%", null, null),
                ",\"value\":\"a\""));
        assertRefused("must have a column-name", transformation("2", "column", "rename", locator("%", "%", null),
                ",\"value\":\"a\""));
        assertRefused("applies only to a column", transformation("2", "table", "remove-column",
                locator("%", "%", null), ""));
        assertRefused("needs a data-type", transformation("2", "column", "change-data-type",
                locator("%", "%", "a"), ""));
        assertRefused("not a DMS data type", transformation("2", "column", "change-data-type",
                locator("%", "%", "a"), ",\"data-type\":{\"type\":\"map\"}"));
        assertRefused("needs a length", transformation("2", "column", "change-data-type",
                locator("%", "%", "a"), ",\"data-type\":{\"type\":\"wstring\"}"));
        assertRefused("needs a precision", transformation("2", "column", "change-data-type",
                locator("%", "%", "a"), ",\"data-type\":{\"type\":\"numeric\"}"));
        assertRefused("greater than its precision", transformation("2", "column", "change-data-type",
                locator("%", "%", "a"), ",\"data-type\":{\"type\":\"numeric\",\"precision\":2,\"scale\":10}"));
        assertRefused("object-locator data-type \"map\"", transformation("2", "column", "remove-column",
                locator("%", "%", "a") + ",\"data-type\":\"map\"", ""));
        assertRefused("must have a table-tablespace-name", transformation("2", "table-tablespace", "rename",
                "\"schema-name\":\"%\"", ",\"value\":\"Scene\""));
        assertRefused("applies only to a table rule-target", transformation("2", "schema", "define-primary-key",
                locator("%", null, null), ",\"primary-key-def\":{\"name\":\"pk\",\"columns\":[\"a\"]}"));
        assertRefused("needs a primary-key-def", transformation("2", "table", "define-primary-key",
                locator("%", "%", null), ""));
        assertRefused("primary-key-def that is not an object",transformation("2", "table", "define-primary-key",
                locator("%", "%", null), ",\"primary-key-def\":42"));
        assertRefused("columns array", transformation("2", "table", "define-primary-key",
                locator("%", "%", null), ",\"primary-key-def\":{\"name\":\"pk\",\"columns\":[]}"));
        assertRefused("neither primary-key nor unique-index", transformation("2", "table", "define-primary-key",
                locator("%", "%", null),
                ",\"primary-key-def\":{\"name\":\"pk\",\"origin\":\"index\",\"columns\":[\"a\"]}"));
        assertRefused("needs a before-image-def", transformation("2", "column", "add-before-image-columns",
                locator("%", "%", null), ""));
        assertRefused("applies only to a column rule-target", transformation("2", "table",
                "data-masking-digits-mask", locator("%", "%", null), ""));
        assertRefused("which another rule already has", transformation("2", "table", "convert-lowercase",
                locator("%", "%", null), ""), transformation("2", "schema", "convert-lowercase",
                locator("%", null, null), ""));
    }

    private static void assertRefused(String message, String... rules) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> transformations(rules));
        assertTrue(error.getMessage().contains(message), error.getMessage());
    }

    private static TableTransformations.Rule rule(String action, String value, String oldValue) {
        return new TableTransformations.Rule(1, "\"1\"", "table", action, "%", "%", null, null, value, oldValue,
                null, null, List.of(), null, false);
    }
}
