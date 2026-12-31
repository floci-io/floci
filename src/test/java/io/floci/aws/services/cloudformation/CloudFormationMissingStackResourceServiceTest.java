package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.describeStackResource;
import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.missingStackResourceMessage;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.assertError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/** DescribeStackResource for a logical id the stack does not have. */
class CloudFormationMissingStackResourceServiceTest {

    private static final String STACK = "missing-resource";
    private static final String REGION = "us-east-1";
    private static final String KEPT = "\"Kept\":{\"Type\":\"AWS::Logs::LogGroup\"}";
    private static final String DROPPED = "\"Dropped\":{\"Type\":\"AWS::Logs::LogGroup\"}";

    private CloudFormationService service;
    private String stackId;

    @BeforeEach
    void createStack() throws Exception {
        service = CloudFormationServiceFixture.create(
                CfnProvisionerFixture.builder().logs(mock(CloudWatchLogsService.class)).build());
        CloudFormationServiceFixture.deploy(service, STACK, "CREATE",
                "{\"Resources\":{" + KEPT + "," + DROPPED + "}}");
        stackId = CloudFormationServiceFixture.stack(service, STACK).getStackId();
        assertFound(STACK, "Dropped");
    }

    @AfterEach
    void stopService() {
        service.stop();
    }

    @Test
    void theMessageNamesTheStackAsTheRequestDid() {
        assertMissing(STACK, "Absent");
        assertMissing(stackId, "Absent");
    }

    @Test
    void logicalIdsAreCaseSensitive() {
        assertMissing(STACK, "kept");
    }

    @Test
    void aResourceAnUpdateRemovedIsMissing() throws Exception {
        CloudFormationServiceFixture.deploy(service, STACK, "UPDATE", "{\"Resources\":{" + KEPT + "}}");

        assertMissing(STACK, "Dropped");
        assertFound(STACK, "Kept");
    }

    private void assertFound(String stackName, String logicalId) {
        try (Response response = describeStackResource(service, stackName, logicalId, REGION)) {
            assertEquals(200, response.getStatus(), String.valueOf(response.getEntity()));
        }
    }

    private void assertMissing(String stackName, String logicalId) {
        try (Response response = describeStackResource(service, stackName, logicalId, REGION)) {
            assertError(response, "ValidationError", missingStackResourceMessage(logicalId, stackName));
        }
    }
}
