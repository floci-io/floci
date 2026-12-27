package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.describeStackResourceMissingStackMessage;
import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.stackResourcesMissingStackMessage;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.assertError;
import static org.mockito.Mockito.mock;

/**
 * How the stack resource reads refuse a stack selection. The wording differs per operation: only
 * DescribeStackResource quotes the name of a missing stack.
 */
class CloudFormationStackResourceRefusalServiceTest {

    private static final String STACK = "refusals";
    private static final String MISSING = "never-created";
    private static final String MISSING_ID = "arn:aws:cloudformation:us-east-1:000000000000:stack/never-created/"
            + "00000000-0000-0000-0000-000000000000";
    private static final String REGION = "us-east-1";
    private static final String EITHER = "Either StackName or PhysicalResourceId must be specified.";

    private CloudFormationService service;

    @BeforeEach
    void createStack() throws Exception {
        service = CloudFormationServiceFixture.create(
                CfnProvisionerFixture.builder().logs(mock(CloudWatchLogsService.class)).build());
        CloudFormationServiceFixture.deploy(service, STACK, "CREATE",
                "{\"Resources\":{\"Group\":{\"Type\":\"AWS::Logs::LogGroup\"}}}");
    }

    @AfterEach
    void stopService() {
        service.stop();
    }

    @Test
    void describeStackResourcesTakesExactlyOneOfStackNameAndPhysicalResourceId() {
        String physicalId = CloudFormationServiceFixture.stack(service, STACK).getResources().get("Group")
                .getPhysicalId();

        assertRefused("DescribeStackResources", Map.of("StackName", STACK, "PhysicalResourceId", physicalId), EITHER);
        assertRefused("DescribeStackResources", Map.of(), EITHER);
    }

    @Test
    void describeStackResourceQuotesAMissingStack() {
        for (String stack : new String[] {MISSING, MISSING_ID}) {
            assertRefused("DescribeStackResource", Map.of("StackName", stack, "LogicalResourceId", "Group"),
                    describeStackResourceMissingStackMessage(stack));
        }
    }

    @Test
    void thePluralReadsNameAMissingStackById() {
        for (String action : new String[] {"DescribeStackResources", "ListStackResources"}) {
            assertRefused(action, Map.of("StackName", MISSING), stackResourcesMissingStackMessage(MISSING));
        }
    }

    private void assertRefused(String action, Map<String, String> params, String message) {
        try (Response response = CloudFormationServiceFixture.query(service, action, params, REGION)) {
            assertError(response, "ValidationError", message);
        }
    }
}
