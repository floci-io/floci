package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2ServiceFixture;
import io.floci.aws.services.apigatewayv2.model.Stage;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayV2CfnProvisioner;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/** When the real stack engine deletes an {@code AWS::ApiGatewayV2::Stage}, over a real API Gateway v2 service. */
class CloudFormationHttpApiStageServiceTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String STACK = "http-api";
    private static final String API = """
              Api:
                Type: AWS::ApiGatewayV2::Api
                Properties: {Name: stacked, ProtocolType: HTTP}
            """;

    private ApiGatewayV2Service apiGateway;
    private CloudFormationService cfn;
    private String apiId;

    @BeforeEach
    void setUp() {
        apiGateway = spy(ApiGatewayV2ServiceFixture.service(new InMemoryStorageFactory(ACCOUNT), REGION, ACCOUNT));
        cfn = CloudFormationServiceFixture.create(
                new ApiGatewayV2CfnProvisioner(apiGateway, mock(S3Service.class), JacksonConfig.jsonMapper()));
        apiId = apiGateway.createApi(REGION, Map.of("name", "orders", "protocolType", "HTTP")).getApiId();
    }

    @Test
    void aStageRemovedFromTheTemplateIsDeleted() throws Exception {
        run("CREATE", stage("Prod", "prod", "") + stage("Beta", "beta", ""), "CREATE_COMPLETE");

        run("UPDATE", stage("Prod", "prod", ""), "UPDATE_COMPLETE");

        assertEquals(List.of("prod"), stageNames());
    }

    @Test
    void aRemovedStageWithDeletionPolicyRetainStays() throws Exception {
        run("CREATE", stage("Prod", "prod", "") + stage("Beta", "beta", "    DeletionPolicy: Retain\n"),
                "CREATE_COMPLETE");

        run("UPDATE", stage("Prod", "prod", ""), "UPDATE_COMPLETE");

        assertEquals(List.of("beta", "prod"), stageNames());
    }

    @Test
    void aStageAFailedUpdateCreatedIsDeletedAndItsNameIsFreeAgain() throws Exception {
        run("CREATE", stage("Prod", "prod", ""), "CREATE_COMPLETE");

        run("UPDATE", stage("Prod", "prod", "") + stage("Beta", "beta", "") + """
                  Broken:
                    Type: AWS::ApiGatewayV2::VpcLink
                    DependsOn: Beta
                    Properties: {Name: broken}
                """, "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of("prod"), stageNames());
        run("UPDATE", stage("Prod", "beta", ""), "UPDATE_COMPLETE");
        assertEquals(List.of("beta"), stageNames());
    }

    @Test
    void aRenamedStageIsDeletedOnceAndTheNewOneWithTheStack() throws Exception {
        run("CREATE", stage("Prod", "prod", ""), "CREATE_COMPLETE");

        run("UPDATE", stage("Prod", "live", ""), "UPDATE_COMPLETE");

        assertEquals(List.of("live"), stageNames());
        verify(apiGateway).deleteStage(REGION, apiId, "prod");
        verify(apiGateway, never()).deleteStage(REGION, apiId, "live");

        deleteStack();

        assertEquals(List.of(), stageNames());
        verify(apiGateway).deleteStage(REGION, apiId, "prod");
        verify(apiGateway).deleteStage(REGION, apiId, "live");
    }

    @Test
    void theStackDeleteToleratesAStageAlreadyGone() throws Exception {
        run("CREATE", stage("Prod", "prod", "") + stage("Beta", "beta", ""), "CREATE_COMPLETE");
        apiGateway.deleteStage(REGION, apiId, "beta");

        deleteStack();

        assertEquals(List.of(), stageNames());
    }

    @Test
    void theStackDeleteToleratesAnApiAlreadyGone() throws Exception {
        run("CREATE", stage("Prod", "prod", ""), "CREATE_COMPLETE");
        apiGateway.deleteApi(REGION, apiId);

        deleteStack();

        verify(apiGateway).deleteStage(REGION, apiId, "prod");
    }

    @Test
    void theStackDeleteRemovesAnApiTogetherWithItsStage() throws Exception {
        run("CREATE", API + stage("Prod", "prod", "", "!Ref Api"), "CREATE_COMPLETE");
        String stackApi = stack(cfn, STACK).getResources().get("Api").getPhysicalId();

        deleteStack();

        assertApiAndStageAreGone(stackApi, "prod");
    }

    @Test
    void anUpdateRemovesAnApiTogetherWithItsStage() throws Exception {
        run("CREATE", API + stage("Prod", "prod", "", "!Ref Api") + stage("Kept", "kept", ""), "CREATE_COMPLETE");
        String stackApi = stack(cfn, STACK).getResources().get("Api").getPhysicalId();

        run("UPDATE", stage("Kept", "kept", ""), "UPDATE_COMPLETE");

        assertApiAndStageAreGone(stackApi, "prod");
        assertEquals(List.of("kept"), stageNames());
    }

    private void assertApiAndStageAreGone(String api, String stageName) {
        assertThrows(AwsException.class, () -> apiGateway.getApi(REGION, api));
        assertThrows(AwsException.class, () -> apiGateway.getStage(REGION, api, stageName));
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

    private List<String> stageNames() {
        return apiGateway.getStages(REGION, apiId).stream().map(Stage::getStageName).sorted().toList();
    }

    /**
     * A stage on the API made outside the stack, so nothing but its own delete removes it. The id is quoted because
     * YAML reads one like {@code 983240e897} as a number.
     */
    private String stage(String logicalId, String name, String attributes) {
        return stage(logicalId, name, attributes, '"' + apiId + '"');
    }

    private static String stage(String logicalId, String name, String attributes, String api) {
        return """
                  %s:
                    Type: AWS::ApiGatewayV2::Stage
                %s    Properties: {ApiId: %s, StageName: %s}
                """.formatted(logicalId, attributes, api, name);
    }
}
