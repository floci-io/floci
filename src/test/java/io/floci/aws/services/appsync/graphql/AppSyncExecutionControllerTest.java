package io.floci.aws.services.appsync.graphql;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.appsync.AppSyncService;
import io.floci.aws.services.appsync.GraphqlSidecarClient;
import io.floci.aws.services.appsync.graphql.auth.AppSyncAuth;
import io.floci.aws.services.appsync.graphql.auth.AppSyncAuthContext;
import io.floci.aws.services.appsync.graphql.auth.AuthMiddleware;
import io.floci.aws.services.appsync.graphql.auth.AuthRequestInfo;
import io.floci.aws.services.appsync.graphql.auth.SidecarFieldAuthorizationPlanner;
import io.floci.aws.services.appsync.graphql.resolver.AppSyncResolverError;
import io.floci.aws.services.appsync.graphql.resolver.AppSyncResolverExecutor;
import io.floci.aws.services.appsync.graphql.resolver.ResolverCallbackSessions;
import io.floci.aws.services.appsync.model.AuthenticationType;
import io.floci.aws.services.appsync.model.DataSource;
import io.floci.aws.services.appsync.model.DataSourceType;
import io.floci.aws.services.appsync.model.FunctionConfiguration;
import io.floci.aws.services.appsync.model.GraphqlApi;
import io.floci.aws.services.appsync.model.Resolver;
import io.floci.aws.services.appsync.model.ResolverKind;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AppSyncExecutionControllerTest {

    @Mock
    AppSyncService appSyncService;
    @Mock
    SchemaRegistry schemaRegistry;
    @Mock
    SidecarSchemaCompiler schemaCompiler;
    @Mock
    SidecarFieldAuthorizationPlanner fieldAuthorizationPlanner;
    @Mock
    GraphqlSidecarClient sidecarClient;
    @Mock
    AuthMiddleware authMiddleware;
    @Mock
    RequestContext requestContext;
    @Mock
    AppSyncResolverExecutor resolverExecutor;
    @Mock
    ContainerReachableEndpoint reachableEndpoint;

    private final ResolverCallbackSessions callbackSessions = new ResolverCallbackSessions();
    private AppSyncExecutionController controller;
    private HttpHeaders jsonHeaders;

    @BeforeEach
    void setUp() {
        controller = new AppSyncExecutionController(
                appSyncService,
                schemaRegistry,
                schemaCompiler,
                fieldAuthorizationPlanner,
                sidecarClient,
                new AppSyncErrorFormatter(),
                JacksonConfig.jsonMapper(),
                authMiddleware,
                requestContext,
                new RegionResolver("cn-north-1", "000000000000"),
                resolverExecutor,
                callbackSessions,
                reachableEndpoint);

        jsonHeaders = mock(HttpHeaders.class);
        lenient().when(jsonHeaders.getHeaderString(HttpHeaders.CONTENT_TYPE)).thenReturn("application/json");
        lenient().when(jsonHeaders.getRequestHeaders()).thenReturn(new MultivaluedHashMap<>());
    }

    @Test
    void unexpectedSidecarFailureReturns500InternalFailure() {
        GraphqlApi api = new GraphqlApi();
        api.setApiId("api-1");
        when(appSyncService.getGraphqlApi("api-1")).thenReturn(api);
        when(authMiddleware.authenticate(any(), any(), any())).thenReturn(authContext(api));
        when(schemaRegistry.getSdl("api-1")).thenReturn(Optional.of("type Query { hello: String }"));
        when(schemaCompiler.withDirectivesAndScalars(any())).thenReturn("prepared-sdl");
        when(schemaCompiler.scalarKindMapping()).thenReturn(Map.of());
        when(sidecarClient.plan(any(), any(), any(), any())).thenReturn(new GraphqlSidecarClient.PlanResult("QUERY", List.of()));
        when(fieldAuthorizationPlanner.planDenyFields(any(), any())).thenReturn(List.of());
        when(sidecarClient.execute(any(), any(), any(), any(), any(), any())).thenThrow(new RuntimeException("boom"));

        Response response = controller.execute("api-1", jsonHeaders, "{\"query\":\"{ hello }\"}");

        assertEquals(500, response.getStatus());
        assertEquals("InternalFailure", response.getHeaderString("x-amzn-errortype"));
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getEntity();
        assertNotNull(body.get("errors"));
        @SuppressWarnings("unchecked")
        Map<String, Object> error = ((List<Map<String, Object>>) body.get("errors")).get(0);
        assertEquals("InternalFailure", error.get("errorType"));
        assertEquals("InternalFailure", error.get("message"));
    }

    @Test
    void aCallerItsPoliciesAllowNothingOfTheQueryIsRefusedBeforeItRuns() {
        GraphqlApi api = new GraphqlApi();
        api.setApiId("api-1");
        GraphqlSidecarClient.PlanResult plan = new GraphqlSidecarClient.PlanResult("QUERY", List.of());
        when(appSyncService.getGraphqlApi("api-1")).thenReturn(api);
        when(authMiddleware.authenticate(any(), any(), any())).thenReturn(authContext(api));
        when(schemaRegistry.getSdl("api-1")).thenReturn(Optional.of("type Query { hello: String }"));
        when(schemaCompiler.withDirectivesAndScalars(any())).thenReturn("prepared-sdl");
        when(schemaCompiler.scalarKindMapping()).thenReturn(Map.of());
        when(sidecarClient.plan(any(), any(), any(), any())).thenReturn(plan);
        doThrow(AppSyncAuth.permissionDenied()).when(fieldAuthorizationPlanner).requirePermission(eq(plan), any());

        Response response = controller.execute("api-1", jsonHeaders, "{\"query\":\"{ hello }\"}");

        assertEquals(401, response.getStatus());
        assertEquals("UnauthorizedException", response.getHeaderString("x-amzn-errortype"));
        verify(sidecarClient, never()).execute(any(), any(), any(), any(), any(), any());

        // An API with no schema refuses it too, rather than answering that it has none.
        when(schemaRegistry.getSdl("api-1")).thenReturn(Optional.empty());
        doThrow(AppSyncAuth.permissionDenied()).when(fieldAuthorizationPlanner).requirePermission(isNull(), any());
        assertEquals(401, controller.execute("api-1", jsonHeaders, "{\"query\":\"{ hello }\"}").getStatus());
    }

    @Test
    void emptyBodyReturns400WithErrorTypeHeader() {
        Response response = controller.execute("api-1", jsonHeaders, "");

        assertEquals(400, response.getStatus());
        assertEquals("MalformedHttpRequestException", response.getHeaderString("x-amzn-errortype"));
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getEntity();
        @SuppressWarnings("unchecked")
        Map<String, Object> error = ((List<Map<String, Object>>) body.get("errors")).get(0);
        assertEquals("MalformedHttpRequestException", error.get("errorType"));
        assertEquals(AppSyncErrorFormatter.MSG_EMPTY_BODY, error.get("message"));
    }

    @Test
    void unknownApiReturns404WithErrorTypeHeader() {
        when(appSyncService.getGraphqlApi("missing"))
                .thenThrow(new AwsException("NotFoundException", "API not found", 404));

        Response response = controller.execute("missing", jsonHeaders, "{\"query\":\"{ hello }\"}");

        assertEquals(404, response.getStatus());
        assertEquals("NotFoundException", response.getHeaderString("x-amzn-errortype"));
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getEntity();
        @SuppressWarnings("unchecked")
        Map<String, Object> error = ((List<Map<String, Object>>) body.get("errors")).get(0);
        assertEquals("NotFoundException", error.get("errorType"));
    }

    @Test
    void non404AwsExceptionFromLookupReturnsDataPlaneInternalFailure() {
        when(appSyncService.getGraphqlApi("api-1"))
                .thenThrow(new AwsException("BadRequestException", "unexpected management error", 400));

        Response response = controller.execute("api-1", jsonHeaders, "{\"query\":\"{ hello }\"}");

        assertEquals(500, response.getStatus());
        assertEquals("InternalFailure", response.getHeaderString("x-amzn-errortype"));
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getEntity();
        assertNotNull(body.get("errors"));
        @SuppressWarnings("unchecked")
        Map<String, Object> error = ((List<Map<String, Object>>) body.get("errors")).get(0);
        assertEquals("InternalFailure", error.get("errorType"));
        assertEquals("InternalFailure", error.get("message"));
    }

    @Test
    void aRequestWithoutARegionAuthorizesInTheDeploymentDefaultRegion() {
        GraphqlApi api = new GraphqlApi();
        api.setApiId("api-1");
        when(appSyncService.getGraphqlApi("api-1")).thenReturn(api);
        when(authMiddleware.authenticate(any(), any(), any())).thenThrow(AppSyncAuth.unauthorized());

        controller.execute("api-1", jsonHeaders, "{\"query\":\"{ hello }\"}");

        ArgumentCaptor<AuthRequestInfo> info = ArgumentCaptor.forClass(AuthRequestInfo.class);
        verify(authMiddleware).authenticate(any(), any(), info.capture());
        assertEquals("cn-north-1", info.getValue().region());
    }

    @Test
    void aVariableSentAsNullReachesTheAuthorizerAndTheEngine() {
        GraphqlApi api = new GraphqlApi();
        api.setApiId("api-1");
        when(appSyncService.getGraphqlApi("api-1")).thenReturn(api);
        when(authMiddleware.authenticate(any(), any(), any())).thenReturn(authContext(api));
        when(schemaRegistry.getSdl("api-1")).thenReturn(Optional.of("type Query { echo(limit: Int): String }"));
        when(schemaCompiler.withDirectivesAndScalars(any())).thenReturn("prepared-sdl");
        when(schemaCompiler.scalarKindMapping()).thenReturn(Map.of());
        when(sidecarClient.plan(any(), any(), any(), any()))
                .thenReturn(new GraphqlSidecarClient.PlanResult("QUERY", List.of()));
        when(fieldAuthorizationPlanner.planDenyFields(any(), any())).thenReturn(List.of());
        AtomicReference<Map<String, Object>> sentToEngine = new AtomicReference<>();
        when(sidecarClient.execute(any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            sentToEngine.set(call.getArgument(3));
            return Map.of("data", Map.of());
        });

        Response response = controller.execute("api-1", jsonHeaders,
                "{\"query\":\"query($limit: Int) { echo(limit: $limit) }\",\"variables\":{\"limit\":null}}");

        assertEquals(200, response.getStatus());
        ArgumentCaptor<AuthRequestInfo> info = ArgumentCaptor.forClass(AuthRequestInfo.class);
        verify(authMiddleware).authenticate(any(), any(), info.capture());
        assertTrue(info.getValue().variables().containsKey("limit"));
        assertNull(info.getValue().variables().get("limit"));
        assertTrue(sentToEngine.get().containsKey("limit"));
        assertNull(sentToEngine.get().get("limit"));
    }

    @Test
    void authFailureReturns401WithoutCallingSidecar() {
        GraphqlApi api = new GraphqlApi();
        api.setApiId("api-1");
        when(appSyncService.getGraphqlApi("api-1")).thenReturn(api);
        when(authMiddleware.authenticate(any(), any(), any())).thenThrow(AppSyncAuth.unauthorized());

        Response response = controller.execute("api-1", jsonHeaders, "{\"query\":\"{ hello }\"}");

        assertEquals(401, response.getStatus());
        assertEquals("UnauthorizedException", response.getHeaderString("x-amzn-errortype"));
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getEntity();
        @SuppressWarnings("unchecked")
        Map<String, Object> error = ((List<Map<String, Object>>) body.get("errors")).get(0);
        assertEquals("UnauthorizedException", error.get("errorType"));
        assertEquals("You are not authorized to make this call.", error.get("message"));
    }

    private static AppSyncAuthContext authContext(GraphqlApi api) {
        return new AppSyncAuthContext(
                null, AppSyncAuth.AUTH_TYPE_API_KEY, AuthenticationType.API_KEY, Set.of(),
                api, null, "us-east-1", "000000000000");
    }

    /** Plans one query over two coordinates, of which only {@code Query.getMessages} has a resolver. */
    private void planTwoFieldsOneWithAResolver() {
        GraphqlApi api = new GraphqlApi();
        api.setApiId("api-1");
        when(appSyncService.getGraphqlApi("api-1")).thenReturn(api);
        when(authMiddleware.authenticate(any(), any(), any())).thenReturn(authContext(api));
        when(schemaRegistry.getSdl("api-1")).thenReturn(Optional.of("type Query { getMessages: String hello: String }"));
        when(schemaCompiler.withDirectivesAndScalars(any())).thenReturn("prepared-sdl");
        when(schemaCompiler.scalarKindMapping()).thenReturn(Map.of());
        when(sidecarClient.plan(any(), any(), any(), any())).thenReturn(new GraphqlSidecarClient.PlanResult("QUERY",
                List.of(new GraphqlSidecarClient.PlannedField("Query", "getMessages", List.of(), List.of()),
                        new GraphqlSidecarClient.PlannedField("Query", "hello", List.of(), List.of()))));
        lenient().when(reachableEndpoint.baseUrl()).thenReturn("http://floci.local:4566");
        Resolver resolver = new Resolver();
        resolver.setTypeName("Query");
        resolver.setFieldName("getMessages");
        lenient().when(resolverExecutor.findResolver("api-1", "Query", "getMessages")).thenReturn(resolver);
        lenient().when(resolverExecutor.findResolver("api-1", "Query", "hello")).thenReturn(null);
    }

    @Test
    void onlyTheFieldsThatHaveResolversAreWiredToTheCallback() {
        planTwoFieldsOneWithAResolver();
        when(fieldAuthorizationPlanner.planDenyFields(any(), any())).thenReturn(List.of());
        ArgumentCaptor<GraphqlSidecarClient.ResolveSpec> spec =
                ArgumentCaptor.forClass(GraphqlSidecarClient.ResolveSpec.class);
        when(sidecarClient.execute(any(), any(), any(), any(), any(), any(), any())).thenReturn(Map.of("data", Map.of()));

        controller.execute("api-1", jsonHeaders, "{\"query\":\"{ getMessages hello }\"}");

        verify(sidecarClient).execute(any(), any(), any(), any(), any(), any(), spec.capture());
        assertEquals(List.of(new GraphqlSidecarClient.ResolveField("Query", "getMessages")),
                spec.getValue().fields());
        assertEquals("http://floci.local:4566/_floci/appsync/resolve", spec.getValue().url());
        assertNotNull(spec.getValue().token());
        assertEquals(100, spec.getValue().maxBatch());
    }

    @Test
    void httpUnitFieldsHaveIndependentCallbackDeadlines() {
        planTwoFieldsOneWithAResolver();
        Resolver resolver = resolverExecutor.findResolver("api-1", "Query", "getMessages");
        // A missing kind follows the executor's UNIT behavior.
        resolver.setDataSourceName("Http");
        DataSource source = new DataSource();
        source.setType(DataSourceType.HTTP);
        when(appSyncService.getDataSource("api-1", "Http")).thenReturn(source);
        assertEquals(1, executeAndCaptureCallbacks().maxBatch());
    }

    @Test
    void pipelineHttpFunctionsHaveIndependentCallbackDeadlines() {
        planTwoFieldsOneWithAResolver();
        Resolver resolver = resolverExecutor.findResolver("api-1", "Query", "getMessages");
        resolver.setKind(ResolverKind.PIPELINE);
        resolver.setPipelineConfig(Map.of("functions", List.of("local", "http")));
        when(appSyncService.getFunction("api-1", "local")).thenReturn(new FunctionConfiguration());
        FunctionConfiguration function = new FunctionConfiguration();
        function.setDataSourceName("Http");
        when(appSyncService.getFunction("api-1", "http")).thenReturn(function);
        DataSource source = new DataSource();
        source.setType(DataSourceType.HTTP);
        when(appSyncService.getDataSource("api-1", "Http")).thenReturn(source);
        assertEquals(1, executeAndCaptureCallbacks().maxBatch());
    }

    @Test
    void nonHttpSourcesRetainNormalBatching() {
        planTwoFieldsOneWithAResolver();
        Resolver resolver = resolverExecutor.findResolver("api-1", "Query", "getMessages");
        resolver.setDataSourceName("Table");
        DataSource source = new DataSource();
        source.setType(DataSourceType.AMAZON_DYNAMODB);
        when(appSyncService.getDataSource("api-1", "Table")).thenReturn(source);
        assertEquals(100, executeAndCaptureCallbacks().maxBatch());
    }

    @Test
    void metadataFailureKeepsTheFieldWiredWithAnIndependentDeadline() {
        planTwoFieldsOneWithAResolver();
        when(resolverExecutor.findResolver("api-1", "Query", "getMessages"))
                .thenThrow(new AwsException("ConflictException", "schema changing", 409));
        GraphqlSidecarClient.ResolveSpec spec = executeAndCaptureCallbacks();
        assertEquals(1, spec.maxBatch());
        assertEquals(List.of(new GraphqlSidecarClient.ResolveField("Query", "getMessages")), spec.fields());
    }

    @Test
    void dataSourceLookupFailureStillBelongsToTheCallbackField() {
        planTwoFieldsOneWithAResolver();
        resolverExecutor.findResolver("api-1", "Query", "getMessages").setDataSourceName("Missing");
        when(appSyncService.getDataSource("api-1", "Missing"))
                .thenThrow(new AwsException("NotFoundException", "missing", 404));
        GraphqlSidecarClient.ResolveSpec spec = executeAndCaptureCallbacks();
        assertEquals(1, spec.maxBatch());
        assertEquals(1, spec.fields().size());
    }

    private GraphqlSidecarClient.ResolveSpec executeAndCaptureCallbacks() {
        when(fieldAuthorizationPlanner.planDenyFields(any(), any())).thenReturn(List.of());
        when(sidecarClient.execute(any(), any(), any(), any(), any(), any(), any())).thenReturn(Map.of("data", Map.of()));
        controller.execute("api-1", jsonHeaders, "{\"query\":\"{ getMessages hello }\"}");
        ArgumentCaptor<GraphqlSidecarClient.ResolveSpec> spec =
                ArgumentCaptor.forClass(GraphqlSidecarClient.ResolveSpec.class);
        verify(sidecarClient).execute(any(), any(), any(), any(), any(), any(), spec.capture());
        return spec.getValue();
    }

    @Test
    void aDeniedFieldIsNeverWiredToTheCallback() {
        planTwoFieldsOneWithAResolver();
        // denyFields always wins, so an unauthorized field must not reach its resolver at all. With
        // the only resolver-backed field denied there is nothing left to call back for, which is the
        // plain execute the sidecar answers over its own null root value.
        when(fieldAuthorizationPlanner.planDenyFields(any(), any())).thenReturn(
                List.of(new GraphqlSidecarClient.DenyField("Query", "getMessages", "Unauthorized", "no")));
        when(sidecarClient.execute(any(), any(), any(), any(), any(), any())).thenReturn(Map.of("data", Map.of()));

        controller.execute("api-1", jsonHeaders, "{\"query\":\"{ getMessages hello }\"}");

        verify(sidecarClient).execute(any(), any(), any(), any(), any(), any());
        verify(sidecarClient, never()).execute(any(), any(), any(), any(), any(), any(), any());
        verify(resolverExecutor, never()).findResolver("api-1", "Query", "getMessages");
        verify(appSyncService, never()).getDataSource(any(), any());
    }

    @Test
    void appendedErrorsJoinTheEnvelopeBesideTheDataAndTheSessionIsClosed() {
        planTwoFieldsOneWithAResolver();
        when(fieldAuthorizationPlanner.planDenyFields(any(), any())).thenReturn(List.of());
        AtomicReference<String> token = new AtomicReference<>();
        when(sidecarClient.execute(any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            GraphqlSidecarClient.ResolveSpec spec = call.getArgument(6);
            token.set(spec.token());
            ResolverCallbackSessions.Session session = callbackSessions.find(spec.token()).orElseThrow();
            assertEquals("000000000000", session.accountId());
            assertEquals("us-east-1", session.region());
            // What a resolver calling util.appendError does, by way of the callback.
            session.appendErrors(List.of(
                    new AppSyncResolverError("one row was dropped", "Partial", null, Map.of("rows", 1),
                            List.of("getMessages"))));
            return Map.of("data", Map.of("getMessages", "partial"));
        });

        Response response = controller.execute("api-1", jsonHeaders, "{\"query\":\"{ getMessages }\"}");

        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getEntity();
        assertEquals(Map.of("getMessages", "partial"), body.get("data"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> errors = (List<Map<String, Object>>) body.get("errors");
        assertEquals(1, errors.size());
        assertEquals("one row was dropped", errors.get(0).get("message"));
        assertEquals("Partial", errors.get(0).get("errorType"));
        assertEquals(Map.of("rows", 1), errors.get(0).get("errorInfo"));
        assertEquals(List.of("getMessages"), errors.get(0).get("path"));
        // The token stops working the moment the operation returns, so a late callback resolves nothing.
        assertTrue(callbackSessions.find(token.get()).isEmpty());
    }
}
