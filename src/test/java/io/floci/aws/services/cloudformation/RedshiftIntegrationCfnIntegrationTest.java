package io.floci.aws.services.cloudformation;

import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshift.model.Integration;
import software.amazon.awssdk.services.redshift.model.IntegrationNotFoundException;
import software.amazon.awssdk.services.redshift.model.Tag;

import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Provisions {@code AWS::Redshift::Integration} through a stack and reads it back through Redshift: {@code Ref},
 * {@code IntegrationArn} and {@code CreateTime} describe the integration, a template with no name gets a generated
 * one, an update renames it and changes its tags in place and keeps a tag added outside the stack, a later
 * resource's failure puts both back, a new {@code KMSKeyId} alone cannot replace it, a new {@code SourceArn}
 * does, and deleting the stack removes it. The
 * integration joins a bucket to a Redshift Serverless namespace, so the test needs no Docker. The buckets and the
 * namespace are removed after the test, whether it passed or failed.
 */
@QuarkusTest
class RedshiftIntegrationCfnIntegrationTest {

    @Inject
    S3Service s3Service;

    // Registered before the stack, so the buckets and the namespace are deleted after the stack that uses them.
    @Order(1)
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Order(2)
    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("rs-integ-cfn");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void createRenameRetagRollBackReplaceAndDeleteIntegration() {
        String lake = stack.name() + "-lake";
        String archive = stack.name() + "-archive";
        String name = stack.name() + "-copy";
        s3Service.createBucket(lake, "us-east-1");
        cleanup.register(() -> s3Service.deleteBucket(lake));
        s3Service.createBucket(archive, "us-east-1");
        cleanup.register(() -> s3Service.deleteBucket(archive));
        String namespaceArn = RestAssuredJsonUtils.awsAction("RedshiftServerless", "CreateNamespace", """
                {"namespaceName":"%s","adminUsername":"admin","adminUserPassword":"Secret123","dbName":"dev"}
                """.formatted(stack.name())).then().statusCode(200).extract().path("namespace.namespaceArn");
        cleanup.register(() -> RestAssuredJsonUtils.awsAction("RedshiftServerless", "DeleteNamespace",
                "{\"namespaceName\":\"%s\"}".formatted(stack.name())).then().statusCode(200));
        RedshiftClient redshift = stack.client(RedshiftClient.builder());

        Stack created = stack.create(template(null, lake, namespaceArn, "dev", null, false));
        String arn = output(created, "Ref");
        assertTrue(arn.matches("arn:aws:redshift:us-east-1:000000000000:integration:[0-9a-f-]{36}"), arn);
        assertEquals(arn, output(created, "IntegrationArn"));
        assertTrue(output(created, "CreateTime").matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.000\\d{3}Z"),
                output(created, "CreateTime"));
        Integration integration = integration(redshift, arn);
        assertTrue(integration.integrationName().matches(stack.name() + "-orders-[0-9a-f]{12}"),
                integration.integrationName());
        assertEquals("arn:aws:s3:::" + lake, integration.sourceArn());
        assertEquals(namespaceArn, integration.targetArn());
        assertEquals("active", integration.statusAsString());
        assertEquals(Map.of("env", "dev"), tags(integration));
        redshift.createTags(request -> request.resourceName(arn)
                .tags(Tag.builder().key("manual").value("kept").build()));

        // IntegrationName and Tags are not create-only: the same integration takes the name and the new tag value.
        Stack renamed = stack.update(template(name, lake, namespaceArn, "prod", null, false), "UPDATE_COMPLETE");
        assertEquals(arn, output(renamed, "Ref"));
        assertEquals(output(created, "CreateTime"), output(renamed, "CreateTime"));
        Integration modified = integration(redshift, arn);
        assertEquals(name, modified.integrationName());
        assertEquals(Map.of("env", "prod", "manual", "kept"), tags(modified));

        stack.update(template(name + "-broken", lake, namespaceArn, "broken", null, true), "UPDATE_ROLLBACK_COMPLETE");
        Integration restored = integration(redshift, arn);
        assertEquals(name, restored.integrationName());
        assertEquals(Map.of("env", "prod", "manual", "kept"), tags(restored));

        // KMSKeyId is create-only, but the integration it would replace still joins the bucket to the namespace.
        stack.update(template(name + "-rekeyed", lake, namespaceArn, "prod", "alias/zero-etl", false),
                "UPDATE_ROLLBACK_COMPLETE");
        Integration kept = integration(redshift, arn);
        assertEquals(name, kept.integrationName());
        assertNull(kept.kmsKeyId());
        assertEquals(1, redshift.describeIntegrations(request -> { }).integrations().stream()
                .filter(other -> ("arn:aws:s3:::" + lake).equals(other.sourceArn())).count());

        // SourceArn is create-only: a new one makes a new integration, and the commit deletes the old one.
        Stack replaced = stack.update(template(name + "-2", archive, namespaceArn, "prod", null, false), "UPDATE_COMPLETE");
        String replacement = output(replaced, "Ref");
        assertNotEquals(arn, replacement);
        assertEquals(replacement, output(replaced, "IntegrationArn"));
        Integration second = integration(redshift, replacement);
        assertEquals(name + "-2", second.integrationName());
        assertEquals("arn:aws:s3:::" + archive, second.sourceArn());
        assertEquals(Map.of("env", "prod"), tags(second));
        assertThrows(IntegrationNotFoundException.class, () -> integration(redshift, arn));

        CfnStackWaits.deleteStack(stack.name());

        assertThrows(IntegrationNotFoundException.class, () -> integration(redshift, replacement));
    }

    private static Integration integration(RedshiftClient redshift, String arn) {
        return redshift.describeIntegrations(request -> request.integrationArn(arn)).integrations().getFirst();
    }

    private static Map<String, String> tags(Integration integration) {
        return integration.tags().stream().collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private static String template(String name, String bucket, String namespaceArn, String env, String kmsKeyId,
                                   boolean laterFails) {
        return """
            {
              "Resources": {
                "Orders": {
                  "Type": "AWS::Redshift::Integration",
                  "Properties": {%s
                    "SourceArn": "arn:aws:s3:::%s",
                    "TargetArn": "%s",
                    "Tags": [{"Key": "env", "Value": "%s"}]
                  }
                }%s
              },
              "Outputs": {
                "Ref": {"Value": {"Ref": "Orders"}},
                "IntegrationArn": {"Value": {"Fn::GetAtt": ["Orders", "IntegrationArn"]}},
                "CreateTime": {"Value": {"Fn::GetAtt": ["Orders", "CreateTime"]}}
              }
            }
            """.formatted((name == null ? "" : "\n        \"IntegrationName\": \"" + name + "\",")
                        + (kmsKeyId == null ? "" : "\n        \"KMSKeyId\": \"" + kmsKeyId + "\","),
                bucket, namespaceArn, env, laterFails ? CfnStackWaits.failingResourceAfter("Orders") : "");
    }
}
