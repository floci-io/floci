package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A request-shapes file's {@code parameterWindows}, with numbers taken alone or without. */
class ParameterWindowsTest {

    private static Map<String, Map<String, ParameterWindows.Window>> read(String json) {
        return ParameterWindows.read(JacksonConfig.jsonMapper().readTree(json), "test.json");
    }

    @Test
    void aWindowTakesItsNumbersAloneAndThoseBetweenItsBounds() {
        ParameterWindows.Window window = read("""
                {"parameterWindows":{"Get":{"duration":{"alone":[0],"min":900,"max":43200,"default":43200}}}}""")
                .get("Get").get("duration");

        assertEquals(new ParameterWindows.Window(List.of(0L), 900, 43200, 43200), window);
        assertTrue(window.takes(0));
        assertTrue(window.takes(900));
        assertFalse(window.takes(899));
        assertFalse(window.takes(43201));
    }

    @Test
    void aWindowWithoutNumbersAloneTakesOnlyThoseBetweenItsBounds() {
        ParameterWindows.Window window = read("""
                {"parameterWindows":{"Schedule":{"days":{"min":7,"max":30,"default":30}}}}""")
                .get("Schedule").get("days");

        assertEquals(new ParameterWindows.Window(7, 30, 30), window);
        assertFalse(window.takes(0));
    }

    @Test
    void aMalformedWindowIsRefusedNamingTheFile() {
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> read("""
                {"parameterWindows":{"Get":{"duration":{"min":900,"max":43200}}}}"""));
        assertEquals("test.json has a malformed window for Get.duration", refused.getMessage());
        assertThrows(IllegalStateException.class, () -> read("""
                {"parameterWindows":{"Get":{"duration":{"alone":0,"min":1,"max":2,"default":1}}}}"""));
        assertTrue(read("{}").isEmpty());
    }
}
