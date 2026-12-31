package io.floci.aws.services.datasync;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.node.ArrayNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DataSyncFilterTest {

    private static DataSyncFilter filter(String value) {
        ArrayNode rules = JacksonConfig.jsonMapper().createArrayNode();
        rules.addObject().put("FilterType", "SIMPLE_PATTERN").put("Value", value);
        return DataSyncFilter.of(rules);
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '"', value = {
            "/logs*, /logs/gamma.log, true",
            "/logs*, /alpha.txt, false",
            "/dir, /dir/a.txt, true",
            "/dir/, /dir/a.txt, true",
            "/dir, /directory/a.txt, false",
            "/dir, /Dir/a.txt, false",
            "*.tmp|*.temp, /a/b.temp, true",
            "*.tmp|*.temp, /a/b.txt, false",
            "*/.temp, /a/.temp/b, true",
            "/folder/*, /folder/a, true",
            "/a.c, /abc, false",
            "/a\\*b, /a*b, true",
            "/a\\*b, /axb, false",
            "/a\\|b, /a|b, true",
            "/a\\\\b, /a\\b, true",
            "/a\\b, /ab, true"})
    void matchesAsTheUserGuideDefines(String value, String path, boolean matches) {
        assertEquals(matches, filter(value).matches(path));
    }

    @Test
    void listWithoutRulesIsEmptyAndMatchesNothing() {
        DataSyncFilter filter = DataSyncFilter.of(JacksonConfig.jsonMapper().createArrayNode());

        assertTrue(filter.isEmpty());
        assertFalse(filter.matches("/a"));
    }
}
