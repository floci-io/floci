package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.s3.S3AccessLogs;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.LoggingEnabled;
import tools.jackson.databind.node.ObjectNode;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationS3LoggingIntegrationTest {
    private final String stack = "bucket-logging-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private S3Client s3;

    // GetBucketLogging records requests. Keep asynchronous delivery out of these configuration tests.
    @InjectMock
    S3AccessLogs accessLogs;

    @BeforeEach
    void clients() {
        String account = String.format(Locale.ROOT, "%012d",
                ThreadLocalRandom.current().nextLong(1, 1_000_000_000_000L));
        cfn = AwsTestClients.create(CloudFormationClient.builder(), account, Region.US_EAST_1);
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, Region.US_EAST_1);
    }

    @AfterEach
    void cleanup() {
        try {
            if (cfn.describeStacks().stacks().stream().anyMatch(value -> stack.equals(value.stackName()))) {
                CfnStackWaits.deleteStack(cfn, stack);
            }
            assertTrue(s3.listBuckets().buckets().isEmpty(), "The stack must retire both owned buckets");
        } finally {
            s3.close();
            cfn.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SimplePrefix", "EventTime", "DeliveryTime"})
    void createsTheDeclaredDestinationPrefixAndObjectKeyFormat(String format) {
        CfnStackWaits.createStack(cfn, stack, template("logs/&<", format).toString(), "CREATE_COMPLETE");
        LoggingEnabled logging = logging();
        assertNotNull(logging, "CloudFormation must apply the bucket logging configuration");
        assertEquals(outputs().get("Logs"), logging.targetBucket());
        assertEquals("logs/&<", logging.targetPrefix());
        if ("SimplePrefix".equals(format)) {
            assertNotNull(logging.targetObjectKeyFormat().simplePrefix());
            assertNull(logging.targetObjectKeyFormat().partitionedPrefix());
        } else {
            assertEquals(format, logging.targetObjectKeyFormat().partitionedPrefix().partitionDateSourceAsString());
        }
    }

    @Test
    void rollbackRemovalAndUnmanagedChangesFollowTheOwningTemplate() {
        CfnStackWaits.createStack(cfn, stack, template("original/", "SimplePrefix").toString(), "CREATE_COMPLETE");
        LoggingEnabled original = logging();
        assertNotNull(original);
        ObjectNode failed = template("attempted/", "DeliveryTime");
        ObjectNode secret = failed.withObject("/Resources").putObject("Failure");
        secret.put("Type", "AWS::SecretsManager::Secret").put("DependsOn", "Bucket");
        secret.putObject("Properties").put("SecretString", "explicit")
                .putObject("GenerateSecretString").put("PasswordLength", 32);
        CfnStackWaits.updateStack(cfn, stack, failed.toString(), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(original, logging(), "A later resource failure must restore the actual logging configuration");

        ObjectNode removed = template("unused/", "SimplePrefix");
        removed.withObject("/Resources/Bucket/Properties").remove("LoggingConfiguration");
        CfnStackWaits.updateStack(cfn, stack, removed.toString(), "UPDATE_COMPLETE");
        assertNull(logging(), "Removing the declared property disables logging");
        Map<String, String> outputs = outputs();
        s3.putBucketLogging(request -> request.bucket(outputs.get("Bucket")).bucketLoggingStatus(status ->
                status.loggingEnabled(value -> value.targetBucket(outputs.get("Logs")).targetPrefix("external/"))));
        removed.withObject("/Resources/Bucket/Properties").putArray("Tags")
                .addObject().put("Key", "generation").put("Value", "next");
        CfnStackWaits.updateStack(cfn, stack, removed.toString(), "UPDATE_COMPLETE");
        assertEquals("external/", logging().targetPrefix(), "An undeclared setting remains owned by its caller");
    }

    @Test
    void anEmptyLoggingConfigurationUsesTheSourceBucket() {
        ObjectNode template = template("unused/", "SimplePrefix");
        template.withObject("/Resources/Bucket/Properties").putObject("LoggingConfiguration");
        CfnStackWaits.createStack(cfn, stack, template.toString(), "CREATE_COMPLETE");
        assertEquals(outputs().get("Bucket"), logging().targetBucket());
        assertEquals("", logging().targetPrefix());
    }

    @Test
    void missingDestinationRollsBackCreation() {
        ObjectNode invalid = template("logs/", "SimplePrefix");
        invalid.withObject("/Resources/Bucket/Properties/LoggingConfiguration")
                .put("DestinationBucketName", stack + "-missing");
        CfnStackWaits.createStack(cfn, stack, invalid.toString(), "ROLLBACK_COMPLETE");
        assertBucketFailure("CREATE_FAILED", "The target bucket for logging does not exist");
        assertTrue(s3.listBuckets().buckets().isEmpty(), "Creation rollback must remove the stack's buckets");
    }

    @Test
    void missingDestinationOnUpdatePreservesTheOriginalLoggingConfiguration() {
        ObjectNode template = template("original/", "SimplePrefix");
        CfnStackWaits.createStack(cfn, stack, template.toString(), "CREATE_COMPLETE");
        LoggingEnabled original = logging();
        assertNotNull(original);

        template.withObject("/Resources/Bucket/Properties/LoggingConfiguration")
                .put("DestinationBucketName", stack + "-missing");
        CfnStackWaits.updateStack(cfn, stack, template.toString(), "UPDATE_ROLLBACK_COMPLETE");
        assertBucketFailure("UPDATE_FAILED", "The target bucket for logging does not exist");
        assertEquals(original, logging());
    }

    @Test
    void emptyKeyFormatFailsAnUpdateWithTheSchemaReason() {
        ObjectNode template = template("original/", "SimplePrefix");
        CfnStackWaits.createStack(cfn, stack, template.toString(), "CREATE_COMPLETE");
        LoggingEnabled original = logging();
        assertNotNull(original);
        template.withObject("/Resources/Bucket/Properties/LoggingConfiguration").putObject("TargetObjectKeyFormat");

        CfnStackWaits.updateStack(cfn, stack, template.toString(), "UPDATE_ROLLBACK_COMPLETE");
        assertBucketFailure("UPDATE_FAILED", "Model validation failed (#/LoggingConfiguration/TargetObjectKeyFormat:"
                + " #: 0 subschemas matched instead of one)");
        assertEquals(original, logging());
    }

    private void assertBucketFailure(String status, String reason) {
        assertTrue(cfn.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                .anyMatch(event -> "Bucket".equals(event.logicalResourceId())
                        && status.equals(event.resourceStatusAsString())
                        && event.resourceStatusReason().contains(reason)),
                "Expected " + status + " for Bucket with reason containing " + reason);
    }

    private LoggingEnabled logging() {
        return s3.getBucketLogging(request -> request.bucket(outputs().get("Bucket"))).loggingEnabled();
    }

    private Map<String, String> outputs() {
        return cfn.describeStacks(request -> request.stackName(stack)).stacks().getFirst().outputs()
                .stream().collect(Collectors.toMap(Output::outputKey, Output::outputValue));
    }

    private static ObjectNode template(String prefix, String format) {
        ObjectNode template = JacksonConfig.jsonMapper().createObjectNode();
        ObjectNode resources = template.putObject("Resources");
        resources.putObject("Logs").put("Type", "AWS::S3::Bucket");
        ObjectNode bucket = resources.putObject("Bucket").put("Type", "AWS::S3::Bucket");
        ObjectNode logging = bucket.putObject("Properties").putObject("LoggingConfiguration");
        logging.putObject("DestinationBucketName").put("Ref", "Logs");
        logging.put("LogFilePrefix", prefix);
        ObjectNode keyFormat = logging.putObject("TargetObjectKeyFormat");
        if ("SimplePrefix".equals(format)) {
            keyFormat.putObject("SimplePrefix");
        } else {
            keyFormat.putObject("PartitionedPrefix").put("PartitionDateSource", format);
        }
        ObjectNode outputs = template.putObject("Outputs");
        outputs.putObject("Bucket").putObject("Value").put("Ref", "Bucket");
        outputs.putObject("Logs").putObject("Value").put("Ref", "Logs");
        return template;
    }
}
