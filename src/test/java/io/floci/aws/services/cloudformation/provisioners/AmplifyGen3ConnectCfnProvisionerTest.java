package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.amplifygen3.AmplifyGen3TestService;
import io.floci.aws.services.amplifygen3.Gen3Integrations;
import io.floci.aws.services.amplifygen3.Gen3NetworkConnectors;
import io.floci.aws.services.amplifygen3.model.Gen3Integration;
import io.floci.aws.services.amplifygen3.model.Gen3Integration.Variable;
import io.floci.aws.services.bedrock.BedrockService;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.dsql.DsqlService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AmplifyGen3ConnectCfnProvisionerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "000000000000";
    private static final String STACK = "site";
    private static final String INTEGRATION = "AWS::AmplifyGen3::IntegrationConfiguration";
    private static final String ARN = "arn:aws:amplifygen3:eu-west-1:000000000000:integration-configuration/%s";
    private static final String CUSTOM = """
            {"IntegrationName":"queue","IntegrationTypeId":"custom","EnvironmentVariables":[%s],
             "Tags":[{"Key":"%s","Value":"1"}]}""";

    private final S3Service s3 = mock(S3Service.class);
    private final AmplifyGen3TestService services = AmplifyGen3TestService.create(ACCOUNT, REGION,
            mock(CloudWatchLogsService.class), new MutableClock(), 0);
    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private final Gen3Integrations integrations = services.integrations(s3, mock(DsqlService.class),
            mock(BedrockService.class), regions, new MutableClock());
    private final Gen3NetworkConnectors connectors = services.connectors(mock(Ec2Service.class),
            mock(ServiceRoleAuthorizer.class), regions, new MutableClock());
    private final AmplifyGen3ConnectCfnProvisioner provisioner = new AmplifyGen3ConnectCfnProvisioner(
            services.gen3(), connectors, integrations, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
    private final CloudFormationTemplateEngine engine =
            CloudFormationTemplateEngine.standalone(ACCOUNT, REGION, STACK, MAPPER, value -> value);
    private final StackResource resource = new StackResource();
    private JsonNode applied;

    @BeforeEach
    void startWithAnIntegration() {
        when(s3.ownsBucket("files")).thenReturn(true);
        resource.setLogicalId("Resource");
        resource.setResourceType(INTEGRATION);
    }

    @Test
    void integrationIsUpdatedInPlaceRolledBackAndDeleted() {
        String arn = ARN.formatted("queue");
        provision(CUSTOM.formatted("{\"Key\":\"A\",\"Value\":\"1\",\"KeyOverride\":\"X\"},"
                + "{\"Key\":\"B\",\"Value\":\"2\"}",
                "a"), null);
        assertEquals(arn, resource.getPhysicalId());
        assertEquals(Set.of("IntegrationArn", "CreatedAt"), resource.getAttributes().keySet());
        Gen3Integration before = integrations.get("queue", REGION);
        assertEquals(Map.of("a", "1"), before.tags());

        provision(CUSTOM.formatted("{\"Key\":\"A\",\"Value\":\"3\"}", "b"), arn);
        Gen3Integration after = integrations.get("queue", REGION);
        assertEquals(Map.of("A", new Variable("3", "PLAINTEXT", "A")), after.variables());
        assertEquals(Map.of("b", "1"), after.tags());

        provisioner.rollbackUpdate(resource);
        assertEquals(before, integrations.get("queue", REGION));

        provisioner.delete(resource, REGION);
        provisioner.delete(resource, REGION);
        assertTrue(integrations.list(null, null, REGION).items().isEmpty());
    }

    @Test
    void renamedVariableOfABucketGetsItsNameBackWhenTheTemplateDropsIt() {
        String bucket = """
                {"IntegrationName":"files","IntegrationTypeId":"aws:s3:bucket",
                 "ResourceConfiguration":{"S3":{"BucketArn":"arn:aws:s3:::files"}}%s}""";
        provision(bucket.formatted(",\"EnvironmentVariables\":[{\"Key\":\"BUCKET_NAME\",\"KeyOverride\":\"FILES\"}]"),
                null);
        assertEquals("FILES", integrations.get("files", REGION).variables().get("BUCKET_NAME").override());

        provision(bucket.formatted(""), ARN.formatted("files"));
        assertEquals("BUCKET_NAME", integrations.get("files", REGION).variables().get("BUCKET_NAME").override());

        assertEquals("AlreadyExists", refused(bucket.formatted(""), null));
        when(s3.ownsBucket("others")).thenReturn(true);
        assertThrows(AwsException.class, () -> provision(bucket.formatted("").replace(":::files", ":::others"),
                ARN.formatted("files")));
        assertEquals("InvalidRequest", refused(bucket.formatted(",\"IntegrationArn\":\"x\""), null));
    }

    private String refused(String properties, String priorPhysicalId) {
        return assertThrows(AwsException.class, () -> provision(properties, priorPhysicalId)).getErrorCode();
    }

    private void provision(String properties, String priorPhysicalId) {
        JsonNode props = MAPPER.readTree(properties);
        provisioner.provision(resource, props, new ProvisionContext(engine, REGION, ACCOUNT, STACK, priorPhysicalId,
                event -> { }, applied));
        applied = props;
    }
}
