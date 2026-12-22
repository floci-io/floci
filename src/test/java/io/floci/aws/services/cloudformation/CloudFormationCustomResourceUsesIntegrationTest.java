package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.route53.Route53Client;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnRequests.physicalIdUnauthenticated;
import static io.floci.aws.testing.CfnStackWaits.awaitStatus;
import static io.floci.aws.testing.QueryRequests.postUnsignedQuery;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A custom resource keeps the physical id of each resource its definition names, through a
 * {@code Ref} or {@code DependsOn}, so a stack can delete it before them once the template no
 * longer names it; a literal it was given is not kept, though another resource may have that name.
 * An update replaces what it keeps, and a rolled-back update gives back what it kept before.
 *
 * <p>The ServiceToken Lambda is mocked, as in {@code CloudFormationCustomResourceRollbackIntegrationTest},
 * and answers by a PUT of its result to the event's {@code ResponseURL}.
 */
@QuarkusTest
class CloudFormationCustomResourceUsesIntegrationTest {

    private static final String SERVICE_TOKEN = "arn:aws:lambda:us-east-1:000000000000:function:uses-probe";
    private static final String USES = "__FlociUsesResource.";

    @InjectMock
    LambdaService lambdaService;

    @Inject
    CloudFormationService cloudFormationService;

    private CustomResourceProbe probe;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void stubHandler() {
        probe = CustomResourceProbe.stub(lambdaService, SERVICE_TOKEN, "uses-probe");
    }

    @Test
    void customResourceReceivesTheHostedZonesAssignedNameServersAsAList() {
        String stack = "cr-zone-servers-" + Long.toString(System.nanoTime(), 36);
        String template = """
                {
                  "Resources": {
                    "Zone": {
                      "Type": "AWS::Route53::HostedZone",
                      "Properties": {"Name": "%s.example."}
                    },
                    "Delegation": {
                      "Type": "Custom::Delegation",
                      "Properties": {
                        "ServiceToken": "%s",
                        "DelegatedZoneNameServers": {"Fn::GetAtt": ["Zone", "NameServers"]}
                      }
                    }
                  }
                }
                """.formatted(stack, SERVICE_TOKEN);
        String stackId = createStack(stack, template);
        try (Route53Client route53 = AwsTestClients.create(Route53Client.builder(), "test", Region.US_EAST_1)) {
            awaitStatus(stackId, "CREATE_COMPLETE");
            JsonNode servers = probe.request("Create").path("ResourceProperties").path("DelegatedZoneNameServers");
            assertTrue(servers.isArray(), servers::toString);
            String zoneId = physicalIdUnauthenticated(stack, "Zone");
            List<String> expected = route53.getHostedZone(request -> request.id(zoneId)).delegationSet().nameServers();
            assertFalse(expected.isEmpty());
            assertEquals(expected, servers.valueStream().map(JsonNode::asString).toList());
        } finally {
            deleteStack(stack);
            awaitStatus(stackId, "DELETE_COMPLETE");
        }
    }

    @Test
    void aCustomResourceKeepsWhatItsDefinitionNamesAndNotItsLiterals() {
        String stack = "cr-uses-" + Long.toString(System.nanoTime(), 36);
        String stackId = createStack(stack, template(stack, "Data", ""));
        awaitStatus(stackId, "CREATE_COMPLETE");

        Map<String, String> kept = attributes(stack);
        assertEquals(stack + "-data", kept.get(USES + "Data"), kept::toString);
        assertEquals(physicalIdUnauthenticated(stack, "Queue"), kept.get(USES + "Queue"), kept::toString);
        assertFalse(kept.containsValue(stack + ".example.com"), kept::toString);

        updateStack(stack, template(stack, "Archive", ""));
        awaitStatus(stackId, "UPDATE_COMPLETE");

        kept = attributes(stack);
        assertEquals(stack + "-archive", kept.get(USES + "Archive"), kept::toString);
        assertNull(kept.get(USES + "Data"), kept::toString);
        deleteStack(stack);
        awaitStatus(stackId, "DELETE_COMPLETE");
    }

