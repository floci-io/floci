package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedshiftTagsTest {

    @Test
    void untaggedResourcesMatchOnlyWithoutFilters() {
        assertTrue(RedshiftTags.hasAnyTag(Map.of(), List.of(), List.of()));
        assertTrue(RedshiftTags.hasAnyTag(null, null, null));
        assertFalse(RedshiftTags.hasAnyTag(Map.of(), List.of("team"), List.of()));
        assertFalse(RedshiftTags.hasAnyTag(null, List.of(), List.of("")));
    }

    @Test
    void validate_keyAndValueAtTheirLongest_areAccepted() {
        assertDoesNotThrow(() -> RedshiftTags.validate(Map.of("k".repeat(128), "v".repeat(256))));
    }

    @Test
    void validate_keyOver128Characters_isRefused() {
        assertRefused(Map.of("k".repeat(129), "v"));
    }

    @Test
    void validate_valueOver256Characters_isRefused() {
        assertRefused(Map.of("k", "v".repeat(257)));
    }

    private static void assertRefused(Map<String, String> tags) {
        AwsException refused = assertThrows(AwsException.class, () -> RedshiftTags.validate(tags));
        assertEquals("InvalidTagFault", refused.getErrorCode());
    }
}
