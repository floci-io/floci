package io.floci.aws.services.eventbridge;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.services.eventbridge.model.RedshiftDataParameters;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.redshiftdata.RedshiftDataService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockMakers;
import org.mockito.MockedStatic;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EventBridgeRedshiftDataTargetTest {

    private static final String CLUSTER_ARN = "arn:aws:redshift:us-east-1:123456789012:cluster:warehouse";
    private static final String WORKGROUP_ARN =
            "arn:aws:redshift-serverless:us-west-2:123456789012:workgroup/warehouse";
    private static final String ROLE_ARN = "arn:aws:iam::123456789012:role/EventBridgeRedshiftRole";
    private static final String EVENT = "{\"id\":\"event-1\"}";

    private RedshiftDataService redshiftDataService;
    private ServiceRegistry serviceRegistry;
    private EventBridgeInvoker invoker;

    @BeforeEach
    void setUp() {
        redshiftDataService = mock(RedshiftDataService.class);
        serviceRegistry = mock(ServiceRegistry.class);
        when(serviceRegistry.isServiceEnabled("redshift-data")).thenReturn(true);
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.baseUrl()).thenReturn("http://localhost:4566");
        invoker = new EventBridgeInvoker(mock(LambdaService.class), mock(SqsService.class), mock(SnsService.class),
                redshiftDataService, serviceRegistry, JacksonConfig.jsonMapper(), config);
    }

    @Test
    void disabledDataApiRejectsSingleAndBatchDispatch() {
        when(serviceRegistry.isServiceEnabled("redshift-data")).thenReturn(false);
        for (boolean batch : List.of(false, true)) {
            Target target = target(CLUSTER_ARN);
            RedshiftDataParameters parameters = parameters("dev");
            if (batch) {
                parameters.setSqls(List.of("select 1"));
            } else {
                parameters.setSql("select 1");
            }
            target.setRedshiftDataParameters(parameters);
            AwsException failure = assertThrows(AwsException.class,
                    () -> invoker.invokeTarget(target, EVENT, "us-east-1"));
            assertEquals("ServiceNotAvailableException", failure.getErrorCode());
        }
        verifyNoInteractions(redshiftDataService);
    }

    @Test
    void resolvesParametersFromOriginalEventDespiteInputOverride() {
        Target target = target(CLUSTER_ARN);
        target.setInput("{\"detail\":{\"database\":\"wrong\"}}");
        RedshiftDataParameters parameters = parameters("$.detail.database");
        parameters.setDbUser("$.detail.user");
        parameters.setSecretManagerArn("$.detail.secret");
        parameters.setStatementName("$.detail.name");
        parameters.setSql("$.detail.queries[0]");
        target.setRedshiftDataParameters(parameters);
        String event = """
                {"detail":{"database":"dev","user":"admin","secret":"secret-arn",
                  "name":"event-statement","queries":["select 42"]}}
                """;

        invoker.invokeTarget(target, event, "us-east-1");

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(redshiftDataService).executeStatement(request.capture(), eq("us-east-1"), eq(ROLE_ARN));
        assertEquals("dev", request.getValue().path("Database").asString());
        assertEquals("admin", request.getValue().path("DbUser").asString());
        assertEquals("secret-arn", request.getValue().path("SecretArn").asString());
        assertEquals("event-statement", request.getValue().path("StatementName").asString());
        assertEquals("select 42", request.getValue().path("Sql").asString());
        assertEquals("$.detail.database", parameters.getDatabase());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resolvesSqlPathContainingSlash(boolean batch) {
        Target target = target(CLUSTER_ARN);
        RedshiftDataParameters parameters = parameters("dev");
        if (batch) {
            parameters.setSqls(List.of("$.detail.sql/query"));
        } else {
            parameters.setSql("$.detail.sql/query");
        }
        target.setRedshiftDataParameters(parameters);

        invoker.invokeTarget(target, "{\"detail\":{\"sql/query\":\"select 1\"}}", "us-east-1");

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        if (batch) {
            verify(redshiftDataService).batchExecuteStatement(request.capture(), eq("us-east-1"), eq(ROLE_ARN));
            assertEquals("select 1", request.getValue().path("Sqls").get(0).asString());
        } else {
            verify(redshiftDataService).executeStatement(request.capture(), eq("us-east-1"), eq(ROLE_ARN));
            assertEquals("select 1", request.getValue().path("Sql").asString());
        }
    }

    @Test
    void resolvesBatchSqlPathsAndPreservesStaticSql() {
        Target target = target(WORKGROUP_ARN);
        RedshiftDataParameters parameters = parameters("dev");
        parameters.setSqls(List.of("$.detail.queries[0]", "$.detail.queries[1]", "select '$.detail.literal'"));
        target.setRedshiftDataParameters(parameters);

        invoker.invokeTarget(target, "{\"detail\":{\"queries\":[\"select 42\",\"select 43\"]}}", "us-west-2");

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(redshiftDataService).batchExecuteStatement(request.capture(), eq("us-west-2"), eq(ROLE_ARN));
        assertEquals("select 42", request.getValue().path("Sqls").get(0).asString());
        assertEquals("select 43", request.getValue().path("Sqls").get(1).asString());
        assertEquals("select '$.detail.literal'", request.getValue().path("Sqls").get(2).asString());
    }

    @Test
    void invokesExecuteStatementForClusterTarget() throws Exception {
        Target target = target(CLUSTER_ARN);
        RedshiftDataParameters parameters = parameters("dev");
        parameters.setDbUser("event_user");
        parameters.setSql("select 1");
        parameters.setWithEvent(true);
        target.setRedshiftDataParameters(parameters);

        invoker.invokeTarget(target, EVENT, "eu-west-1");

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(redshiftDataService).executeStatement(request.capture(), eq("us-east-1"), eq(ROLE_ARN));
        assertEquals("warehouse", request.getValue().path("ClusterIdentifier").asString());
        assertEquals("dev", request.getValue().path("Database").asString());
        assertEquals("event_user", request.getValue().path("DbUser").asString());
        assertEquals("select 1", request.getValue().path("Sql").asString());
        assertEquals("event-rule", request.getValue().path("StatementName").asString());
        assertEquals(true, request.getValue().path("WithEvent").asBoolean());
    }

    @Test
    void invokesBatchExecuteStatementForServerlessWorkgroupTarget() throws Exception {
        Target target = target(WORKGROUP_ARN);
        RedshiftDataParameters parameters = parameters("dev");
        parameters.setSecretManagerArn("arn:aws:secretsmanager:us-west-2:123456789012:secret:redshift");
        parameters.setSqls(List.of("select 1", "select 2"));
        target.setRedshiftDataParameters(parameters);

        invoker.invokeTarget(target, EVENT, "us-east-1");

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(redshiftDataService).batchExecuteStatement(request.capture(), eq("us-west-2"), eq(ROLE_ARN));
        assertEquals(WORKGROUP_ARN, request.getValue().path("WorkgroupName").asString());
        assertEquals("dev", request.getValue().path("Database").asString());
        assertEquals(parameters.getSecretManagerArn(), request.getValue().path("SecretArn").asString());
        assertEquals(2, request.getValue().path("Sqls").size());
    }

    @Test
    void readsRedshiftDataParametersUsingAwsMemberNames() throws Exception {
        ObjectMapper objectMapper = JacksonConfig.jsonMapper();
        RedshiftDataParameters parameters = objectMapper.convertValue(
                objectMapper.readTree("{\"Database\":\"dev\",\"SecretManagerArn\":\"secret\",\"Sql\":\"select 1\"}"),
                RedshiftDataParameters.class);

        assertEquals("dev", parameters.getDatabase());
        assertEquals("secret", parameters.getSecretManagerArn());
        assertEquals("select 1", parameters.getSql());
        JsonNode response = objectMapper.valueToTree(parameters);
        assertEquals("dev", response.path("Database").asString());
        assertEquals("secret", response.path("SecretManagerArn").asString());
    }

    @Test
    void doesNotThrowWhenServiceRegistryIsNull() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.baseUrl()).thenReturn("http://localhost:4566");
        EventBridgeInvoker bareInvoker = new EventBridgeInvoker(mock(LambdaService.class), mock(SqsService.class),
                mock(SnsService.class), redshiftDataService, null, JacksonConfig.jsonMapper(), config);
        Target target = target(CLUSTER_ARN);
        RedshiftDataParameters parameters = parameters("dev");
        parameters.setSql("select 1");
        target.setRedshiftDataParameters(parameters);

        bareInvoker.invokeTarget(target, EVENT, "us-east-1");
        verify(redshiftDataService).executeStatement(any(), eq("us-east-1"), eq(ROLE_ARN));
    }

    @Test
    void runsInRulesAccountRatherThanTargetArnAccount() {
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.getAccountId()).thenReturn("999999999999");
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.baseUrl()).thenReturn("http://localhost:4566");
        EventBridgeInvoker scopedInvoker = new EventBridgeInvoker(
                mock(LambdaService.class), mock(SqsService.class), mock(SnsService.class),
                null, null, null, null, null, null,
                redshiftDataService, null, serviceRegistry, resolver, JacksonConfig.jsonMapper(), config);

        Target target = target(CLUSTER_ARN);
        RedshiftDataParameters parameters = parameters("dev");
        parameters.setSql("select 1");
        target.setRedshiftDataParameters(parameters);

        try (MockedStatic<RequestScopes> scopes =
                     mockStatic(RequestScopes.class, withSettings().mockMaker(MockMakers.INLINE))) {
            scopes.when(() -> RequestScopes.callAsService(eq("999999999999"), eq("us-east-1"), any(Supplier.class)))
                    .thenAnswer(invocation -> invocation.<Supplier<?>>getArgument(2).get());

            scopedInvoker.invokeTarget(target, EVENT, "us-east-1");

            scopes.verify(() -> RequestScopes.callAsService(eq("999999999999"), eq("us-east-1"), any(Supplier.class)));
        }
    }

    @Test
    void missingPathThrowsValidationException() {
        Target target = target(CLUSTER_ARN);
        RedshiftDataParameters parameters = parameters("$.detail.nonexistent");
        parameters.setSql("select 1");
        target.setRedshiftDataParameters(parameters);

        AwsException failure = assertThrows(AwsException.class,
                () -> invoker.invokeTarget(target, "{\"detail\":{}}", "us-east-1"));
        assertEquals("ValidationException", failure.getErrorCode());
    }

    @Test
    void nullPathThrowsValidationException() {
        Target target = target(CLUSTER_ARN);
        RedshiftDataParameters parameters = parameters("$.detail.nullDatabase");
        parameters.setSql("select 1");
        target.setRedshiftDataParameters(parameters);

        AwsException failure = assertThrows(AwsException.class,
                () -> invoker.invokeTarget(target, "{\"detail\":{\"nullDatabase\":null}}", "us-east-1"));
        assertEquals("ValidationException", failure.getErrorCode());
    }

    private static Target target(String arn) {
        Target target = new Target("target-1", arn, null, null);
        target.setRoleArn(ROLE_ARN);
        return target;
    }

    private static RedshiftDataParameters parameters(String database) {
        RedshiftDataParameters parameters = new RedshiftDataParameters();
        parameters.setDatabase(database);
        parameters.setStatementName("event-rule");
        return parameters;
    }
}
