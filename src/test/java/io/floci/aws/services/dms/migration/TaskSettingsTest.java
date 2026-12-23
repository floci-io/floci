package io.floci.aws.services.dms.migration;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TaskSettingsTest {

    @Test
    void readsTheControlSchemaAndTakesNoneWhenItIsAbsentOrEmpty() {
        assertEquals("dms_control", TaskSettings.parse(
                "{\"ControlTablesSettings\":{\"ControlSchema\":\"dms_control\"}}").controlSchema());
        assertNull(TaskSettings.parse("{\"ControlTablesSettings\":{\"ControlSchema\":\"\"}}").controlSchema());
        assertNull(TaskSettings.parse(null).controlSchema());
    }

    @Test
    void absentSettingsTakeTheDocumentedDefaults() {
        TaskSettings settings = TaskSettings.parse(null);

        assertEquals(TaskSettings.DROP_AND_CREATE, settings.targetTablePrepMode());
        assertNull(settings.targetSchema());
        assertEquals(8, settings.maxFullLoadSubTasks());
        assertEquals(10_000, settings.commitRate());
        assertEquals(32, settings.lobMaxSizeKb());
        assertEquals(settings, TaskSettings.parse(" "));
        assertEquals(settings, TaskSettings.parse("{}"));
    }

    @Test
    void readsTheFullLoadAndTargetMetadataMembers() {
        TaskSettings settings = TaskSettings.parse("{\"TargetMetadata\":{\"TargetSchema\":\"dw\",\"LobMaxSize\":64},"
                + "\"FullLoadSettings\":{\"TargetTablePrepMode\":\"TRUNCATE_BEFORE_LOAD\","
                + "\"MaxFullLoadSubTasks\":49,\"CommitRate\":50000}}");

        assertEquals(TaskSettings.TRUNCATE_BEFORE_LOAD, settings.targetTablePrepMode());
        assertEquals("dw", settings.targetSchema());
        assertEquals(49, settings.maxFullLoadSubTasks());
        assertEquals(50_000, settings.commitRate());
        assertEquals(64, settings.lobMaxSizeKb());
    }

    @Test
    void lobMaxSizeZeroMeansNoLimitOfItsOwnAndANegativeOneIsRejected() {
        assertEquals(0, TaskSettings.parse("{\"TargetMetadata\":{\"LobMaxSize\":0}}").lobMaxSizeKb());
        assertThrows(IllegalArgumentException.class,
                () -> TaskSettings.parse("{\"TargetMetadata\":{\"LobMaxSize\":-1}}"));
    }

    @Test
    void lobMaxSizeIsAtMostTheHundredMegabytesTheGuideAllows() {
        assertEquals(102_400, TaskSettings.parse("{\"TargetMetadata\":{\"LobMaxSize\":102400}}").lobMaxSizeKb());
        assertThrows(IllegalArgumentException.class,
                () -> TaskSettings.parse("{\"TargetMetadata\":{\"LobMaxSize\":102401}}"));
    }

    @Test
    void emptyTargetSchemaKeepsTheSourceSchema() {
        assertNull(TaskSettings.parse("{\"TargetMetadata\":{\"TargetSchema\":\"\"}}").targetSchema());
    }

    @Test
    void invalidValuesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> TaskSettings.parse("{"));
        assertThrows(IllegalArgumentException.class, () -> TaskSettings.parse(
                "{\"FullLoadSettings\":{\"TargetTablePrepMode\":\"REPLACE\"}}"));
        assertThrows(IllegalArgumentException.class, () -> TaskSettings.parse(
                "{\"FullLoadSettings\":{\"MaxFullLoadSubTasks\":50}}"));
        assertThrows(IllegalArgumentException.class, () -> TaskSettings.parse(
                "{\"FullLoadSettings\":{\"CommitRate\":0}}"));
        assertThrows(IllegalArgumentException.class, () -> TaskSettings.parse(
                "{\"TargetMetadata\":{\"TargetSchema\":1}}"));
    }

    @Test
    void sectionsThatAreNotObjectsAreRejectedRatherThanDefaulted() {
        for (String document : List.of("[]", "{\"FullLoadSettings\":[{\"TargetTablePrepMode\":\"DO_NOTHING\"}]}",
                "{\"FullLoadSettings\":\"DO_NOTHING\"}", "{\"TargetMetadata\":[{\"TargetSchema\":\"dw\"}]}")) {
            assertThrows(IllegalArgumentException.class, () -> TaskSettings.parse(document), document);
        }
        assertEquals(TaskSettings.defaults(), TaskSettings.parse("{\"FullLoadSettings\":null}"));
    }
}