    @Test
    void aRolledBackUpdateGivesACustomResourceBackWhatItKeptBefore() {
        String stack = "cr-uses-rollback-" + Long.toString(System.nanoTime(), 36);
        String stackId = createStack(stack, template(stack, "Data", ""));
        awaitStatus(stackId, "CREATE_COMPLETE");

        String failingBucket = """
                ,
                "Bad": {"Type": "AWS::S3::Bucket", "DependsOn": "Emptier", "Properties": {"BucketName": "bad/name"}}""";
        updateStack(stack, template(stack, "Archive", failingBucket));
        awaitStatus(stackId, "UPDATE_ROLLBACK_COMPLETE");

        Map<String, String> kept = attributes(stack);
        assertEquals(stack + "-data", kept.get(USES + "Data"), kept::toString);
        assertNull(kept.get(USES + "Archive"), kept::toString);
        deleteStack(stack);
        awaitStatus(stackId, "DELETE_COMPLETE");
    }

    /**
     * An update that changes only a custom resource's {@code DependsOn} does not re-provision it,
     * yet once the update commits it keeps the resource it now depends on.
     */
    @Test
    void aCommittedUpdateKeepsADependsOnAddedAlone() {
        String stack = "cr-uses-dependson-" + Long.toString(System.nanoTime(), 36);
        String stackId = createStack(stack, template(stack, "Data", ""));
        awaitStatus(stackId, "CREATE_COMPLETE");

        updateStack(stack, dependsOnArchive(template(stack, "Data", extraQueue(stack))));
        awaitStatus(stackId, "UPDATE_COMPLETE");

        Map<String, String> kept = attributes(stack);
        assertEquals(stack + "-archive", kept.get(USES + "Archive"), kept::toString);
        assertEquals(stack + "-data", kept.get(USES + "Data"), kept::toString);
        deleteStack(stack);
        awaitStatus(stackId, "DELETE_COMPLETE");
    }

    /** The same change in an update that rolls back leaves what the custom resource kept before. */
    @Test
    void aRolledBackUpdateKeepsNoDependsOnAddedAlone() {
        String stack = "cr-uses-dependson-rollback-" + Long.toString(System.nanoTime(), 36);
        String stackId = createStack(stack, template(stack, "Data", ""));
        awaitStatus(stackId, "CREATE_COMPLETE");

        String failingBucket = """
                ,
                "Bad": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "bad/name"}}""";
        updateStack(stack, dependsOnArchive(template(stack, "Data", failingBucket)));
        awaitStatus(stackId, "UPDATE_ROLLBACK_COMPLETE");

        Map<String, String> kept = attributes(stack);
        assertNull(kept.get(USES + "Archive"), kept::toString);
        assertEquals(stack + "-data", kept.get(USES + "Data"), kept::toString);
        deleteStack(stack);
        awaitStatus(stackId, "DELETE_COMPLETE");
    }

    /** The template with the custom resource depending on the Archive bucket as well as the queue. */
    private static String dependsOnArchive(String template) {
        return template.replace("\"DependsOn\": \"Queue\"", "\"DependsOn\": [\"Queue\", \"Archive\"]");
    }

    /** An unrelated queue an update adds, so the update has something to do besides the DependsOn. */
    private static String extraQueue(String stack) {
        return """
                ,
                "Extra": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "%s-extra"}}""".formatted(stack);
    }

    /** Two buckets and a queue, and a custom resource that uses the queue and the bucket named {@code target}. */
    private static String template(String stack, String target, String extraResources) {
        return """
                {
                  "Resources": {
                    "Data": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "%1$s-data"}},
                    "Archive": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "%1$s-archive"}},
                    "Queue": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "%1$s-queue"}},
                    "Emptier": {
                      "Type": "Custom::EmptyBucket",
                      "DependsOn": "Queue",
                      "Properties": {
                        "ServiceToken": "%2$s",
                        "BucketName": {"Ref": "%3$s"},
                        "Domain": "%1$s.example.com"
                      }
                    }%4$s
                  }
                }
                """.formatted(stack, SERVICE_TOKEN, target, extraResources);
    }

    private Map<String, String> attributes(String stack) {
        return cloudFormationService.describeStacks(stack, "us-east-1").getFirst()
                .getResources().get("Emptier").getAttributes();
    }

    private static String createStack(String stackName, String template) {
        String xml = postUnsignedQuery(Map.of(
                "Action", "CreateStack", "StackName", stackName, "TemplateBody", template));
        return XmlParser.extractFirst(xml, "StackId", null);
    }

    private static void updateStack(String stackName, String template) {
        postUnsignedQuery(Map.of("Action", "UpdateStack", "StackName", stackName, "TemplateBody", template));
    }

    private static void deleteStack(String stackName) {
        postUnsignedQuery(Map.of("Action", "DeleteStack", "StackName", stackName));
    }
}
