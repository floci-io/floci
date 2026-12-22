package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Change;
import software.amazon.awssdk.services.cloudformation.model.ChangeSetType;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;
import software.amazon.awssdk.services.cloudformation.model.CreateChangeSetResponse;
import software.amazon.awssdk.services.cloudformation.model.DescribeChangeSetResponse;
import software.amazon.awssdk.services.cloudformation.model.ResourceStatus;
import software.amazon.awssdk.services.cloudformation.model.StackResourceSummary;
import software.amazon.awssdk.services.cloudformation.model.TemplateStage;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationChangeSetIncludeIntegrationTest {

    private static final String KEY = "resources.json";
    private final String name = "cfn-include-" + UUID.randomUUID();
    private final String template = """
            Resources:
              Fn::Transform:
                Name: AWS::Include
                Parameters:
                  Location: s3://%s/%s
            """.formatted(name, KEY);
    private CloudFormationClient cfn;
    private S3Client s3;
    private String stackId;

    @BeforeEach
    void createBucket() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "000000000000", Region.US_EAST_1);
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "000000000000", Region.US_EAST_1);
        s3.createBucket(request -> request.bucket(name));
    }

    @AfterEach
    void deleteResources() {
        try (CloudFormationClient stacks = cfn; S3Client buckets = s3) {
            assertAll(() -> {
                if (stackId != null) {
                    stacks.deleteStack(request -> request.stackName(stackId));
                    CfnStackWaits.awaitStatus(stacks, stackId, "DELETE_COMPLETE");
                }
            }, () -> {
                buckets.deleteObject(request -> request.bucket(name).key(KEY));
                buckets.deleteBucket(request -> request.bucket(name));
            });
        }
    }

    @Test
    void previewAndExecutionKeepTheSnippetFromEachChangeSet() {
        putSnippet("FirstQueue");
        String create = createChangeSet(ChangeSetType.CREATE);
        assertEquals(Set.of("Add FirstQueue"), preview(create));
        putSnippet("SecondQueue");
        assertEquals(Set.of("Add FirstQueue"), preview(create));
        execute(create, "CREATE_COMPLETE", "FirstQueue");

        String update = createChangeSet(ChangeSetType.UPDATE);
        s3.deleteObject(request -> request.bucket(name).key(KEY));
        assertEquals(Set.of("Remove FirstQueue", "Add SecondQueue"), preview(update));
        execute(update, "UPDATE_COMPLETE", "SecondQueue");
    }

    @Test
    void previousTemplateKeepsTheSnippetReadForTheUpdateChangeSet() {
        putSnippet("DeployedQueue");
        execute(createChangeSet(ChangeSetType.CREATE), "CREATE_COMPLETE", "DeployedQueue");

        putSnippet("PreviewQueue");
        String update = cfn.createChangeSet(request -> request.stackName(stackId)
                .changeSetName("previous-template").changeSetType(ChangeSetType.UPDATE)
                .usePreviousTemplate(true)).id();
        Set<String> planned = Set.of("Remove DeployedQueue", "Add PreviewQueue");
        assertEquals(planned, preview(update));

        putSnippet("LaterQueue");
        assertEquals(planned, preview(update));
        execute(update, "UPDATE_COMPLETE", "PreviewQueue");
    }

    @Test
    void updateChecksDependsOnFromTheCurrentSnippetBeforeReportingNoChanges() {
        putSnippet("Queue");
        execute(createChangeSet(ChangeSetType.CREATE), "CREATE_COMPLETE", "Queue");
        String invalid = """
                {"Queue": {"Type": "AWS::SQS::Queue", "DependsOn": "Missing"}}
                """;
        s3.putObject(request -> request.bucket(name).key(KEY), RequestBody.fromString(invalid));

        CloudFormationException error = assertThrows(CloudFormationException.class,
                () -> cfn.updateStack(request -> request.stackName(stackId).usePreviousTemplate(true)));

        assertEquals("ValidationError", error.awsErrorDetails().errorCode());
        assertEquals("Template format error: Unresolved resource dependencies [Missing] in the Resources block of the template",
                error.awsErrorDetails().errorMessage());
        assertEquals("CREATE_COMPLETE", cfn.describeStacks(request -> request.stackName(stackId))
                .stacks().getFirst().stackStatusAsString());
    }

    @Test
    void anUnreadableSnippetFailsTheChangeSetBeforeItCanExecute() {
        String changeSet = createChangeSet(ChangeSetType.CREATE);
        DescribeChangeSetResponse failed = cfn.describeChangeSet(request -> request.changeSetName(changeSet));
        assertEquals("FAILED", failed.statusAsString());
        assertEquals("UNAVAILABLE", failed.executionStatusAsString());
        assertTrue(failed.statusReason().contains("s3://" + name + "/" + KEY), failed::statusReason);
        putSnippet("LateQueue");
        CloudFormationException error = assertThrows(CloudFormationException.class,
                () -> cfn.executeChangeSet(request -> request.changeSetName(changeSet)));
        assertEquals("InvalidChangeSetStatus", error.awsErrorDetails().errorCode());
    }

    private void putSnippet(String logicalId) {
        String body = """
                {
                  "%s": {"Type": "AWS::SQS::Queue"}
                }
                """.formatted(logicalId);
        s3.putObject(request -> request.bucket(name).key(KEY), RequestBody.fromString(body));
    }

    private String createChangeSet(ChangeSetType type) {
        CreateChangeSetResponse created = cfn.createChangeSet(request -> request.stackName(name)
                .changeSetName("preview-" + type).changeSetType(type).templateBody(template));
        stackId = created.stackId();
        return created.id();
    }

    private Set<String> preview(String changeSet) {
        return cfn.describeChangeSet(request -> request.changeSetName(changeSet)).changes().stream()
                .map(Change::resourceChange)
                .map(resource -> resource.actionAsString() + " " + resource.logicalResourceId())
                .collect(Collectors.toSet());
    }

    private void execute(String changeSet, String expectedStatus, String expectedResource) {
        String planned = cfn.getTemplate(request -> request.changeSetName(changeSet)
                .templateStage(TemplateStage.PROCESSED)).templateBody();
        cfn.executeChangeSet(request -> request.changeSetName(changeSet));
        CfnStackWaits.awaitStatus(cfn, stackId, expectedStatus);
        Set<String> deployed = cfn.listStackResources(request -> request.stackName(stackId)).stackResourceSummaries()
                .stream().filter(resource -> resource.resourceStatus() != ResourceStatus.DELETE_COMPLETE)
                .map(StackResourceSummary::logicalResourceId).collect(Collectors.toSet());
        assertEquals(Set.of(expectedResource), deployed);
        assertEquals(template, cfn.getTemplate(request -> request.stackName(stackId)
                .templateStage(TemplateStage.ORIGINAL)).templateBody());
        String processed = cfn.getTemplate(request -> request.stackName(stackId)
                .templateStage(TemplateStage.PROCESSED)).templateBody();
        Set<String> processedResources = Set.copyOf(JacksonConfig.jsonMapper().readTree(processed)
                .path("Resources").propertyNames());
        assertEquals(Set.of(expectedResource), processedResources);
        assertEquals(planned, processed);
    }
}
