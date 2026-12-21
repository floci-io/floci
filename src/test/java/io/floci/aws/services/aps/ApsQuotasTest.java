package io.floci.aws.services.aps;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApsQuotasTest {

    @Test
    void theVendoredTableGivesEachQuotaItsDefaultAndCode() {
        ApsQuotas.Quota rules = ApsQuotas.table().quota("Rules per workspace");

        assertEquals(2000, rules.value());
        assertTrue(rules.adjustable());
        assertEquals("L-3D15CDB4", rules.quotaCode());
        ApsQuotas.Quota labelSize = ApsQuotas.table().quota("Label size");
        assertFalse(labelSize.adjustable());
        assertNull(labelSize.quotaCode());
        assertTrue(ApsQuotas.table().limitsIngestion(CortexLimits.OLD_SAMPLES));
    }

    @Test
    void aQuotaTheTableDoesNotListIsABuildDefect() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> ApsQuotas.table().quota("Quotas per quota"));

        assertTrue(e.getMessage().contains("Quotas per quota"));
    }

    @Test
    void anAdjustableQuotaWithoutItsCodeIsRefused() {
        String table = """
                {"quotas": [{"name": "Rules per workspace", "value": 2000, "adjustable": true, "quotaCode": null,
                  "description": "The maximum number of rules per workspace."}],
                 "ingestLimits": ["A limit."]}
                """;

        assertThrows(IllegalStateException.class, () -> parse(table));
    }

    @Test
    void aTableWithoutQuotasOrIngestLimitsIsRefused() {
        assertThrows(IllegalStateException.class, () -> parse("{\"quotas\": [], \"ingestLimits\": [\"A limit.\"]}"));
        assertThrows(IllegalStateException.class, () -> parse("""
                {"quotas": [{"name": "Label size", "value": 7, "adjustable": false, "quotaCode": null,
                  "description": "Labels, in kilobytes."}], "ingestLimits": []}
                """));
    }

    private static ApsQuotas parse(String table) throws IOException {
        return ApsQuotas.parse(new ByteArrayInputStream(table.getBytes(StandardCharsets.UTF_8)));
    }
}
