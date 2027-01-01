package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.ApiGatewayServiceFixture;
import io.floci.aws.services.apigateway.model.Stage;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayRestApiCfnProvisioner;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.deploy;
import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.stack;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/**
 * What the real stack engine does with a REST API's stage that is there already: an {@code AWS::ApiGateway::Stage}
 * leaves it alone, and the {@code StageName} of an {@code AWS::ApiGateway::Deployment} points it at the deployment.
 */
class CloudFormationRestApiStageServiceTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String STACK = "rest-api";

    private ApiGatewayService apiGateway;
    private CloudFormationService cfn;
    private String apiId;

    @BeforeEach
    void setUp() {
        apiGateway = spy(ApiGatewayServiceFixture.service(new InMemoryStorageFactory(ACCOUNT)));
        cfn = CloudFormationServiceFixture.create(
                new ApiGatewayRestApiCfnProvisioner(apiGateway, mock(S3Service.class), JacksonConfig.jsonMapper()));
        apiId = apiGateway.createRestApi(REGION, Map.of("name", "orders")).getId();
    }

    @Test
    void aStackCreateLeavesAStageMadeOutsideTheStackAlone() throws Exception {
        createOutsideStage();

        run("CREATE", stage("Prod", "prod", apiId) + stage("Beta", "beta", apiId) + "    DependsOn: Prod\n",
                "ROLLBACK_COMPLETE");

        assertRefused("Beta");
        assertOutsideStageUntouched();
        assertEquals(List.of("beta"), stageNames(apiId));

        deleteStack();

        assertOutsideStageUntouched();
    }

    @Test
    void anUpdateThatAddsOrRenamesToAStageMadeOutsideTheStackLeavesItAlone() throws Exception {
        createOutsideStage();
        run("CREATE", stage("Prod", "prod", apiId), "CREATE_COMPLETE");

        run("UPDATE", stage("Prod", "prod", apiId) + stage("Beta", "beta", apiId), "UPDATE_ROLLBACK_COMPLETE");

        assertRefused("Beta");
        assertOutsideStageUntouched();

        run("UPDATE", stage("Prod", "beta", apiId), "UPDATE_ROLLBACK_COMPLETE");

        assertRefused("Prod");
        assertOutsideStageUntouched();
        assertEquals(List.of("beta", "prod"), stageNames(apiId));

        deleteStack();

        assertOutsideStageUntouched();
        assertEquals(List.of("beta"), stageNames(apiId));
    }

    @Test
    void anUpdateThatMovesAStageToAnApiWithOneOfThatNameLeavesBothAlone() throws Exception {
        createOutsideStage();
        String stackApi = apiGateway.createRestApi(REGION, Map.of("name", "stacked")).getId();
        run("CREATE", stage("Beta", "beta", stackApi), "CREATE_COMPLETE");

        run("UPDATE", stage("Beta", "beta", apiId), "UPDATE_ROLLBACK_COMPLETE");

        assertRefused("Beta");
        assertOutsideStageUntouched();
        assertEquals(List.of("beta"), stageNames(stackApi));

        deleteStack();

        assertOutsideStageUntouched();
        assertEquals(List.of(), stageNames(stackApi));
    }

    @Test
    void aStageNamedAsTheOneADeploymentOfItsStackMadeIsRefused() throws Exception {
        run("CREATE", deployment("Deployment", "beta", "") + stage("Beta", "beta", apiId)
                + "    DependsOn: Deployment\n", "ROLLBACK_COMPLETE");

        assertRefused("Beta");
    }

    @Test
    void aNewDeploymentWithTheSameStageNameRepointsTheStageAndKeepsItsSettings() throws Exception {
        run("CREATE", deployment("Deployment1", "live", "{Description: first, Variables: {color: blue, size: s}}"), "CREATE_COMPLETE");
        Stage first = apiGateway.getStage(REGION, apiId, "live");
        String firstDeployment = first.getDeploymentId();
        apiGateway.tagStage(REGION, apiId, "live", Map.of("team", "blue"));

        run("UPDATE", deployment("Deployment2", "live", "{Description: second, Variables: {color: red}}"),
                "UPDATE_COMPLETE");

        Stage repointed = apiGateway.getStage(REGION, apiId, "live");
        assertEquals(stack(cfn, STACK).getResources().get("Deployment2").getPhysicalId(), repointed.getDeploymentId());
        assertNotEquals(firstDeployment, repointed.getDeploymentId());
        assertEquals("second", repointed.getDescription());
        assertEquals(Map.of("color", "red"), repointed.getVariables());
        assertEquals(Map.of("team", "blue"), repointed.getTags());

        run("UPDATE", deployment("Deployment3", "live", ""), "UPDATE_COMPLETE");

        Stage kept = apiGateway.getStage(REGION, apiId, "live");
        assertEquals(stack(cfn, STACK).getResources().get("Deployment3").getPhysicalId(), kept.getDeploymentId());
        assertEquals("second", kept.getDescription());
        assertEquals(Map.of("color", "red"), kept.getVariables());
    }

    @Test
    void aChangedStageDescriptionOfTheSameDeploymentReachesItsStage() throws Exception {
        run("CREATE", deployment("Deployment", "live", "{Description: first}"), "CREATE_COMPLETE");

        run("UPDATE", deployment("Deployment", "live", "{Description: second}"), "UPDATE_COMPLETE");

        Stage updated = apiGateway.getStage(REGION, apiId, "live");
        assertEquals("second", updated.getDescription());
        assertEquals(stack(cfn, STACK).getResources().get("Deployment").getPhysicalId(), updated.getDeploymentId());
    }

    @Test
    void aDeploymentWhoseStageSettingsAreRefusedLeavesTheStageOnItsDeployment() throws Exception {
        createOutsideStage();
        int deployments = apiGateway.getDeployments(REGION, apiId).size();

        run("CREATE", deployment("Deployment", "beta", "{Description: taken, DocumentationVersion: none}"),
                "ROLLBACK_COMPLETE");

        assertOutsideStageUntouched();
        assertEquals(deployments, apiGateway.getDeployments(REGION, apiId).size());
    }

    /** The stage {@code beta}, made through the API and not by a stack. */
    private void createOutsideStage() {
        apiGateway.createStage(REGION, apiId, Map.of("stageName", "beta", "deploymentId", "outside-deployment",
                "description", "outside", "variables", Map.of("color", "blue")));
    }

    private void assertOutsideStageUntouched() {
        Stage kept = apiGateway.getStage(REGION, apiId, "beta");
        assertEquals("outside-deployment", kept.getDeploymentId());
        assertEquals("outside", kept.getDescription());
        assertEquals(Map.of("color", "blue"), kept.getVariables());
        verify(apiGateway, never()).deleteStage(REGION, apiId, "beta");
    }

    private void assertRefused(String logicalId) {
        List<String> reasons = cfn.describeStackEvents(STACK, REGION).stream()
                .filter(event -> logicalId.equals(event.getLogicalResourceId()))
                .filter(event -> event.getResourceStatus().endsWith("_FAILED"))
                .map(StackEvent::getResourceStatusReason).toList();
        assertEquals(List.of("Resource of type 'AWS::ApiGateway::Stage' with identifier 'RestApiId: " + apiId
                + " StageName: beta' already exists."), reasons);
    }

    private void run(String type, String resources, String expectedStatus) throws Exception {
        deploy(cfn, STACK, type, "Resources:\n" + resources);
        assertEquals(expectedStatus, stack(cfn, STACK).getStatus(), stack(cfn, STACK).getStatusReason());
    }

    private void deleteStack() throws Exception {
        Stack deleted = stack(cfn, STACK);
        cfn.deleteStack(STACK, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals("DELETE_COMPLETE", deleted.getStatus(), deleted.getStatusReason());
    }

    private List<String> stageNames(String api) {
        return apiGateway.getStages(REGION, api).stream().map(Stage::getStageName).sorted().toList();
    }

    /** The ids are quoted because YAML reads one like {@code 983240e897} as a number. */
    private static String stage(String logicalId, String name, String api) {
        return """
                  %s:
                    Type: AWS::ApiGateway::Stage
                    Properties: {RestApiId: "%s", StageName: %s, DeploymentId: stack-deployment}
                """.formatted(logicalId, api, name);
    }

    private String deployment(String logicalId, String stageName, String stageDescription) {
        return """
                  %s:
                    Type: AWS::ApiGateway::Deployment
                    Properties: {RestApiId: "%s", StageName: %s%s}
                """.formatted(logicalId, apiId, stageName,
                stageDescription.isEmpty() ? "" : ", StageDescription: " + stageDescription);
    }
}
