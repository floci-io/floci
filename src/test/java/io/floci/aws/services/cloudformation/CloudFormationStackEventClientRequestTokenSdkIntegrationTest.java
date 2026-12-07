package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code DescribeStackEvents} returns the {@code ClientRequestToken} of the operation that caused
 * each event, and none when the operation was given no token.
 */
@QuarkusTest
class CloudFormationStackEventClientRequestTokenSdkIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {"Q": {"Type": "AWS::SQS::Queue"}}}
            """;

    private CloudFormationClient cfn;
    private String stackName;

    @BeforeEach
    void setUp() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        stackName = "cfn-evtoken-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @AfterEach
    void tearDown() {
        CfnStackWaits.deleteStack(cfn, stackName);
        cfn.close();
    }

    @Test
    void everyEventOfACreateCarriesTheCreateToken() {
        String token = "create-" + UUID.randomUUID();
        cfn.createStack(request -> request.stackName(stackName).templateBody(TEMPLATE)
                .clientRequestToken(token));
        CfnStackWaits.awaitTerminal(stackName);

        List<StackEvent> events = operationEvents();

        assertFalse(events.isEmpty());
        for (StackEvent event : events) {
            assertEquals(token, event.clientRequestToken(), event.resourceStatusAsString());
        }
    }

    @Test
    void anUpdateStampsItsOwnTokenAndLeavesTheCreateEventsAlone() {
        String createToken = "create-" + UUID.randomUUID();
        String updateToken = "update-" + UUID.randomUUID();
        cfn.createStack(request -> request.stackName(stackName).templateBody(TEMPLATE)
                .clientRequestToken(createToken));
        CfnStackWaits.awaitTerminal(stackName);
        int createEvents = operationEvents().size();

        cfn.updateStack(request -> request.stackName(stackName)
                .templateBody(TEMPLATE.replace("}}}", "}, \"T\": {\"Type\": \"AWS::SNS::Topic\"}}}"))
                .clientRequestToken(updateToken));
        CfnStackWaits.awaitTerminal(stackName);

        List<StackEvent> events = operationEvents();
        long updateTokened = events.stream().filter(e -> updateToken.equals(e.clientRequestToken())).count();
        long createTokened = events.stream().filter(e -> createToken.equals(e.clientRequestToken())).count();

        assertTrue(updateTokened > 0);
        assertEquals(createEvents, createTokened);
    }

    @Test
    void anOperationWithoutATokenLeavesTheFieldUnset() {
        cfn.createStack(request -> request.stackName(stackName).templateBody(TEMPLATE));
        CfnStackWaits.awaitTerminal(stackName);

        for (StackEvent event : cfn.describeStackEvents(request -> request.stackName(stackName)).stackEvents()) {
            assertNull(event.clientRequestToken());
        }
    }

    /** The events an operation caused: the REVIEW_IN_PROGRESS a new stack starts in is not one. */
    private List<StackEvent> operationEvents() {
        return cfn.describeStackEvents(request -> request.stackName(stackName)).stackEvents().stream()
                .filter(event -> !"REVIEW_IN_PROGRESS".equals(event.resourceStatusAsString()))
                .toList();
    }
}
