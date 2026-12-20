package io.floci.aws.services.elasticache.metrics;

import io.floci.aws.services.cloudwatch.metrics.VendedOtlpMetrics;
import io.floci.aws.services.elasticache.metrics.ElastiCacheOTelMetrics.CommandClass;
import io.floci.aws.services.elasticache.metrics.ElastiCacheOTelMetrics.Node;
import io.floci.aws.services.elasticache.metrics.NodeNetworkRates.Rates;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A Valkey node's OpenTelemetry metrics, stored for its account and read with PromQL under the labels the ElastiCache
 * metrics reference gives them.
 */
@QuarkusTest
class ElastiCacheOTelMetricsPromQlIntegrationTest {

    // An account of its own, so no other test's series match.
    private static final String ACCOUNT = "575757575757";
    private static final String REGION = "ap-northeast-3";
    private static final String GROUP = "promql-orders";
    private static final String ARN = "arn:aws:elasticache:" + REGION + ":" + ACCOUNT + ":replicationgroup:" + GROUP;
    private static final Node NODE = new Node(ACCOUNT, REGION, ARN, GROUP, GROUP + "-0001", GROUP + "-001",
            "valkey", "8.1", "cache.r7g.large");
    private static final String INFO = """
            uptime_in_seconds:%d\r
            role:master\r
            total_commands_processed:%d\r
            cmdstat_set:calls=%d,usec=10,usec_per_call=1.00,rejected_calls=0,failed_calls=0\r
            """;

    @Inject
    VendedOtlpMetrics otlpMetrics;

    @Test
    void aNodesMetricsReadInPromQlWithItsGroupShardNodeAndTier() {
        Instant minute = Instant.now().truncatedTo(ChronoUnit.MINUTES);
        emit(minute.minusSeconds(60), 600, 100, 4);
        emit(minute, 660, 160, 9);

        List<Map<String, String>> series = promQl().queryParam("match[]", "{\"valkey.command.calls\", "
                        + "\"@resource.aws.elasticache.replication_group.id\"=\"" + GROUP + "\"}")
                .queryParam("start", minute.getEpochSecond() - 300).queryParam("end", minute.getEpochSecond() + 60)
                .get("/api/v1/series")
                .then().statusCode(200)
                .extract().jsonPath().getList("data");
        assertEquals(List.of(new TreeMap<>(Map.ofEntries(
                Map.entry("__name__", "valkey.command.calls"),
                Map.entry("@aws.account", ACCOUNT),
                Map.entry("@aws.region", REGION),
                Map.entry("@resource.cloud.provider", "aws"),
                Map.entry("@resource.cloud.region", REGION),
                Map.entry("@resource.cloud.account.id", ACCOUNT),
                Map.entry("@resource.cloud.resource_id", ARN),
                Map.entry("@resource.aws.elasticache.replication_group.id", GROUP),
                Map.entry("@resource.aws.elasticache.shard.id", GROUP + "-0001"),
                Map.entry("@resource.aws.elasticache.node.id", GROUP + "-001"),
                Map.entry("@resource.aws.elasticache.engine.name", "valkey"),
                Map.entry("@resource.aws.elasticache.engine.version", "8.1"),
                Map.entry("@instrumentation.@name", "cloudwatch.aws/elasticache"),
                Map.entry("@instrumentation.@version", "1.0.0"),
                Map.entry("@instrumentation.cloudwatch.solution", "vended"),
                Map.entry("valkey.command", "SET"),
                Map.entry("valkey.command.type", "write"),
                Map.entry("valkey.command.category", "string"),
                Map.entry("valkey.role", "primary")))), series.stream().map(TreeMap::new).toList());

        promQl().queryParam("query", "{\"valkey.commands.processed\", \"@resource.aws.elasticache.node.id\"=\""
                        + GROUP + "-001\"} - {\"valkey.commands.processed\", \"@resource.aws.elasticache.node.id\"=\""
                        + GROUP + "-001\"} offset 1m")
                .queryParam("time", minute.getEpochSecond())
                .get("/api/v1/query")
                .then().statusCode(200)
                .body("data.result", hasSize(1))
                .body("data.result[0].value[1]", equalTo("60"));
    }

    @Test
    void aNetworkRateReadsInPromQlAsANativeHistogram() {
        Instant minute = Instant.now().truncatedTo(ChronoUnit.MINUTES);
        long nanos = minute.toEpochMilli() * 1_000_000L;
        otlpMetrics.publish(ACCOUNT, REGION, List.of(ElastiCacheOTelMetrics.metrics(ElastiCacheOTelMetricsTable.table(),
                NODE, ValkeyInfo.parse(INFO.formatted(600, 1, 1)), Map.of(), null,
                Map.of("system.network.io.rate", new Rates(nanos - 15_000_000_000L,
                        List.of(100.0, 200.0, 300.0, 400.0), List.of(10.0))),
                Set.of("system.network.io.rate"), false, nanos)));
        String receive = "{\"system.network.io.rate\", \"network.io.direction\"=\"receive\", "
                + "\"@resource.aws.elasticache.node.id\"=\"" + GROUP + "-001\"}";

        assertEquals("4", instant("histogram_count(" + receive + ")", minute));
        assertEquals("1000", instant("histogram_sum(" + receive + ")", minute));
        // Within the bucket that holds 400: 2^(1/64) wide at scale 6, the greatest that holds 100 to 400 in 160.
        assertEquals(400, Double.parseDouble(instant("histogram_quantile(0.9, " + receive + ")", minute)),
                400 * (Math.pow(2, 1.0 / 64) - 1));
    }

    private static String instant(String query, Instant time) {
        return promQl().queryParam("query", query).queryParam("time", time.getEpochSecond())
                .get("/api/v1/query")
                .then().statusCode(200)
                .body("data.result", hasSize(1))
                .extract().jsonPath().getString("data.result[0].value[1]");
    }

    private void emit(Instant time, long uptime, long processed, long sets) {
        otlpMetrics.publish(ACCOUNT, REGION, List.of(ElastiCacheOTelMetrics.metrics(ElastiCacheOTelMetricsTable.table(),
                NODE, ValkeyInfo.parse(INFO.formatted(uptime, processed, sets)),
                Map.of("set", new CommandClass("write", "string")), null, Map.of(), Set.of(), true,
                time.toEpochMilli() * 1_000_000L)));
    }

    private static RequestSpecification promQl() {
        return given().filter(AwsRequestSigner.signedAs(ACCOUNT, "test", "monitoring").inRegion(REGION));
    }
}
