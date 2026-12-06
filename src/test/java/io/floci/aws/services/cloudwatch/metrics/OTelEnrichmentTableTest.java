package io.floci.aws.services.cloudwatch.metrics;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The vendored table of the metrics OTel enrichment republishes, and how a datapoint finds its row. */
class OTelEnrichmentTableTest {

    @Test
    void aQueueMetricIsASumOrAHistogramUnderTheSqsScopeWithTheQueuesArnAndTags() {
        assertEquals(new OTelEnrichmentTable.Row("cloudwatch.aws/sqs", "NumberOfMessagesSent", false, true, true),
                OTelEnrichmentTable.row("AWS/SQS", "NumberOfMessagesSent", "AWS::SQS::Queue", Set.of("QueueName")));
        assertEquals(new OTelEnrichmentTable.Row("cloudwatch.aws/sqs", "ApproximateNumberOfMessagesVisible", true,
                        true, true),
                OTelEnrichmentTable.row("AWS/SQS", "ApproximateNumberOfMessagesVisible", "AWS::SQS::Queue",
                        Set.of("QueueName")));
    }

    @Test
    void aMetricTheGuideRenamesTakesItsOpenTelemetryName() {
        assertEquals("4XXErrorByMethod", OTelEnrichmentTable.row("AWS/ApiGateway", "4XXError",
                "AWS::ApiGateway::Stage", Set.of("ApiName", "Method", "Resource", "Stage")).otelName());
    }

    @Test
    void onlyAListedDimensionSetResourceAndNamespaceFindARow() {
        assertNull(OTelEnrichmentTable.row("AWS/SQS", "NumberOfMessagesSent", "AWS::SQS::Queue", Set.of()));
        assertNull(OTelEnrichmentTable.row("AWS/SQS", "NumberOfMessagesSent", "AWS::SQS::Queue",
                Set.of("QueueName", "Extra")));
        assertNull(OTelEnrichmentTable.row("AWS/SQS", "NumberOfMessagesSent", "AWS::SNS::Topic",
                Set.of("QueueName")));
        assertNull(OTelEnrichmentTable.row("MyApp", "NumberOfMessagesSent", "AWS::SQS::Queue",
                Set.of("QueueName")));
        assertNull(OTelEnrichmentTable.row("AWS/SQS", "numberofmessagessent", "AWS::SQS::Queue",
                Set.of("QueueName")));
    }

    @Test
    void everyDimensionSetOfAMetricFindsItsRow() {
        for (Set<String> dimensions : Set.of(Set.of("InstanceId"), Set.of("AutoScalingGroupName", "InstanceId"),
                Set.of("ImageId", "InstanceId", "InstanceType"))) {
            assertEquals("cloudwatch.aws/ec2", OTelEnrichmentTable.row("AWS/EC2", "CPUCreditBalance",
                    "AWS::EC2::Instance", dimensions).scope());
        }
    }

    @Test
    void aTableWithoutMetricsIsABuildDefect() {
        assertThrows(IllegalStateException.class, () -> OTelEnrichmentTable.parse(stream("{}")));
        assertThrows(IllegalStateException.class, () -> OTelEnrichmentTable.parse(stream("""
                {"namespaces":{"AWS/SQS":{"scope":"cloudwatch.aws/sqs","resources":[]}}}""")));
    }

    private static ByteArrayInputStream stream(String json) {
        return new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8));
    }
}
