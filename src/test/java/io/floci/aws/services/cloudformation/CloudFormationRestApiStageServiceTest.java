package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.ApiGatewayServiceFixture;
import io.floci.aws.services.apigateway.model.Stage;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayRestApiCfnProvisioner;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.assertRefused;
import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.deleteStack;
import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.run;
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
    private String outsideDeployment;

    @BeforeEach
    void setUp() {
        apiGateway = spy(ApiGatewayServiceFixture.service(new InMemoryStorageFactory(ACCOUNT)));
        cfn = CloudFormationServiceFixture.create(
                new ApiGatewayRestApiCfnProvisioner(apiGateway, mock(S3Service.class), JacksonConfig.jsonMapper()));
        apiId = apiGateway.createRestApi(REGION, Map.of("name", "orders")).getId();
        outsideDeployment = ApiGatewayServiceFixture.deploy(apiGateway, REGION, apiId);
    }

    @Test
    void aStackCreateLeavesAStageMadeOutsideTheStackAlone() throws Exception {
        createOutsideStage();

        run(cfn, STACK, "CREATE", stage("Prod", "prod", apiId) + stage("Beta", "beta", apiId) + "    DependsOn: Prod\n",
                "ROLLBACK_COMPLETE");

        assertRefused(cfn, STACK, "Beta", betaExists());
        assertOutsideStageUntouched();
        assertEquals(List.of("beta"), stageNames(apiId));

        deleteStack(cfn, STACK);

        assertOutsideStageUntouched();
    }

    @Test
    void anUpdateThatAddsOrRenamesToAStageMadeOutsideTheStackLeavesItAlone() throws Exception {
        createOutsideStage();
        run(cfn, STACK, "CREATE", stage("Prod", "prod", apiId), "CREATE_COMPLETE");

        run(cfn, STACK, "UPDATE", stage("Prod", "prod", apiId) + stage("Beta", "beta", apiId),
                "UPDATE_ROLLBACK_COMPLETE");

        assertRefused(cfn, STACK, "Beta", betaExists());
        assertOutsideStageUntouched();

        run(cfn, STACK, "UPDATE", stage("Prod", "beta", apiId), "UPDATE_ROLLBACK_COMPLETE");

        assertRefused(cfn, STACK, "Prod", betaExists());
        assertOutsideStageUntouched();
        assertEquals(List.of("beta", "prod"), stageNames(apiId));

        deleteStack(cfn, STACK);

        assertOutsideStageUntouched();
        assertEquals(List.of("beta"), stageNames(apiId));
    }

    @Test
    void anUpdateThatMovesAStageToAnApiWithOneOfThatNameLeavesBothAlone() throws Exception {
        createOutsideStage();
        String stackApi = apiGateway.createRestApi(REGION, Map.of("name", "stacked")).getId();
        ApiGatewayServiceFixture.deploy(apiGateway, REGION, stackApi);
        run(cfn, STACK, "CREATE", stage("Beta", "beta", stackApi), "CREATE_COMPLETE");

        run(cfn, STACK, "UPDATE", stage("Beta", "beta", apiId), "UPDATE_ROLLBACK_COMPLETE");

        assertRefused(cfn, STACK, "Beta", betaExists());
        assertOutsideStageUntouched();
        assertEquals(List.of("beta"), stageNames(stackApi));

        deleteStack(cfn, STACK);

        assertOutsideStageUntouched();
        assertEquals(List.of(), stageNames(stackApi));
    }

    @Test
    void aStageNamedAsTheOneADeploymentOfItsStackMadeIsRefused() throws Exception {
        run(cfn, STACK, "CREATE", deployment("Deployment", "beta", "") + stage("Beta", "beta", apiId)
                + "    DependsOn: Deployment\n", "ROLLBACK_COMPLETE");

        assertRefused(cfn, STACK, "Beta", betaExists());
    }

    @Test
    void aNewDeploymentWithTheSameStageNameRepointsTheStageAndKeepsItsSettings() throws Exception {
        run(cfn, STACK, "CREATE", deployment("Deployment1", "live",
                "{Description: first, Variables: {color: blue, size: s}}"), "CREATE_COMPLETE");
        Stage first = apiGateway.getStage(REGION, apiId, "live");
        String firstDeployment = first.getDeploymentId();
        apiGateway.tagStage(REGION, apiId, "live", Map.of("team", "blue"));

        run(cfn, STACK, "UPDATE", deployment("Deployment2", "live", "{Description: second, Variables: {color: red}}"),
                "UPDATE_COMPLETE");

        Stage repointed = apiGateway.getStage(REGION, apiId, "live");
        assertEquals(stack(cfn, STACK).getResources().get("Deployment2").getPhysicalId(), repointed.getDeploymentId());
        assertNotEquals(firstDeployment, repointed.getDeploymentId());
        assertEquals("second", repointed.getDescription());
        assertEquals(Map.of("color", "red"), repointed.getVariables());
        assertEquals(Map.of("team", "blue"), repointed.getTags());

        run(cfn, STACK, "UPDATE", deployment("Deployment3", "live", ""), "UPDATE_COMPLETE");

        Stage kept = apiGateway.getStage(REGION, apiId, "live");
        assertEquals(stack(cfn, STACK).getResources().get("Deployment3").getPhysicalId(), kept.getDeploymentId());
        assertEquals("second", kept.getDescription());
        assertEquals(Map.of("color", "red"), kept.getVariables());
    }

    @Test
    void aChangedStageDescriptionOfTheSameDeploymentReachesItsStage() throws Exception {
        run(cfn, STACK, "CREATE", deployment("Deployment", "live", "{Description: first}"), "CREATE_COMPLETE");

        run(cfn, STACK, "UPDATE", deployment("Deployment", "live", "{Description: second}"), "UPDATE_COMPLETE");

        Stage updated = apiGateway.getStage(REGION, apiId, "live");
        assertEquals("second", updated.getDescription());
        assertEquals(stack(cfn, STACK).getResources().get("Deployment").getPhysicalId(), updated.getDeploymentId());
    }

    @Test
    void aDeploymentWhoseStageSettingsAreRefusedLeavesTheStageOnItsDeployment() throws Exception {
        createOutsideStage();
        int deployments = apiGateway.getDeployments(REGION, apiId).size();

        run(cfn, STACK, "CREATE", deployment("Deployment", "beta", "{Description: taken, DocumentationVersion: none}"),
                "ROLLBACK_COMPLETE");

        assertOutsideStageUntouched();
        assertEquals(deployments, apiGateway.getDeployments(REGION, apiId).size());
    }

    @Test
    void aStageOnADeploymentItsApiDoesNotHaveFailsAndIsNotMade() throws Exception {
        String other = apiGateway.createRestApi(REGION, Map.of("name", "other")).getId();
        String otherDeployment = ApiGatewayServiceFixture.deploy(apiGateway, REGION, other);

        run(cfn, STACK, "CREATE", stage("Prod", "prod", apiId, otherDeployment), "ROLLBACK_COMPLETE");

        assertRefused(cfn, STACK, "Prod", "Deployment id does not exist");
        assertEquals(List.of(), stageNames(apiId));
        deleteStack(cfn, STACK);

        run(cfn, STACK, "CREATE", stage("Prod", "prod", apiId), "CREATE_COMPLETE");

        run(cfn, STACK, "UPDATE", stage("Prod", "beta", apiId, otherDeployment), "UPDATE_ROLLBACK_COMPLETE");

        assertRefused(cfn, STACK, "Prod", "Deployment id does not exist");
        assertEquals(List.of("prod"), stageNames(apiId));
        assertEquals(outsideDeployment, apiGateway.getStage(REGION, apiId, "prod").getDeploymentId());
    }

    /** The stage {@code beta}, made through the API and not by a stack. */
    private void createOutsideStage() {
        apiGateway.createStage(REGION, apiId, Map.of("stageName", "beta", "deploymentId", outsideDeployment,
                "description", "outside", "variables", Map.of("color", "blue")));
    }

    private void assertOutsideStageUntouched() {
        Stage kept = apiGateway.getStage(REGION, apiId, "beta");
        assertEquals(outsideDeployment, kept.getDeploymentId());
        assertEquals("outside", kept.getDescription());
        assertEquals(Map.of("color", "blue"), kept.getVariables());
        verify(apiGateway, never()).deleteStage(REGION, apiId, "beta");
    }

    /** The refusal of a second stage {@code beta} on the API made outside the stack. */
    private String betaExists() {
        return "Resource of type 'AWS::ApiGateway::Stage' with identifier 'RestApiId: " + apiId
                + " StageName: beta' already exists.";
    }

    private List<String> stageNames(String api) {
        return apiGateway.getStages(REGION, api).stream().map(Stage::getStageName).sorted().toList();
    }

    /** The ids are quoted because YAML reads one like {@code 983240e897} as a number. */
    private String stage(String logicalId, String name, String api) {
        return stage(logicalId, name, api, apiGateway.getDeployments(REGION, api).getFirst().id());
    }

    private static String stage(String logicalId, String name, String api, String deploymentId) {
        return """
                  %s:
                    Type: AWS::ApiGateway::Stage
                    Properties: {RestApiId: "%s", StageName: %s, DeploymentId: "%s"}
                """.formatted(logicalId, api, name, deploymentId);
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
