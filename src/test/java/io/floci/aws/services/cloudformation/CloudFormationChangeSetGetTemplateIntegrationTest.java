package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.ChangeSetType;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;
import software.amazon.awssdk.services.cloudformation.model.GetTemplateResponse;
import software.amazon.awssdk.services.cloudformation.model.TemplateStage;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class CloudFormationChangeSetGetTemplateIntegrationTest {

    private static final String FIRST_TEMPLATE = """
            Resources:
              FirstQueue:
                Type: AWS::SQS::Queue
            """;
    private static final String SECOND_TEMPLATE = """
            Resources:
              SecondQueue:
                Type: AWS::SQS::Queue
            """;
    private static final String SAM_TEMPLATE = """
            Transform: AWS::Serverless-2016-10-31
            Resources:
              Items:
                Type: AWS::Serverless::SimpleTable
            """;

    private final List<String> stacks = new ArrayList<>();
    private CloudFormationClient cfn;

    @BeforeEach
    void createClient() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "000000000000", Region.US_EAST_1);
    }

    @AfterEach
    void deleteStacks() {
        try (CloudFormationClient client = cfn) {
            for (String stack : stacks) {
                client.deleteStack(request -> request.stackName(stack));
            }
        }
    }

    @Test
    void createChangeSetTemplateIsReturnedBeforeTheStackExists() {
        String stack = newStackName();
        createChangeSet(stack, "first", ChangeSetType.CREATE, FIRST_TEMPLATE);

        GetTemplateResponse response = cfn.getTemplate(request -> request.stackName(stack).changeSetName("first"));

        assertEquals(FIRST_TEMPLATE, response.templateBody());
        assertEquals(List.of(TemplateStage.ORIGINAL, TemplateStage.PROCESSED), response.stagesAvailable());
    }

    @Test
    void updateChangeSetTemplateIsSelectedByArnWhileTheStackKeepsItsOwn() {
        String stack = newStackName();
        CfnStackWaits.createStack(cfn, stack, FIRST_TEMPLATE, "CREATE_COMPLETE");
        String changeSetId = createChangeSet(stack, "second", ChangeSetType.UPDATE, SECOND_TEMPLATE);

        assertEquals(SECOND_TEMPLATE,
                cfn.getTemplate(request -> request.changeSetName(changeSetId)).templateBody());
        assertEquals(SECOND_TEMPLATE, cfn.getTemplate(request -> request.stackName(stack)
                .changeSetName("second").templateStage(TemplateStage.PROCESSED)).templateBody());
        assertEquals(FIRST_TEMPLATE, cfn.getTemplate(request -> request.stackName(stack)).templateBody());
    }

    @Test
    void processedStageOfASamChangeSetIsTheTemplateTheStackDeploys() {
        String stack = newStackName();
        String changeSetId = createChangeSet(stack, "sam", ChangeSetType.CREATE, SAM_TEMPLATE);

        assertEquals(SAM_TEMPLATE, cfn.getTemplate(request -> request.changeSetName(changeSetId)
                .templateStage(TemplateStage.ORIGINAL)).templateBody());
        String processed = cfn.getTemplate(request -> request.changeSetName(changeSetId)
                .templateStage(TemplateStage.PROCESSED)).templateBody();
        assertThat(processed, containsString("AWS::DynamoDB::Table"));
        assertThat(processed, not(containsString("AWS::Serverless::SimpleTable")));

        cfn.executeChangeSet(request -> request.changeSetName(changeSetId));
        CfnStackWaits.awaitStatus(cfn, stack, "CREATE_COMPLETE");
        assertEquals(processed, cfn.getTemplate(request -> request.stackName(stack)
                .templateStage(TemplateStage.PROCESSED)).templateBody());
    }

    @Test
    void unknownChangeSetIsNotFound() {
        String stack = newStackName();
        CfnStackWaits.createStack(cfn, stack, FIRST_TEMPLATE, "CREATE_COMPLETE");

        CloudFormationException e = assertThrows(CloudFormationException.class,
                () -> cfn.getTemplate(request -> request.stackName(stack).changeSetName("missing")));

        assertThat(e.awsErrorDetails().errorCode(), containsString("ChangeSetNotFound"));
    }

    private String newStackName() {
        String stack = "cfn-cs-template-" + UUID.randomUUID();
        stacks.add(stack);
        return stack;
    }

    private String createChangeSet(String stack, String name, ChangeSetType type, String template) {
        return cfn.createChangeSet(request -> request.stackName(stack).changeSetName(name)
                .changeSetType(type).templateBody(template)).id();
    }
}
