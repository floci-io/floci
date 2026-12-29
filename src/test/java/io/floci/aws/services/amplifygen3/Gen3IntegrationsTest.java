package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import io.floci.aws.services.amplifygen3.model.Gen3Integration;
import io.floci.aws.services.amplifygen3.model.Gen3IntegrationConnection;
import io.floci.aws.services.bedrock.BedrockService;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.dsql.DsqlService;
import io.floci.aws.services.dsql.model.DsqlCluster;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Gen3IntegrationsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String BUCKET =
            "\"IntegrationTypeId\":\"aws:s3:bucket\","
                    + "\"ResourceConfiguration\":{\"S3\":{\"BucketArn\":\"arn:aws:s3:::files\"}}";
    private static final String PREVIEW = "arn:aws:amplifygen3:us-east-1:000000000000:app/shop/environment/preview";

    private final S3Service s3 = mock(S3Service.class);
    private final DsqlService dsql = mock(DsqlService.class);
    private final BedrockService bedrock = mock(BedrockService.class);
    private final AmplifyGen3TestService services = AmplifyGen3TestService.create(ACCOUNT, REGION,
            mock(CloudWatchLogsService.class), new MutableClock(), 0);
    private final AmplifyGen3Service gen3 = services.gen3();
    private final Gen3Integrations integrations = new Gen3Integrations(gen3, services.connect(), s3, dsql, bedrock,
            new RegionResolver(REGION, ACCOUNT), MAPPER, new MutableClock());

    @BeforeEach
    void createTheAppAndItsResources() {
        AmplifyGen3TestService.createShop(gen3, REGION);
        when(s3.ownsBucket("files")).thenReturn(true);
        when(s3.getBucketRegion("files")).thenReturn("eu-west-1");
        DsqlCluster cluster = new DsqlCluster();
        cluster.setEndpoint("abc.dsql.us-east-2.on.aws");
        when(dsql.getCluster(eq("us-east-2"), eq("abc"))).thenReturn(cluster);
        when(bedrock.getFoundationModel(eq("missing"), anyString()))
                .thenThrow(new AwsException("ValidationException", "no", 400));
        when(bedrock.getInferenceProfile(eq("missing"), anyString()))
                .thenThrow(new AwsException("ResourceNotFoundException", "no", 404));
    }

    @Test
    void firstPartyIntegrationsGiveTheDetailsOfTheirResource() {
        connect(create("files", BUCKET));
        connect(create("db", "\"IntegrationTypeId\":\"aws:dsql:cluster\",\"ResourceConfiguration\":{\"Dsql\":"
                + "{\"ClusterArn\":\"arn:aws:dsql:us-east-2:000000000000:cluster/abc\",\"DatabaseUser\":\"app\"}}"));
        connect(create("ai", "\"IntegrationTypeId\":\"aws:bedrock:model\",\"ResourceConfiguration\":{\"Bedrock\":"
                + "{\"RegionName\":\"us-west-2\"}}"));

        assertEquals(new TreeMap<>(Map.of("BUCKET_NAME", "files", "BUCKET_REGION", "eu-west-1",
                "PGHOST", "abc.dsql.us-east-2.on.aws", "PGPORT", "5432", "PGDATABASE", "postgres", "PGUSER", "app",
                "PGSSLMODE", "require", "DSQL_REGION", "us-east-2", "DSQL_ADMIN_USER", "admin",
                "BEDROCK_REGION", "us-west-2")), deployed());

        integrations.update("ai", json("{\"ResourceConfiguration\":{\"Bedrock\":{\"RegionName\":\"us-west-2\","
                + "\"ModelId\":\"pinned\"}}}"), REGION);
        assertEquals("pinned", deployed().get("BEDROCK_MODEL_ID"));
    }

    @Test
    void renamedVariableKeepsItsValueAndGoesBeforeOneOfTheEnvironment() {
        gen3.putVariables("shop", "preview", json("{\"EnvironmentVariables\":["
                + "{\"Key\":\"MY_NAME\",\"Value\":\"own\",\"Type\":\"PLAINTEXT\"},"
                + "{\"Key\":\"OTHER\",\"Value\":\"own\",\"Type\":\"PLAINTEXT\"}]}"), REGION);
        connect(create("files", BUCKET));
        integrations.update("files",
                json("{\"EnvironmentVariables\":[{\"Key\":\"BUCKET_NAME\",\"KeyOverride\":\"MY_NAME\"}]}"), REGION);

        assertEquals(new TreeMap<>(Map.of("MY_NAME", "files", "BUCKET_REGION", "eu-west-1", "OTHER", "own")),
                deployed());
        for (String refused : List.of("{\"EnvironmentVariables\":[{\"Key\":\"BUCKET_NAME\",\"Value\":\"x\"}]}",
                "{\"EnvironmentVariables\":[{\"Key\":\"MORE\",\"Value\":\"x\"}]}",
                "{\"EnvironmentVariables\":[{\"Key\":\"BUCKET_NAME\",\"Type\":\"SENSITIVE\"}]}",
                "{\"RemoveEnvironmentVariableKeys\":[\"BUCKET_NAME\"]}",
                "{\"EnvironmentVariables\":[{\"Key\":\"BUCKET_NAME\",\"KeyOverride\":\"AWS_REGION\"}]}",
                "{\"ResourceConfiguration\":{\"S3\":{\"BucketArn\":\"arn:aws:s3:::others\"}}}",
                "{\"IntegrationTypeId\":\"custom\"}")) {
            assertInvalid(() -> integrations.update("files", json(refused), REGION));
        }
    }

    @Test
    void customIntegrationNeedsAnEnvironmentInFullMode() {
        Gen3Integration custom = create("queue", "\"IntegrationTypeId\":\"custom\",\"EnvironmentVariables\":["
                + "{\"Key\":\"QUEUE\",\"Value\":\"q\"},{\"Key\":\"SECRET\",\"Value\":\"s\",\"Type\":\"SENSITIVE\"}]");
        assertInvalid(() -> connect(custom));
        gen3.updateEnvironment("shop", "preview", json("{\"EnvironmentRolePermissionMode\":\"FULL\"}"), REGION);
        connect(custom);
        assertEquals(Map.of("QUEUE", "q", "SECRET", "s"), deployed());

        integrations.update("queue", json("{\"EnvironmentVariables\":[{\"Key\":\"SECRET\",\"KeyOverride\":\"TOKEN\"}],"
                + "\"RemoveEnvironmentVariableKeys\":[\"QUEUE\"]}"), REGION);
        assertEquals(Map.of("TOKEN", "s"), deployed());
        assertEquals("SENSITIVE", integrations.get("queue", REGION).variables().get("SECRET").type());
        assertInvalid(() -> integrations.update("queue", json("{\"EnvironmentVariables\":[{\"Key\":\"NEW\"}]}"),
                REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "\"IntegrationTypeId\":\"aws:sqs:queue\"",
        "\"IntegrationTypeId\":\"aws:s3:bucket\"",
        "\"IntegrationTypeId\":\"aws:s3:bucket\","
                + "\"ResourceConfiguration\":{\"Custom\":{\"ResourceArn\":\"arn:aws:s3:::files\"}}",
        "\"IntegrationTypeId\":\"aws:s3:bucket\","
                + "\"ResourceConfiguration\":{\"S3\":{\"BucketArn\":\"arn:aws:s3:::others\"}}",
        "\"IntegrationTypeId\":\"aws:dsql:cluster\","
                + "\"ResourceConfiguration\":{\"Dsql\":{"
                + "\"ClusterArn\":\"arn:aws:dsql:us-east-2:111111111111:cluster/abc\"}}",
        "\"IntegrationTypeId\":\"aws:bedrock:model\","
                + "\"ResourceConfiguration\":{\"Bedrock\":{\"RegionName\":\"us-west-2\",\"ModelId\":\"missing\"}}",
        "\"IntegrationTypeId\":\"custom\","
                + "\"ResourceConfiguration\":{\"Custom\":{\"ResourceArn\":\"arn:aws:sqs:us-east-1:111111111111:q\"}}"
    })
    void resourceThatIsNotOneOfTheAccountIsRefused(String members) {
        assertInvalid(() -> create("bad", members));
        assertTrue(integrations.list(null, null, REGION).items().isEmpty());
    }

    @Test
    void connectedIntegrationStaysUntilItsEnvironmentLetsGo() {
        Gen3Integration files = create("files", BUCKET);
        Gen3IntegrationConnection connection = connect(files);
        assertEquals("ConflictException", code(() -> connect(files)));
        assertEquals("ConflictException", code(() -> integrations.delete("files", REGION)));
        assertEquals("ConflictException", code(() -> create("files", BUCKET)));
        assertEquals(List.of(connection),
                integrations.listConnections(files.arn(), PREVIEW, null, null, REGION).items());
        assertTrue(integrations.listConnections(null, PREVIEW + "x", null, null, REGION).items().isEmpty());

        gen3.deleteApp("shop", REGION);

        assertEquals("ResourceNotFoundException", code(() -> integrations.getConnection(connection.id(), REGION)));
        integrations.delete("files", REGION);
        assertEquals("ResourceNotFoundException", code(() -> integrations.get("files", REGION)));
    }

    private Gen3Integration create(String name, String members) {
        return integrations.create(json("{\"IntegrationName\":\"" + name + "\"," + members + "}"), REGION);
    }

    private Gen3IntegrationConnection connect(Gen3Integration integration) {
        return integrations.connect(json("{\"IntegrationArn\":\"" + integration.arn() + "\",\"EnvironmentArn\":\""
                + PREVIEW + "\"}"), REGION);
    }

    private Map<String, String> deployed() {
        Gen3Environment preview = gen3.getEnvironment("shop", "preview", REGION);
        Map<String, String> values = new TreeMap<>();
        gen3.deployedVariables(preview, REGION).forEach((key, variable) -> values.put(key, variable.value()));
        return values;
    }

    private void assertInvalid(Runnable call) {
        assertEquals("ValidationException", code(call));
    }

    /** The error of {@code call}, which must leave the integrations and their connections as they are. */
    private String code(Runnable call) {
        List<Object> before = state();
        String code = assertThrows(AwsException.class, call::run).getErrorCode();
        assertEquals(before, state());
        return code;
    }

    private List<Object> state() {
        return List.of(services.connect().integrations(REGION), services.connect().connections(REGION));
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}
