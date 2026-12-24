package io.floci.aws.services.aps;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CortexLimitsTest {

    @Test
    void everyTenantHasAmpsQuotasAtTheirDefaults() {
        List<String> flags = CortexLimits.flags(ApsQuotas.table());

        assertTrue(flags.contains("-distributor.ingestion-rate-limit=1666666"), flags::toString);
        // AMP's token bucket holds a second's worth of samples.
        assertTrue(flags.contains("-distributor.ingestion-burst-size=1666666"), flags::toString);
        assertTrue(flags.contains("-ingester.max-series-per-user=50000000"), flags::toString);
        assertTrue(flags.contains("-validation.max-label-names-per-series=150"), flags::toString);
        assertTrue(flags.contains("-alertmanager.max-config-size-bytes=1000000"), flags::toString);
        assertTrue(flags.contains("-store.max-query-length=2280h"), flags::toString);
    }

    @Test
    void sizesAreReadInTheUnitTheirDescriptionGives() {
        List<String> flags = CortexLimits.flags(ApsQuotas.table());

        assertTrue(flags.contains("-validation.max-labels-size-bytes=7168"), flags::toString);
        assertTrue(flags.contains("-distributor.max-recv-msg-size=1048576"), flags::toString);
        assertTrue(flags.contains("-frontend.max-body-size=1048576"), flags::toString);
        assertTrue(flags.contains("-querier.max-fetched-data-bytes-per-query=5368709120"), flags::toString);
    }

    @Test
    void aNewWorkspacesDefaultsAndTheOldSampleLimitApplyToEveryTenant() {
        List<String> flags = CortexLimits.flags(ApsQuotas.table());

        assertTrue(flags.contains("-compactor.blocks-retention-period=3600h"), flags::toString);
        assertTrue(flags.contains("-ingester.out-of-order-time-window=60s"), flags::toString);
        assertTrue(flags.contains("-ruler.query-offset=60s"), flags::toString);
        assertTrue(flags.contains("-validation.reject-old-samples.max-age=1h"), flags::toString);
    }

    @Test
    void aQuotaWithoutOneUnitOfItsKindIsABuildDefect() throws IOException {
        ApsQuotas quotas = ApsQuotas.parse(new ByteArrayInputStream("""
                {"quotas": [
                  {"name": "Label size", "value": 7, "adjustable": false, "quotaCode": null,
                   "description": "The maximum size of all labels."},
                  {"name": "Request size", "value": 1, "adjustable": false, "quotaCode": null,
                   "description": "The maximum request size, in megabytes."},
                  {"name": "Rule evaluation interval", "value": 30, "adjustable": true, "quotaCode": "L-1",
                   "description": "The minimum interval between rule group evaluations, in seconds."}],
                 "ingestLimits": ["A limit."]}
                """.getBytes(StandardCharsets.UTF_8)));

        assertEquals(1 << 20, CortexLimits.bytes(quotas, "Request size"));
        assertThrows(IllegalStateException.class, () -> CortexLimits.bytes(quotas, "Label size"));
        assertEquals(30, CortexLimits.seconds(quotas, "Rule evaluation interval"));
        assertThrows(IllegalStateException.class, () -> CortexLimits.seconds(quotas, "Request size"));
    }

    @Test
    void aTableThatNoLongerRefusesOldSamplesIsABuildDefect() throws IOException {
        StringBuilder table = new StringBuilder("{\"quotas\": [");
        String[] names = {"Ingestion rate per workspace", "Native Histogram ingestion rate per workspace",
            "Active series per workspace", "Native Histogram active series per workspace",
            "Active metrics with metadata per workspace", "Metadata per metric", "Labels per metric series",
            "Max Native Histogram bucket count", "HA tracker clusters", "Query samples", "Query series fetched",
            "Query time range in days", "Templates in alert manager definition file",
            "Alert aggregation group size in alert manager definition file", "Alerts in Alert Manager",
            "Silences per workspace"};
        for (String name : names) {
            table.append("{\"name\": \"").append(name).append("\", \"value\": 1, \"adjustable\": false, ")
                    .append("\"quotaCode\": null, \"description\": \"A count.\"},");
        }
        for (String name : new String[] {"Label size", "Metadata length", "Request size",
            "Query bytes for instant queries", "Alert manager definition file size",
            "Alert payload size in Alert Manager"}) {
            table.append("{\"name\": \"").append(name).append("\", \"value\": 1, \"adjustable\": false, ")
                    .append("\"quotaCode\": null, \"description\": \"A size, in bytes.\"},");
        }
        table.setLength(table.length() - 1);
        table.append("], \"ingestLimits\": [\"Every sample must have a metric name.\"]}");
        ApsQuotas quotas = ApsQuotas.parse(new ByteArrayInputStream(table.toString().getBytes(StandardCharsets.UTF_8)));

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> CortexLimits.flags(quotas));
        assertTrue(e.getMessage().contains(CortexLimits.OLD_SAMPLES), e.getMessage());
    }
}
