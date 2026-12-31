package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.auth.BedrockApiKeys;
import io.floci.aws.services.apigateway.ApiGatewayController;
import io.floci.aws.services.apigateway.ApiGatewayExecuteController;
import io.floci.aws.services.bedrock.BedrockController;
import io.floci.aws.services.bedrockruntime.BedrockRuntimeController;
import io.floci.aws.services.cloudtrail.CloudTrailService;
import io.floci.aws.services.cloudwatch.metrics.PromQlController;
import io.floci.aws.services.glue.iceberg.GlueIcebergController;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamActionRegistry.ModelOperation;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.DecisionRecord;
import io.floci.aws.services.iam.IamPolicyEvaluator.Outcome;
import io.floci.aws.services.iam.IamPolicyEvaluator.PolicyLayer;
import io.floci.aws.services.iam.IamPolicyEvaluator.Refusal;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.RequestPrincipal;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iot.IotController;
import io.floci.aws.services.lambda.LambdaController;
import io.floci.aws.services.route53.Route53Controller;
import io.floci.aws.services.s3.S3Controller;
import io.floci.aws.services.s3.S3ScratchSpace;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3tables.S3TablesController;
import io.floci.aws.services.scheduler.SchedulerController;
import io.floci.aws.services.ssooidc.SsoOidcController;
import io.floci.aws.testutil.LogCapture;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link IamEnforcementFilter#accessDeniedResponse}, focused on
 * the protocol-aware response shape. AWS SDKs hard-fail on wrong-shape error
 * payloads — an XML parser blows up on a leading {@code "{"} and a JSON parser
 * blows up on a leading {@code "<"} — so each protocol has to get the right
 * envelope.
 */
class IamEnforcementFilterTest {

    private static final String KEY_ARN = "arn:aws:kms:us-east-1:111122223333:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String TABLE_ARN = "arn:aws:dynamodb:us-east-1:111122223333:table/MyTable";
    private static final IamAuthorizedActions.HeldUse STARTED_HELD_USE =
            IamAuthorizedActions.heldUses("dynamodb:StartBulkPutItems").getFirst();
    private static final IamAuthorizedActions.Forwarded DECRYPT_THROUGH_S3 = new IamAuthorizedActions.Forwarded(
            "kms:Decrypt", "key", "kms:ViaService", "s3", false, null, null, null, null);

    private EmulatorConfig config;
    private EmulatorConfig.ServicesConfig services;
    private EmulatorConfig.IamServiceConfig iamConfig;
    private AccountResolver accountResolver;
    private IamService iamService;
    private IamPolicyEvaluator evaluator;
    private IamActionRegistry actionRegistry;
    private ResourceArnBuilder arnBuilder;
    private RequestContext requestContext;
    private IamConditionContextResolver conditionContextResolver;
    private ResolvedServiceCatalog catalog;
    private SessionAccountLookup sessionAccountLookup;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class);
        when(config.partitions()).thenReturn(mock(EmulatorConfig.PartitionsConfig.class));
        services = mock(EmulatorConfig.ServicesConfig.class);
        iamConfig = mock(EmulatorConfig.IamServiceConfig.class);
        accountResolver = mock(AccountResolver.class);
        iamService = mock(IamService.class);
        evaluator = mock(IamPolicyEvaluator.class);
        // The filter reads the decision record, which explains whatever the decision stubs of each test decide.
        lenient().when(evaluator.explain(any(), any(), any(), any(), any(), any())).thenAnswer(call -> recordOf(
                evaluator.evaluateResolvedResourcePolicy(call.getArgument(0), call.getArgument(1), call.getArgument(2),
                        call.getArgument(3), call.getArgument(4), call.getArgument(5))));
        lenient().when(evaluator.explain(any(), anyString(), any(), any())).thenAnswer(call -> recordOf(
                evaluator.evaluate(call.<CallerContext>getArgument(0), (List<String>) null, call.getArgument(1),
                        call.getArgument(2), call.getArgument(3))));
        actionRegistry = mock(IamActionRegistry.class);
        when(actionRegistry.operationForRoute(any(), any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(actionRegistry.routedScope(any())).thenAnswer(inv -> inv.getArgument(0));
        arnBuilder = mock(ResourceArnBuilder.class);
        // A forwarded request's service and a held use's target are read from the stubbed services, as the real
        // builder reads them.
        lenient().when(arnBuilder.forwardedService(any())).thenCallRealMethod();
        lenient().when(arnBuilder.heldTarget(any(), any())).thenCallRealMethod();
        requestContext = new RequestContext();
        conditionContextResolver = mock(IamConditionContextResolver.class);
        // A resource's keys come from the stubbed resourceTags and resourceKeys, joined as the real resolver does.
        when(conditionContextResolver.withResourceContext(any(), anyString(), anyString())).thenCallRealMethod();
        // No service says what these requests make, so each resource keeps its contexts, as the real resolver does.
        when(conditionContextResolver.withMadeResources(any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> call.getArgument(5));
        lenient().when(conditionContextResolver.withMade(any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> call.getArgument(5));
        lenient().when(conditionContextResolver.withMadeResourceKeys(any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> call.getArgument(5));
        catalog = mock(ResolvedServiceCatalog.class);
        sessionAccountLookup = mock(SessionAccountLookup.class);

        when(config.services()).thenReturn(services);
        when(services.iam()).thenReturn(iamConfig);
        when(iamConfig.enforcementEnabled()).thenReturn(true);
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(arnBuilder.buildResources(any(), any(), any(), any(), any(), any())).thenReturn(List.of("*"));
        when(arnBuilder.build(any(), any(), any(), any())).thenReturn("*");
        // Default: scopes are already canonical. Alias handling is asserted explicitly below.
        when(catalog.canonicalCredentialScope(anyString())).thenAnswer(inv -> inv.getArgument(0));
        when(catalog.servesRestXml(any())).thenCallRealMethod();
        when(evaluator.evaluateResourcePolicyFor(any(), any(), any(), any(), any()))
                .thenReturn(ResourcePolicyDecision.NEUTRAL);
    }

    private IamEnforcementFilter newFilter() {
        return newFilter(mock(CurrentVertxRequest.class));
    }

    private IamEnforcementFilter newFilter(CurrentVertxRequest currentVertxRequest) {
        return newFilter(currentVertxRequest, mock(CloudTrailService.class));
    }

    private IamEnforcementFilter newFilter(CurrentVertxRequest currentVertxRequest, CloudTrailService cloudTrail) {
        @SuppressWarnings("unchecked")
        Instance<ScpProvider> scpProvider =
                mock(Instance.class);
        when(scpProvider.isResolvable()).thenReturn(false);
        return new IamEnforcementFilter(
                config, accountResolver, iamService, evaluator, actionRegistry, arnBuilder,
                requestContext, conditionContextResolver,
                cloudTrail,
                currentVertxRequest,
                catalog, scpProvider, sessionAccountLookup);
    }

    private IamEnforcementFilter newFilter(ResourceInfo resourceInfo) {
        return newFilter(resourceInfo, Clock.systemUTC());
    }

    private IamEnforcementFilter newFilter(ResourceInfo resourceInfo, Clock clock) {
        @SuppressWarnings("unchecked")
        Instance<ScpProvider> scpProvider = mock(Instance.class);
        when(scpProvider.isResolvable()).thenReturn(false);
        return new IamEnforcementFilter(
                config, accountResolver, iamService, evaluator, actionRegistry,
                new AwsQueryServiceResolver(catalog), arnBuilder, requestContext,
                conditionContextResolver, mock(CloudTrailService.class),
                mock(CurrentVertxRequest.class),
                catalog, scpProvider, sessionAccountLookup, null, null, clock, resourceInfo);
    }

    @ParameterizedTest
    @CsvSource({"aws-cn,GetReusableDelegationSet", "aws-cn,DeleteReusableDelegationSet",
            "aws-us-gov,GetReusableDelegationSet", "aws-us-gov,DeleteReusableDelegationSet"})
    void delegationSetAuthorizationKeepsTheRequestPartitionForAnUnknownRegion(String partition, String operation) {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        String action = "route53:" + operation;
        String auth = "AWS4-HMAC-SHA256 Credential=ASIASESSION/20260629/future-1/route53/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("222233334444");
        requestContext.setRegion("future-1");
        requestContext.setPartition(partition);
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIASESSION");
        when(request.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("route53", request)).thenReturn(action);
        when(iamService.resolveCallerContext(eq("ASIASESSION"), any())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"route53:*","Resource":"*"}]}
                """)));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq(action), any(), isNull()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        newFilter().filter(request);

        verify(arnBuilder).buildResources("route53", action, request, "future-1", "222233334444", partition);
    }

    @Test
    void filterBuildsResourceArnWithRequestContextAccount() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);

        String auth = "AWS4-HMAC-SHA256 Credential=ASIASESSION/20260629/us-east-1/lambda/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("222233334444");
        requestContext.setRegion("us-east-1");

        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIASESSION");
        when(accountResolver.resolve(auth)).thenReturn("000000000000");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("lambda", containerRequest)).thenReturn("lambda:InvokeFunction");
        when(iamService.resolveCallerContext(eq("ASIASESSION"), any()))
                .thenReturn(CallerContext.of(List.of("""
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Allow","Action":"lambda:InvokeFunction",
                           "Resource":"arn:aws:lambda:us-east-1:222233334444:function:fn"}
                        ]}""")));
        when(arnBuilder.buildResources(eq("lambda"), any(), eq(containerRequest), eq("us-east-1"), eq("222233334444"), eq("aws")))
                .thenReturn(List.of("arn:aws:lambda:us-east-1:222233334444:function:fn"));
        when(evaluator.evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("lambda:InvokeFunction"),
                eq("arn:aws:lambda:us-east-1:222233334444:function:fn"),
                isNull()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        when(conditionContextResolver.resolve("lambda", "lambda:InvokeFunction", containerRequest))
                .thenReturn(null);

        IamEnforcementFilter filter = newFilter();

        filter.filter(containerRequest);

        verify(arnBuilder).buildResources(eq("lambda"), any(), eq(containerRequest), eq("us-east-1"), eq("222233334444"), eq("aws"));
    }

    @Test
    void filterAcceptsSigV4aCredentialScope() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);

        String auth = "AWS4-ECDSA-P256-SHA256 Credential=ASIAP256KEY/20260629/s3/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("222233334444");
        requestContext.setRegion("us-east-1");

        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIAP256KEY");
        when(accountResolver.resolve(auth)).thenReturn("000000000000");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("s3", containerRequest)).thenReturn("s3:GetObject");
        when(iamService.resolveCallerContext(eq("ASIAP256KEY"), any()))
                .thenReturn(CallerContext.of(List.of("""
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Allow","Action":"s3:GetObject",
                           "Resource":"arn:aws:s3:::mybucket/obj"}
                        ]}""")));
        when(arnBuilder.buildResources(eq("s3"), any(), eq(containerRequest), eq("us-east-1"), eq("222233334444"), eq("aws")))
                .thenReturn(List.of("arn:aws:s3:::mybucket/obj"));
        when(evaluator.evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("s3:GetObject"),
                eq("arn:aws:s3:::mybucket/obj"),
                any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        when(conditionContextResolver.resolve("s3", "s3:GetObject", containerRequest))
                .thenReturn(null);

        IamEnforcementFilter filter = newFilter();

        filter.filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        verify(evaluator).evaluateResolvedResourcePolicy(
                any(), any(), any(), eq("s3:GetObject"), eq("arn:aws:s3:::mybucket/obj"), any());
    }

    @Test
    void filterAcceptsSigV4aPresignedCredentialScope() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        UriInfo uriInfo = mock(UriInfo.class);
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("X-Amz-Algorithm", "AWS4-ECDSA-P256-SHA256");
        query.add("X-Amz-Credential", "ASIAP256KEY/20260629/s3/aws4_request");
        when(containerRequest.getUriInfo()).thenReturn(uriInfo);
        when(uriInfo.getQueryParameters()).thenReturn(query);

        String synthesizedAuth = "Credential=ASIAP256KEY/20260629/s3/aws4_request";
        requestContext.setAccountId("222233334444");
        requestContext.setRegion("us-east-1");

        when(accountResolver.extractAccessKeyId(synthesizedAuth)).thenReturn("ASIAP256KEY");
        when(accountResolver.resolve(synthesizedAuth)).thenReturn("000000000000");
        when(actionRegistry.resolve("s3", containerRequest)).thenReturn("s3:GetObject");
        when(iamService.resolveCallerContext(eq("ASIAP256KEY"), any()))
                .thenReturn(CallerContext.of(List.of("""
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Allow","Action":"s3:GetObject",
                           "Resource":"arn:aws:s3:::mybucket/obj"}
                        ]}""")));
        when(arnBuilder.buildResources(eq("s3"), any(), eq(containerRequest), eq("us-east-1"), eq("222233334444"), eq("aws")))
                .thenReturn(List.of("arn:aws:s3:::mybucket/obj"));
        when(evaluator.evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("s3:GetObject"),
                eq("arn:aws:s3:::mybucket/obj"),
                isNull()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        IamEnforcementFilter filter = newFilter();

        filter.filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
    }

    @Test
    void jsonProtocolActionComesFromTheTargetNotTheSignedScope() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20260629/us-east-1/lambda/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getHeaderString("X-Amz-Target")).thenReturn("DynamoDB_20120810.PutItem");
        stubClaim(containerRequest, WireProtocol.AWS_JSON_1_0, dynamoDbDescriptor());
        when(iamService.resolveCallerContext(eq("AKIAUSER"), any()))
                .thenReturn(CallerContext.of(List.of("""
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Deny","Action":"dynamodb:*","Resource":"*"}]}""")));
        // Resolve for the serving service only. Left unstubbed the filter would leave through its
        // permissive unknown-action branch and the deny below would never be reached.
        when(actionRegistry.resolve("dynamodb", containerRequest)).thenReturn("dynamodb:PutItem");
        when(arnBuilder.buildResources(eq("dynamodb"), any(), eq(containerRequest), eq("us-east-1"), eq("000000000000"), eq("aws")))
                .thenReturn(List.of("*"));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("dynamodb:PutItem"), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);

        newFilter().filter(containerRequest);

        // Resolved as the serving service, and the deny on that service actually lands.
        verify(actionRegistry).resolve(eq("dynamodb"), eq(containerRequest));
        ArgumentCaptor<Response> denied = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(denied.capture());
        assertEquals(400, denied.getValue().getStatus());
    }

    @ParameterizedTest
    @CsvSource({
            "AWS_JSON_1_0, application/json, 400",
            "AWS_JSON_1_1, application/json, 400",
            "REST, application/x-amz-json-1.1, 403",
            "REST, '', 403"
    })
    void denialStatusUsesTheClaimedProtocolRatherThanContentType(WireProtocol protocol, String contentType,
                                                               int expectedStatus) {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20260629/us-east-1/dynamodb/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getMediaType()).thenAnswer(invocation -> MediaType.valueOf(contentType));
        when(containerRequest.getHeaderString("Content-Type")).thenReturn(contentType);
        stubClaim(containerRequest, protocol, dynamoDbDescriptor());
        when(iamService.resolveCallerContext(eq("AKIAUSER"), any())).thenReturn(CallerContext.of(List.of()));
        // A REST-claimed request resolves from its route, the others from the registry's full rules.
        lenient().when(actionRegistry.resolve("dynamodb", containerRequest)).thenReturn("dynamodb:PutItem");
        lenient().when(actionRegistry.resolveRoute("dynamodb", containerRequest)).thenReturn("dynamodb:PutItem");
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("dynamodb:PutItem"), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);

        newFilter().filter(containerRequest);

        ArgumentCaptor<Response> denied = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(denied.capture());
        assertEquals(expectedStatus, denied.getValue().getStatus());
        assertEquals(MediaType.APPLICATION_JSON_TYPE, denied.getValue().getMediaType());
        assertTrue(entityString(denied.getValue()).contains("\"__type\":\"AccessDeniedException\""));
        // A caller IAM resolves no ARN for is named by its key in a user's place; the reason is the record's.
        assertTrue(entityString(denied.getValue()).contains("User: arn:aws:iam::000000000000:user/AKIAUSER is not "
                + "authorized to perform: dynamodb:PutItem on resource: "), entityString(denied.getValue()));
        assertTrue(entityString(denied.getValue())
                .contains("because no identity-based policy allows the dynamodb:PutItem action"));
    }

    @Test
    void aRefusalIsLoggedWithTheCallersArnBesideItsKey() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=ASIAAPP/20260629/us-east-1/dynamodb/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        String session = "arn:aws:sts::000000000000:assumed-role/app-role/app-session";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIAAPP");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getMediaType()).thenReturn(MediaType.APPLICATION_JSON_TYPE);
        when(containerRequest.getHeaderString("Content-Type")).thenReturn("application/json");
        stubClaim(containerRequest, WireProtocol.AWS_JSON_1_0, dynamoDbDescriptor());
        when(iamService.resolveCallerContext(eq("ASIAAPP"), any()))
                .thenReturn(new CallerContext(List.of(), null, null, null, session));
        lenient().when(actionRegistry.resolve("dynamodb", containerRequest)).thenReturn("dynamodb:PutItem");
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("dynamodb:PutItem"), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);

        List<String> logged = LogCapture.formattedFromThisThread(IamEnforcementFilter.class,
                () -> newFilter().filter(containerRequest)).stream()
                .filter(line -> line.startsWith("IAM enforcement DENY")).toList();

        assertEquals(1, logged.size(), logged.toString());
        assertTrue(logged.get(0).startsWith("IAM enforcement DENY: akid=ASIAAPP caller=" + session
                + " action=dynamodb:PutItem resource="), logged.get(0));
    }

    @Test
    void theServingScopeIsTheServicesOwnNamespaceNotJustAnySigningAlias() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20260629/us-east-1/lambda/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        // Pricing signs under both "pricing" and "api.pricing"; only the former names its actions.
        stubClaim(containerRequest, WireProtocol.AWS_JSON_1_1, pricingDescriptor());
        when(iamService.resolveCallerContext(eq("AKIAUSER"), any())).thenReturn(CallerContext.of(List.of()));

        newFilter().filter(containerRequest);

        verify(actionRegistry).resolve(eq("pricing"), eq(containerRequest));
    }

    private static ServiceDescriptor pricingDescriptor() {
        return new ServiceDescriptor("pricing", "pricing", true, true, null, null, 5000L, null,
                ServiceProtocol.JSON, Set.of(ServiceProtocol.JSON), Set.of("AWSPriceListService."),
                Set.of("pricing", "api.pricing"), Set.of(), Set.of(), Set.of());
    }

    @Test
    void aScopeTheTargetsServiceAcceptsIsLeftAlone() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20260629/us-east-1/dynamodb/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getHeaderString("X-Amz-Target")).thenReturn("DynamoDB_20120810.PutItem");
        stubClaim(containerRequest, WireProtocol.AWS_JSON_1_0, dynamoDbDescriptor());
        when(iamService.resolveCallerContext(eq("AKIAUSER"), any())).thenReturn(CallerContext.of(List.of()));

        newFilter().filter(containerRequest);

        verify(actionRegistry).resolve(eq("dynamodb"), eq(containerRequest));
    }

    @Test
    void aTargetHeaderOnARequestThatIsNotDispatchedOnItDoesNotMoveTheAuthorization() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20260629/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getHeaderString("X-Amz-Target")).thenReturn("DynamoDB_20120810.DescribeTable");
        lenient().when(catalog.matchTarget("DynamoDB_20120810.DescribeTable")).thenReturn(Optional.of(
                new ServiceCatalog.TargetMatch(dynamoDbDescriptor(), "DynamoDB_20120810.", "DescribeTable")));
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY)).thenReturn(ProtocolClaim.rest());
        when(iamService.resolveCallerContext(eq("AKIAUSER"), any())).thenReturn(CallerContext.of(List.of()));

        newFilter().filter(containerRequest);

        verify(actionRegistry).resolveRoute(eq("s3"), eq(containerRequest));
        // Nor does the header name the action: a REST request never reaches the header-reading rules.
        verify(actionRegistry, never()).resolve(any(), any());
    }

    @Test
    void restRouteAuthorizesTheServiceThatMatchedTheRequest() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20260924/us-east-1/iam/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        requestContext.setRegion("us-east-1");
        requestContext.setPartition("aws");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(ProtocolClaim.rest());
        when(catalog.servicesOf(ApiGatewayController.class))
                .thenReturn(List.of(descriptor("apigateway", ServiceProtocol.REST_JSON,
                        Set.of("apigateway", "execute-api"), ApiGatewayController.class)));
        when(actionRegistry.resolveRoute("apigateway", containerRequest)).thenReturn("apigateway:POST");
        when(iamService.resolveCallerContext(eq("AKIAUSER"), any())).thenReturn(CallerContext.of(List.of()));

        IamEnforcementFilter filter = newFilter(resourceInfo(ApiGatewayController.class));
        filter.filter(containerRequest);

        verify(actionRegistry).resolveRoute("apigateway", containerRequest);
        verify(actionRegistry, never()).resolveRoute("iam", containerRequest);
        verify(arnBuilder).buildResources("apigateway", "apigateway:POST", containerRequest, "us-east-1",
                "000000000000", "aws");
        verify(conditionContextResolver).resolve("apigateway", "apigateway:POST", containerRequest);
    }

    /**
     * The user guide's PromQL permissions give a query {@code cloudwatch:ListMetrics} beside
     * {@code cloudwatch:GetMetricData} on every request ("you need both"), which the generated table gives
     * {@code cloudwatch:QueryMetrics} as a companion with {@code always}: a caller allowed the query's own action alone
     * is refused, as the companion's action.
     */
    @Test
    void aCompanionEveryRequestNeedsIsCheckedWhateverTheRequestSets() {
        ContainerRequestContext containerRequest = promQlQuery();
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("cloudwatch:GetMetricData"), any(),
                any())).thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("cloudwatch:ListMetrics"), any(),
                any())).thenReturn(IamPolicyEvaluator.Decision.DENY);

        newFilter(resourceInfo(PromQlController.class)).filter(containerRequest);

        ArgumentCaptor<Response> refusal = ArgumentCaptor.forClass(Response.class);
        verify(containerRequest).abortWith(refusal.capture());
        assertEquals(403, refusal.getValue().getStatus());
        assertTrue(String.valueOf(refusal.getValue().getEntity()).contains("cloudwatch:ListMetrics"),
                String.valueOf(refusal.getValue().getEntity()));
    }

    @Test
    void aCallerAllowedTheCompanionEveryRequestNeedsIsServed() {
        ContainerRequestContext containerRequest = promQlQuery();
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        newFilter(resourceInfo(PromQlController.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        verify(evaluator).evaluateResolvedResourcePolicy(any(), any(), any(), eq("cloudwatch:ListMetrics"), any(),
                any());
    }

    /** A signed REST request on a route naming {@code cloudwatch:QueryMetrics} as its generated IAM operation. */
    private ContainerRequestContext promQlQuery() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20260924/us-east-1/monitoring/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        requestContext.setRegion("us-east-1");
        requestContext.setPartition("aws");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY)).thenReturn(ProtocolClaim.rest());
        when(catalog.servicesOf(PromQlController.class)).thenReturn(List.of(descriptor("cloudwatch",
                ServiceProtocol.QUERY, Set.of("cloudwatch"), PromQlController.class)));
        when(actionRegistry.resolveMatchedRoute(eq("cloudwatch"), any())).thenReturn("cloudwatch:GetMetricData");
        when(actionRegistry.matchedRouteOperation(eq("cloudwatch"), any())).thenReturn("cloudwatch:QueryMetrics");
        when(iamService.resolveCallerContext(eq("AKIAUSER"), any())).thenReturn(CallerContext.of(List.of()));
        return containerRequest;
    }

    /**
     * The Bedrock user guide's reranking permissions say a Rerank needs "both the bedrock:Rerank and
     * bedrock:InvokeModel actions", the latter "optionally scoped to the reranking models", and the API reference names
     * the model in the request's {@code modelArn} ("The ARN of the reranker model."): a caller refused
     * {@code bedrock:InvokeModel} on that model is refused, as that action.
     */
    @Test
    void aRerankIsRefusedWhenItsCallerMayNotInvokeTheRerankerModelItNames() throws Exception {
        ContainerRequestContext containerRequest = agentRuntimeRequest("bedrock:Rerank", rerank(RERANKER));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:InvokeModel"), eq(RERANKER),
                any())).thenReturn(IamPolicyEvaluator.Decision.DENY);

        newFilter(resourceInfo(BedrockRuntimeController.class)).filter(containerRequest);

        ArgumentCaptor<Response> refusal = ArgumentCaptor.forClass(Response.class);
        verify(containerRequest).abortWith(refusal.capture());
        assertEquals(403, refusal.getValue().getStatus());
        assertTrue(String.valueOf(refusal.getValue().getEntity()).contains("bedrock:InvokeModel"),
                String.valueOf(refusal.getValue().getEntity()));
    }

    @Test
    void aRerankWhoseCallerMayInvokeItsRerankerModelIsServed() throws Exception {
        ContainerRequestContext containerRequest = agentRuntimeRequest("bedrock:Rerank", rerank(RERANKER));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        newFilter(resourceInfo(BedrockRuntimeController.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        verify(evaluator).evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:InvokeModel"),
                eq(RERANKER), any());
    }

    /**
     * A RetrieveAndGenerate using a reranker model needs "the bedrock:RetrieveAndGenerate, bedrock:Rerank, and
     * bedrock:InvokeModel actions", the last "optionally scoped to the reranking models and to the models to use for
     * generating responses": bedrock:Rerank on {@code *}, as the Service Reference gives it no resource type, and
     * bedrock:InvokeModel on the reranker model and on the one generating the response.
     */
    @Test
    void aRetrieveAndGenerateNamingARerankerModelIsCheckedForRerankAndForInvokingBothModels() throws Exception {
        ContainerRequestContext containerRequest = agentRuntimeRequest("bedrock:RetrieveAndGenerate",
                retrieveAndGenerate(RERANKER));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        newFilter(resourceInfo(BedrockRuntimeController.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        verify(evaluator).evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:Rerank"), eq("*"), any());
        verify(evaluator).evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:InvokeModel"),
                eq(RERANKER), any());
        verify(evaluator).evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:InvokeModel"),
                eq(GENERATOR), any());
    }

    @Test
    void aRetrieveAndGenerateNamingNoRerankerModelNeedsNeitherRerankNorInvokeModel() throws Exception {
        ContainerRequestContext containerRequest = agentRuntimeRequest("bedrock:RetrieveAndGenerate",
                retrieveAndGenerate(null));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        newFilter(resourceInfo(BedrockRuntimeController.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        verify(evaluator, never()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:Rerank"), any(),
                any());
        verify(evaluator, never()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:InvokeModel"),
                any(), any());
    }

    /**
     * The API reference says the member holds "The ARN of the reranker model", and no source says what another value
     * names: a model ID there names no model the companion is checked on, though it still uses a reranker.
     */
    @Test
    void aRerankerModelGivenByNoArnNamesNoModelToCheck() throws Exception {
        ContainerRequestContext containerRequest = agentRuntimeRequest("bedrock:RetrieveAndGenerate",
                retrieveAndGenerate("amazon.rerank-v1:0"));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        newFilter(resourceInfo(BedrockRuntimeController.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        verify(evaluator).evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:Rerank"), eq("*"), any());
        verify(evaluator).evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:InvokeModel"),
                eq(GENERATOR), any());
        verify(evaluator, never()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:InvokeModel"),
                eq("amazon.rerank-v1:0"), any());
    }

    /**
     * The Bedrock user guide's trusted access programs give a caller of an organization's data retention storage
     * "bedrock:*OrganizationDataRetentionStorage, plus organizations:DescribeOrganization on *", for the programs of
     * the model providers the operation's {@code {modelProvider}} names: a caller refused that action is refused.
     */
    @Test
    void anOrganizationsDataRetentionStorageIsRefusedWhenItsCallerMayNotDescribeTheOrganization() {
        ContainerRequestContext containerRequest = bedrockRequest("PUT",
                "/v1/data_retention/organization-storage/openai", "bedrock:PutOrganizationDataRetentionStorage");
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("organizations:DescribeOrganization"),
                eq("*"), any())).thenReturn(IamPolicyEvaluator.Decision.DENY);

        newFilter(resourceInfo(BedrockController.class)).filter(containerRequest);

        ArgumentCaptor<Response> refusal = ArgumentCaptor.forClass(Response.class);
        verify(containerRequest).abortWith(refusal.capture());
        assertEquals(403, refusal.getValue().getStatus());
        assertTrue(String.valueOf(refusal.getValue().getEntity()).contains("organizations:DescribeOrganization"),
                String.valueOf(refusal.getValue().getEntity()));
    }

    /**
     * The OpenAI program's caller permissions give a project's data retention storage
     * "bedrock:*ProjectDataRetentionStorage, bedrock:UpdateProject, and bedrock:GetProject on the project ARN".
     */
    @Test
    void anOpenAiProjectsDataRetentionStorageIsCheckedForUpdatingAndGettingItsProject() {
        ContainerRequestContext containerRequest = bedrockRequest("PUT",
                "/v1/projects/proj-1/data_retention/storage/openai", "bedrock:PutProjectDataRetentionStorage");
        when(arnBuilder.buildResources(eq("bedrock"), any(), eq(containerRequest), eq("us-east-1"),
                eq("000000000000"), eq("aws"))).thenReturn(List.of(PROJECT));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        newFilter(resourceInfo(BedrockController.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        verify(evaluator).evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:UpdateProject"),
                eq(PROJECT), any());
        verify(evaluator).evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:GetProject"), eq(PROJECT),
                any());
    }

    /** The Anthropic program's caller permissions give a project's data retention storage its own actions only. */
    @Test
    void anAnthropicProjectsDataRetentionStorageNeedsNoActionOnItsProjectButItsOwn() {
        ContainerRequestContext containerRequest = bedrockRequest("PUT",
                "/v1/projects/proj-1/data_retention/storage/anthropic", "bedrock:PutProjectDataRetentionStorage");
        when(arnBuilder.buildResources(eq("bedrock"), any(), eq(containerRequest), eq("us-east-1"),
                eq("000000000000"), eq("aws"))).thenReturn(List.of(PROJECT));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        newFilter(resourceInfo(BedrockController.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        verify(evaluator, never()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:UpdateProject"),
                any(), any());
        verify(evaluator, never()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:GetProject"),
                any(), any());
    }

    /**
     * The Bedrock user guide gives "bedrock:RenderPrompt – Required to invoke a prompt from Prompt management", for
     * "model invocation (InvokeModel(WithResponseStream) and Converse(Stream))", and the API reference's modelId takes
     * its ARN ("If you use a prompt created through Prompt management, specify the ARN of the prompt version."): a
     * Converse naming a prompt version whose caller is refused bedrock:RenderPrompt on it is refused, as that action.
     */
    @Test
    void aConverseNamingAPromptIsRefusedWhenItsCallerMayNotRenderIt() {
        ContainerRequestContext containerRequest = bedrockRuntimeRequest(
                "/model/" + URLEncoder.encode(PROMPT_VERSION, StandardCharsets.UTF_8) + "/converse",
                "bedrock:InvokeModel", "bedrock:Converse");
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:RenderPrompt"),
                eq(PROMPT_VERSION), any())).thenReturn(IamPolicyEvaluator.Decision.DENY);

        newFilter(resourceInfo(BedrockRuntimeController.class)).filter(containerRequest);

        ArgumentCaptor<Response> refusal = ArgumentCaptor.forClass(Response.class);
        verify(containerRequest).abortWith(refusal.capture());
        assertEquals(403, refusal.getValue().getStatus());
        assertTrue(String.valueOf(refusal.getValue().getEntity()).contains("bedrock:RenderPrompt"),
                String.valueOf(refusal.getValue().getEntity()));
    }

    @Test
    void anInvokeModelNamingAPromptIsCheckedForRenderingThatPrompt() {
        String prompt = "arn:aws:bedrock:us-east-1:000000000000:prompt/PROMPT12345";
        ContainerRequestContext containerRequest = bedrockRuntimeRequest(
                "/model/" + URLEncoder.encode(prompt, StandardCharsets.UTF_8) + "/invoke", "bedrock:InvokeModel",
                "bedrock:InvokeModel");
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        newFilter(resourceInfo(BedrockRuntimeController.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        verify(evaluator).evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:RenderPrompt"), eq(prompt),
                any());
    }

    /** A Converse naming a foundation model invokes no prompt, and needs no bedrock:RenderPrompt. */
    @Test
    void aConverseNamingAModelIsNotCheckedForRenderingAPrompt() {
        ContainerRequestContext containerRequest = bedrockRuntimeRequest("/model/amazon.nova-pro-v1:0/converse",
                "bedrock:InvokeModel", "bedrock:Converse");
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        newFilter(resourceInfo(BedrockRuntimeController.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        verify(evaluator, never()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:RenderPrompt"),
                any(), any());
    }

    private static final String PROJECT = "arn:aws:bedrock:us-east-1:000000000000:project/proj-1";
    private static final String PROMPT_VERSION = "arn:aws:bedrock:us-east-1:000000000000:prompt/PROMPT12345:1";

    /** A signed REST JSON request of the Bedrock control plane sent with {@code method} to {@code path}. */
    private ContainerRequestContext bedrockRequest(String method, String path, String operation) {
        return bedrockRequest(BedrockController.class, method, path, operation);
    }

    /**
     * A signed REST JSON request of Bedrock Runtime sent with POST to {@code path}, its route checked as
     * {@code action} for {@code operation}.
     */
    private ContainerRequestContext bedrockRuntimeRequest(String path, String action, String operation) {
        ContainerRequestContext containerRequest = bedrockRequest(BedrockRuntimeController.class, "POST", path,
                action);
        when(actionRegistry.operationForRoute("bedrock", action, containerRequest)).thenReturn(operation);
        return containerRequest;
    }

    /** A signed REST JSON request to {@code controller} sent with {@code method} to {@code path}. */
    private ContainerRequestContext bedrockRequest(Class<?> controller, String method, String path, String operation) {
        ContainerRequestContext containerRequest = signedBedrockRequest(controller, operation);
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uriInfo.getPath()).thenReturn(path);
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost" + path));
        when(uriInfo.getBaseUri()).thenReturn(URI.create("http://localhost/"));
        when(containerRequest.getUriInfo()).thenReturn(uriInfo);
        when(containerRequest.getMethod()).thenReturn(method);
        when(containerRequest.getHeaders()).thenReturn(new MultivaluedHashMap<>());
        return containerRequest;
    }

    /** A REST JSON request signed for Bedrock in us-east-1 by a caller, its route naming {@code operation}. */
    private ContainerRequestContext signedBedrockRequest(Class<?> controller, String operation) {
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20260924/us-east-1/bedrock/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        ContainerRequestContext containerRequest = restRequest(auth, "bedrock", ServiceProtocol.REST_JSON, controller,
                operation);
        requestContext.setAccountId("000000000000");
        requestContext.setRegion("us-east-1");
        requestContext.setPartition("aws");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(iamService.resolveCallerContext(eq("AKIAUSER"), any())).thenReturn(CallerContext.of(List.of()));
        return containerRequest;
    }

    private static final String RERANKER = "arn:aws:bedrock:us-east-1::foundation-model/amazon.rerank-v1:0";
    private static final String GENERATOR = "arn:aws:bedrock:us-east-1::foundation-model/amazon.nova-pro-v1:0";

    /** A Rerank request body naming {@code model} as its reranker model. */
    private static String rerank(String model) {
        return "{\"queries\":[{\"type\":\"TEXT\",\"textQuery\":{\"text\":\"q\"}}],"
                + "\"sources\":[{\"type\":\"INLINE\",\"inlineDocumentSource\":{\"type\":\"TEXT\","
                + "\"textDocument\":{\"text\":\"d\"}}}],\"rerankingConfiguration\":{\"type\":"
                + "\"BEDROCK_RERANKING_MODEL\",\"bedrockRerankingConfiguration\":{\"modelConfiguration\":"
                + "{\"modelArn\":\"" + model + "\"}}}}";
    }

    /**
     * A RetrieveAndGenerate request body generating its response with {@link #GENERATOR}, reranking its vector search's
     * results with {@code reranker} where it is not null.
     */
    private static String retrieveAndGenerate(String reranker) {
        String reranking = reranker == null ? "" : ",\"rerankingConfiguration\":{\"type\":"
                + "\"BEDROCK_RERANKING_MODEL\",\"bedrockRerankingConfiguration\":{\"modelConfiguration\":"
                + "{\"modelArn\":\"" + reranker + "\"}}}";
        return "{\"input\":{\"text\":\"q\"},\"retrieveAndGenerateConfiguration\":{\"type\":\"KNOWLEDGE_BASE\","
                + "\"knowledgeBaseConfiguration\":{\"knowledgeBaseId\":\"KB12345678\",\"modelArn\":\"" + GENERATOR
                + "\",\"retrievalConfiguration\":{\"vectorSearchConfiguration\":{\"numberOfResults\":5"
                + reranking + "}}}}}";
    }

    /**
     * A signed REST JSON request of the Agents for Amazon Bedrock Runtime, which Floci does not serve, sent with POST to
     * the route botocore gives {@code operation} ({@code /rerank}, {@code /retrieveAndGenerate}), sending {@code body}.
     */
    private ContainerRequestContext agentRuntimeRequest(String operation, String body) throws Exception {
        String name = operation.substring(operation.indexOf(':') + 1);
        ContainerRequestContext containerRequest = bedrockRequest(BedrockRuntimeController.class, "POST",
                "/" + Character.toLowerCase(name.charAt(0)) + name.substring(1), operation);
        when(containerRequest.getProperty(IamConditionContextResolver.BUFFERED_JSON_BODY))
                .thenReturn(new ObjectMapper().readTree(body));
        return containerRequest;
    }

    /**
     * The S3 User Guide gives S3 Tables' Iceberg loadTable {@code s3tables:GetTableData} after its own
     * {@code s3tables:GetTableMetadataLocation}, which every request of its documented route needs: a caller allowed
     * the operation's own action alone is refused, as the route's companion action.
     */
    @Test
    void aDocumentedRoutesCompanionIsCheckedOnEveryRequestOfIt() {
        ContainerRequestContext containerRequest = icebergLoadTable();
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("s3tables:GetTableMetadataLocation"),
                any(), any())).thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("s3tables:GetTableData"), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);

        newFilter(resourceInfo(S3TablesController.class)).filter(containerRequest);

        ArgumentCaptor<Response> refusal = ArgumentCaptor.forClass(Response.class);
        verify(containerRequest).abortWith(refusal.capture());
        assertEquals(403, refusal.getValue().getStatus());
        assertTrue(String.valueOf(refusal.getValue().getEntity()).contains("s3tables:GetTableData"),
                String.valueOf(refusal.getValue().getEntity()));
    }

    @Test
    void aCallerAllowedADocumentedRoutesCompanionIsServed() {
        ContainerRequestContext containerRequest = icebergLoadTable();
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        newFilter(resourceInfo(S3TablesController.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        verify(evaluator).evaluateResolvedResourcePolicy(any(), any(), any(), eq("s3tables:GetTableData"), any(),
                any());
    }

    /**
     * The S3 User Guide gives S3 Tables' Iceberg createTable {@code s3tables:PutTableData} after its own
     * {@code s3tables:CreateTable}, and the Service Reference gives that action a table, not the table bucket
     * CreateTable acts on: it is checked on the table the request creates in the bucket its {@code {prefix}} names.
     */
    @Test
    void aDocumentedRoutesCompanionIsCheckedOnTheResourceOfItsTypeTheOperationCreates() {
        String bucket = "arn:aws:s3tables:us-east-1:000000000000:bucket/lake";
        ContainerRequestContext containerRequest = iceberg("POST", "/namespaces/analytics/tables",
                "s3tables:CreateTable");
        when(arnBuilder.buildResources(eq("s3tables"), any(), eq(containerRequest), eq("us-east-1"),
                eq("000000000000"), eq("aws"))).thenReturn(List.of(bucket));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("s3tables:PutTableData"), eq(bucket),
                any())).thenReturn(IamPolicyEvaluator.Decision.DENY);

        newFilter(resourceInfo(S3TablesController.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        verify(evaluator).evaluateResolvedResourcePolicy(any(), any(), any(), eq("s3tables:CreateTable"), eq(bucket),
                any());
        verify(evaluator).evaluateResolvedResourcePolicy(any(), any(), any(), eq("s3tables:PutTableData"),
                eq(bucket + "/table/*"), any());
        verify(evaluator, never()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("s3tables:PutTableData"),
                eq(bucket), any());
    }

    /** A signed Iceberg REST loadTable S3 Tables' route filter moved under its internal prefix, as it moves its own. */
    private ContainerRequestContext icebergLoadTable() {
        return iceberg("GET", "/namespaces/analytics/tables/events", "s3tables:GetTableMetadataLocation");
    }

    /**
     * A signed Iceberg REST request of the table bucket {@code lake} to the path {@code tail} under its prefix, which
     * S3 Tables' route filter moved under its internal prefix, as it moves its own, taken as {@code operation}.
     */
    private ContainerRequestContext iceberg(String method, String tail, String operation) {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20260924/us-east-1/s3tables/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        requestContext.setRegion("us-east-1");
        requestContext.setPartition("aws");
        String path = "/_s3tables/iceberg/v1/"
                + URLEncoder.encode("arn:aws:s3tables:us-east-1:000000000000:bucket/lake", StandardCharsets.UTF_8)
                + tail;
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uriInfo.getPath()).thenReturn(path);
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost" + path));
        when(uriInfo.getBaseUri()).thenReturn(URI.create("http://localhost/"));
        when(containerRequest.getUriInfo()).thenReturn(uriInfo);
        when(containerRequest.getMethod()).thenReturn(method);
        when(containerRequest.getHeaders()).thenReturn(new MultivaluedHashMap<>());
        when(containerRequest.getProperty(SignedServiceRoute.INTERNAL_PREFIX_PROPERTY))
                .thenReturn("/_s3tables");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY)).thenReturn(ProtocolClaim.rest());
        when(catalog.servicesOf(S3TablesController.class)).thenReturn(List.of(descriptor("s3tables",
                ServiceProtocol.REST_JSON, Set.of("s3tables"), S3TablesController.class)));
        when(actionRegistry.resolveRoute("s3tables", containerRequest)).thenReturn(operation);
        when(iamService.resolveCallerContext(eq("AKIAUSER"), any())).thenReturn(CallerContext.of(List.of()));
        return containerRequest;
    }

    @Test
    void schedulerResourcesAreReadFromTheTableInTheRequestsPartition() {
        // A Region no partition publishes takes the deployment's partition, which Scheduler mints its ARNs in, on the
        // operation the request is dispatched as, which the table of request resources reads.
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20260924/xx-local-1/scheduler/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        requestContext.setRegion("xx-local-1");
        requestContext.setPartition("aws-cn");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(ProtocolClaim.rest());
        when(catalog.servicesOf(SchedulerController.class))
                .thenReturn(List.of(descriptor("scheduler", ServiceProtocol.JSON,
                        Set.of("scheduler"), SchedulerController.class)));
        when(actionRegistry.resolveRoute("scheduler", containerRequest)).thenReturn("scheduler:GetSchedule");
        when(arnBuilder.buildResources(any(), any(), any(), any(), any(), any())).thenReturn(List.of("*"));
        when(iamService.resolveCallerContext(eq("AKIAUSER"), any())).thenReturn(CallerContext.of(List.of()));

        newFilter(resourceInfo(SchedulerController.class)).filter(containerRequest);

        verify(arnBuilder).buildResources("scheduler", "scheduler:GetSchedule", containerRequest, "xx-local-1",
                "000000000000", "aws-cn");
    }

    @Test
    void apiGatewayResourcesAreBuiltInTheRequestsPartition() {
        // A Region no partition publishes takes the deployment's partition, the one its path ARNs are in, on the
        // operation the request is dispatched as, which the table of request resources reads.
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20260924/xx-local-1/apigateway/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        requestContext.setRegion("xx-local-1");
        requestContext.setPartition("aws-cn");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(ProtocolClaim.rest());
        when(catalog.servicesOf(ApiGatewayController.class))
                .thenReturn(List.of(descriptor("apigateway", ServiceProtocol.REST_JSON,
                        Set.of("apigateway", "execute-api"), ApiGatewayController.class)));
        when(actionRegistry.resolveRoute("apigateway", containerRequest)).thenReturn("apigateway:GET");
        when(arnBuilder.buildResources(any(), any(), any(), any(), any(), any())).thenReturn(List.of("*"));
        when(iamService.resolveCallerContext(eq("AKIAUSER"), any())).thenReturn(CallerContext.of(List.of()));

        newFilter(resourceInfo(ApiGatewayController.class)).filter(containerRequest);

        verify(arnBuilder).buildResources("apigateway", "apigateway:GET", containerRequest, "xx-local-1",
                "000000000000", "aws-cn");
    }

    @Test
    void s3RouteDoesNotUseApiGatewayRules() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20260924/us-east-1/iam/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(ProtocolClaim.rest());
        when(catalog.servicesOf(S3Controller.class))
                .thenReturn(List.of(descriptor("s3", ServiceProtocol.REST_XML,
                        Set.of("s3", "s3express"), S3Controller.class)));
        when(actionRegistry.resolveRoute("s3", containerRequest)).thenReturn("s3:CreateBucket");
        when(iamService.resolveCallerContext(eq("AKIAUSER"), any())).thenReturn(CallerContext.of(List.of()));

        IamEnforcementFilter filter = newFilter(resourceInfo(S3Controller.class));
        filter.filter(containerRequest);

        verify(actionRegistry).resolveRoute("s3", containerRequest);
        verify(actionRegistry, never()).resolveRoute("apigateway", containerRequest);
    }

    @Test
    void queryActionAuthorizesTheServiceSelectedByDispatch() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20260924/us-east-1/lambda/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        requestContext.setRegion("us-east-1");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        stubQueryRequest(containerRequest);
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(new ProtocolClaim(WireProtocol.AWS_QUERY, null, null, null));
        when(actionRegistry.queryAction(containerRequest)).thenReturn("CreateUser");
        when(catalog.byCredentialScope("lambda")).thenReturn(Optional.of(
                descriptor("lambda", ServiceProtocol.REST_JSON, Set.of("lambda"), null)));
        when(catalog.byExternalKey("iam")).thenReturn(Optional.of(
                descriptor("iam", ServiceProtocol.QUERY, Set.of("iam"), null)));
        when(iamService.resolveCallerContext(eq("AKIAUSER"), any())).thenReturn(CallerContext.of(List.of()));

        newFilter().filter(containerRequest);

        verify(actionRegistry).queryAction(containerRequest);
        verify(actionRegistry, never()).resolve("lambda", containerRequest);
        verify(arnBuilder).buildResources(eq("iam"), any(), eq(containerRequest), eq("us-east-1"), eq("000000000000"), eq("aws"));
        verify(conditionContextResolver).resolve("iam", "iam:CreateUser", containerRequest);
    }

    @Test
    void queryActionUsesTheDispatchServiceWithoutAProtocolClaim() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20260924/us-east-1/lambda/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        requestContext.setRegion("us-east-1");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        stubQueryRequest(containerRequest);
        when(actionRegistry.queryAction(containerRequest)).thenReturn("CreateUser");
        when(catalog.byCredentialScope("lambda")).thenReturn(Optional.of(
                descriptor("lambda", ServiceProtocol.REST_JSON, Set.of("lambda"), null)));
        when(catalog.byExternalKey("iam")).thenReturn(Optional.of(
                descriptor("iam", ServiceProtocol.QUERY, Set.of("iam"), null)));
        when(iamService.resolveCallerContext(eq("AKIAUSER"), any())).thenReturn(CallerContext.of(List.of()));

        newFilter().filter(containerRequest);

        verify(actionRegistry).queryAction(containerRequest);
        verify(actionRegistry, never()).resolve("lambda", containerRequest);
        verify(arnBuilder).buildResources(eq("iam"), any(), eq(containerRequest), eq("us-east-1"), eq("000000000000"), eq("aws"));
        verify(conditionContextResolver).resolve("iam", "iam:CreateUser", containerRequest);
    }

    private static void stubQueryRequest(ContainerRequestContext ctx) {
        UriInfo uriInfo = mock(UriInfo.class);
        when(ctx.getMethod()).thenReturn("POST");
        when(ctx.getUriInfo()).thenReturn(uriInfo);
        when(uriInfo.getPath()).thenReturn("");
        when(ctx.getMediaType()).thenReturn(MediaType.APPLICATION_FORM_URLENCODED_TYPE);
    }

    private static void stubClaim(ContainerRequestContext ctx, WireProtocol protocol,
                                  ServiceDescriptor descriptor) {
        when(ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(new ProtocolClaim(protocol, descriptor, null, null));
    }

    private static ServiceDescriptor dynamoDbDescriptor() {
        return new ServiceDescriptor("dynamodb", "dynamodb", true, true, "dynamodb", "memory", 0L, null,
                ServiceProtocol.JSON, Set.of(ServiceProtocol.JSON), Set.of("DynamoDB_20120810."),
                Set.of("dynamodb"), Set.of(), Set.of(), Set.of());
    }

    private static ResourceInfo resourceInfo(Class<?> resourceClass) {
        ResourceInfo resourceInfo = mock(ResourceInfo.class);
        doReturn(resourceClass).when(resourceInfo).getResourceClass();
        return resourceInfo;
    }

    private static ServiceDescriptor descriptor(String service, ServiceProtocol protocol,
                                                Set<String> scopes, Class<?> resourceClass) {
        Set<Class<?>> resourceClasses = resourceClass == null ? Set.of() : Set.of(resourceClass);
        return new ServiceDescriptor(service, service, true, true, service, "memory", 0L,
                null, protocol, Set.of(protocol), Set.of(), scopes, Set.of(), resourceClasses, Set.of());
    }

    @Test
    void unknownAccessKeyIsRejectedInsteadOfBypassingEnforcement() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIADOESNOTEXIST0000/20260629/us-east-1/lambda/aws4_request, "
                + "SignedHeaders=host, Signature=garbage";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIADOESNOTEXIST0000");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("lambda", containerRequest)).thenReturn("lambda:InvokeFunction");
        when(iamService.resolveCallerContext(eq("AKIADOESNOTEXIST0000"), any())).thenReturn(null);
        when(iamService.isKnownAccessKey("AKIADOESNOTEXIST0000")).thenReturn(false);

        newFilter().filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(403, response.getValue().getStatus());
        assertTrue(response.getValue().getEntity().toString().contains("UnrecognizedClientException"),
                response.getValue().getEntity().toString());
        verifyNoInteractions(evaluator);
    }

    @Test
    void unknownAccessKeyOnAnS3RequestIsRejectedWithTheS3ErrorCode() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIADOESNOTEXIST0000/20260629/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=garbage";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIADOESNOTEXIST0000");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("s3", containerRequest)).thenReturn("s3:GetObject");
        when(iamService.resolveCallerContext(eq("AKIADOESNOTEXIST0000"), any())).thenReturn(null);
        when(iamService.isKnownAccessKey("AKIADOESNOTEXIST0000")).thenReturn(false);

        newFilter().filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(403, response.getValue().getStatus());
        assertTrue(response.getValue().getEntity().toString().contains("InvalidAccessKeyId"),
                response.getValue().getEntity().toString());
    }

    @Test
    void unknownAccessKeyOnAQueryRequestIsRejectedWithTheQueryErrorCode() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIADOESNOTEXIST0000/20260629/us-east-1/sts/aws4_request, "
                + "SignedHeaders=host, Signature=garbage";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIADOESNOTEXIST0000");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getMediaType()).thenReturn(MediaType.APPLICATION_FORM_URLENCODED_TYPE);
        when(actionRegistry.resolve("sts", containerRequest)).thenReturn("sts:AssumeRole");
        when(iamService.resolveCallerContext(eq("AKIADOESNOTEXIST0000"), any())).thenReturn(null);
        when(iamService.isKnownAccessKey("AKIADOESNOTEXIST0000")).thenReturn(false);

        newFilter().filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(403, response.getValue().getStatus());
        // Query services answer an unrecognised credential with InvalidClientTokenId, not the
        // JSON services' UnrecognizedClientException.
        assertTrue(response.getValue().getEntity().toString().contains("InvalidClientTokenId"),
                response.getValue().getEntity().toString());
    }

    @Test
    void unknownAccessKeyIsRejectedOnGetCallerIdentity() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIADOESNOTEXIST0000/20260629/us-east-1/sts/aws4_request, "
                + "SignedHeaders=host, Signature=garbage";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIADOESNOTEXIST0000");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getMediaType()).thenReturn(MediaType.APPLICATION_FORM_URLENCODED_TYPE);
        when(actionRegistry.resolve("sts", containerRequest)).thenReturn("sts:GetCallerIdentity");
        when(iamService.isKnownAccessKey("AKIADOESNOTEXIST0000")).thenReturn(false);

        newFilter().filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(403, response.getValue().getStatus());
        assertTrue(entityString(response.getValue()).contains("InvalidClientTokenId"),
                entityString(response.getValue()));
    }

    @Test
    void anExpiredSessionIsRejectedAsExpiredRatherThanUnknown() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=ASIAEXPIRED/20260629/us-east-1/lambda/aws4_request, "
                + "SignedHeaders=host, Signature=garbage";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIAEXPIRED");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("lambda", containerRequest)).thenReturn("lambda:ListFunctions");
        when(iamService.isExpiredSession(eq("ASIAEXPIRED"), any())).thenReturn(true);

        newFilter().filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(403, response.getValue().getStatus());
        assertTrue(entityString(response.getValue()).contains("\"__type\":\"ExpiredTokenException\""),
                entityString(response.getValue()));
        // Resolving the caller would delete the session and leave it indistinguishable from unknown.
        verify(iamService, never()).resolveCallerContext(any(), any());
        verifyNoInteractions(evaluator);
    }

    @Test
    void anExpiredSessionIsRejectedOnGetCallerIdentity() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=ASIAEXPIRED/20260629/us-east-1/sts/aws4_request, "
                + "SignedHeaders=host, Signature=garbage";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIAEXPIRED");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getMediaType()).thenReturn(MediaType.APPLICATION_FORM_URLENCODED_TYPE);
        when(actionRegistry.resolve("sts", containerRequest)).thenReturn("sts:GetCallerIdentity");
        when(iamService.isExpiredSession(eq("ASIAEXPIRED"), any())).thenReturn(true);

        newFilter().filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(403, response.getValue().getStatus());
        assertTrue(entityString(response.getValue()).contains("<Code>ExpiredTokenException</Code>"),
                entityString(response.getValue()));
    }

    @Test
    void anExpiredSessionOnEc2UsesItsOwnEnvelope() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=ASIAEXPIRED/20260629/us-east-1/ec2/aws4_request, "
                + "SignedHeaders=host, Signature=garbage";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIAEXPIRED");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getMediaType()).thenReturn(MediaType.APPLICATION_FORM_URLENCODED_TYPE);
        when(actionRegistry.resolve("ec2", containerRequest)).thenReturn("ec2:DescribeVpcs");
        when(iamService.isExpiredSession(eq("ASIAEXPIRED"), any())).thenReturn(true);

        newFilter().filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(400, response.getValue().getStatus());
        assertTrue(entityString(response.getValue()).contains("<Response><Errors><Error><Code>RequestExpired</Code>"),
                entityString(response.getValue()));
    }

    @Test
    void anExpiredSessionOnAnS3RequestIsRejectedWithTheS3ErrorCode() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=ASIAEXPIRED/20260629/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=garbage";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIAEXPIRED");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("s3", containerRequest)).thenReturn("s3:GetObject");
        when(iamService.isExpiredSession(eq("ASIAEXPIRED"), any())).thenReturn(true);

        newFilter().filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(400, response.getValue().getStatus());
        assertTrue(entityString(response.getValue()).contains("<Code>ExpiredToken</Code>"),
                entityString(response.getValue()));
    }

    @Test
    void theExpiryCheckAndTheCallerLookupAreAskedAboutTheSameMoment() {
        // Asked about two moments, a session expiring between them would be deleted by the lookup
        // and then answered as a key that exists nowhere.
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=ASIASESSION/20260629/us-east-1/dynamodb/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIASESSION");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("dynamodb", containerRequest)).thenReturn("dynamodb:PutItem");
        when(iamService.resolveCallerContext(eq("ASIASESSION"), any())).thenReturn(CallerContext.of(List.of()));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("dynamodb:PutItem"), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);

        newFilter().filter(containerRequest);

        ArgumentCaptor<Instant> checked = ArgumentCaptor.captor();
        ArgumentCaptor<Instant> resolved = ArgumentCaptor.captor();
        verify(iamService).isExpiredSession(eq("ASIASESSION"), checked.capture());
        verify(iamService).resolveCallerContext(eq("ASIASESSION"), resolved.capture());
        assertSame(checked.getValue(), resolved.getValue());
    }

    @Test
    void theMomentBothLookupsAreAskedAboutIsReadFromTheInjectedClock() {
        // IamService measures session expiry on the injected clock, as AWS Sign-In stamps it, so a
        // moment read from the system clock would find a live Sign-In session expired in tests.
        Instant moment = Instant.parse("2026-01-01T00:00:00Z");
        IamEnforcementFilter filter = newFilter(null, Clock.fixed(moment, ZoneOffset.UTC));
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=ASIASESSION/20260101/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIASESSION");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("s3", containerRequest)).thenReturn("s3:GetObject");

        filter.filter(containerRequest);
        // A presigned POST's credential reaches enforcement only through this call.
        filter.authorizeAdditionalResource(auth, "s3:PutObject", "arn:aws:s3:::bucket/key");

        verify(iamService, times(2)).isExpiredSession("ASIASESSION", moment);
        verify(iamService, times(2)).resolveCallerContext("ASIASESSION", moment);
    }

    @Test
    void unknownAccessKeyIsRejectedOnAnRpcCallNoRuleMaps() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIADOESNOTEXIST0000/20260629/us-east-1/dynamodb/aws4_request, "
                + "SignedHeaders=host, Signature=garbage";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIADOESNOTEXIST0000");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        stubClaim(containerRequest, WireProtocol.AWS_JSON_1_0, dynamoDbDescriptor());
        when(iamService.isKnownAccessKey("AKIADOESNOTEXIST0000")).thenReturn(false);

        newFilter().filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(403, response.getValue().getStatus());
        assertTrue(entityString(response.getValue()).contains("UnrecognizedClientException"),
                entityString(response.getValue()));
    }

    @Test
    void aRestRouteNoRuleMapsIsLeftToItsHandlerWhateverTheKey() {
        // As for an unsigned REST request: no route of a botocore model takes the API Gateway execute
        // path, function URLs and the other paths it sees that are unsigned by design.
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIADOESNOTEXIST0000/20260629/us-east-1/execute-api/aws4_request, "
                + "SignedHeaders=host, Signature=garbage";
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIADOESNOTEXIST0000");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY)).thenReturn(ProtocolClaim.rest());

        newFilter().filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        verify(iamService, never()).isInactiveAccessKey(any());
        verify(iamService, never()).isKnownAccessKey(any());
    }

    @Test
    void unreadableCredentialScopeOnAJsonCallIsRejected() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIADOESNOTEXIST0000/20260629/us-east-1/dynamodb, "
                + "SignedHeaders=host, Signature=garbage";
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIADOESNOTEXIST0000");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        stubClaim(containerRequest, WireProtocol.AWS_JSON_1_0, dynamoDbDescriptor());

        newFilter().filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(400, response.getValue().getStatus());
        assertTrue(entityString(response.getValue()).contains("\"__type\":\"IncompleteSignatureException\""),
                entityString(response.getValue()));
        verifyNoInteractions(iamService, evaluator);
    }

    @Test
    void unreadableCredentialScopeOnAQueryCallIsRejectedWithTheQueryErrorCode() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20260629/us-east-1/iam, "
                + "SignedHeaders=host, Signature=garbage";
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        stubQueryRequest(containerRequest);

        newFilter().filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(400, response.getValue().getStatus());
        assertTrue(entityString(response.getValue()).contains("<Code>IncompleteSignature</Code>"),
                entityString(response.getValue()));
    }

    @Test
    void unreadableCredentialScopeOnAMappedS3RouteIsRejectedWithTheS3ErrorCode() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20260629/us-east-1/s3, "
                + "SignedHeaders=host, Signature=garbage";
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY)).thenReturn(ProtocolClaim.rest());
        when(catalog.servicesOf(S3Controller.class))
                .thenReturn(List.of(descriptor("s3", ServiceProtocol.REST_XML, Set.of("s3"), S3Controller.class)));
        when(actionRegistry.resolveRoute("s3", containerRequest)).thenReturn("s3:ListAllMyBuckets");

        newFilter(resourceInfo(S3Controller.class)).filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(400, response.getValue().getStatus());
        assertTrue(entityString(response.getValue()).contains("<Code>AuthorizationHeaderMalformed</Code>"),
                entityString(response.getValue()));
    }

    @Test
    void unreadablePresignedCredentialOnAMappedS3RouteIsRejectedWithTheQueryErrorCode() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        stubPresignedCredential(containerRequest, "AKIAUSER/20260629/us-east-1/s3");
        when(accountResolver.extractAccessKeyId("AWS4-HMAC-SHA256 Credential=AKIAUSER/20260629/us-east-1/s3"))
                .thenReturn("AKIAUSER");
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY)).thenReturn(ProtocolClaim.rest());
        when(catalog.servicesOf(S3Controller.class))
                .thenReturn(List.of(descriptor("s3", ServiceProtocol.REST_XML, Set.of("s3"), S3Controller.class)));
        when(actionRegistry.resolveRoute("s3", containerRequest)).thenReturn("s3:GetObject");

        newFilter(resourceInfo(S3Controller.class)).filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(400, response.getValue().getStatus());
        assertTrue(entityString(response.getValue()).contains("<Code>AuthorizationQueryParametersError</Code>"),
                entityString(response.getValue()));
    }

    @Test
    void unreadableCredentialScopeOnARestRouteNoRuleMapsIsLeftToItsHandler() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20260629/us-east-1/execute-api, "
                + "SignedHeaders=host, Signature=garbage";
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY)).thenReturn(ProtocolClaim.rest());
        when(catalog.servicesOf(ApiGatewayController.class))
                .thenReturn(List.of(descriptor("apigateway", ServiceProtocol.REST_JSON,
                        Set.of("apigateway", "execute-api"), ApiGatewayController.class)));

        newFilter(resourceInfo(ApiGatewayController.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
    }

    @Test
    void anEmptyHeaderOnAJsonCallIsRejectedAsUnreadableNotAsMissing() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        stubNoQueryParameters(containerRequest);
        when(containerRequest.getHeaderString("Authorization")).thenReturn("  ");
        stubClaim(containerRequest, WireProtocol.AWS_JSON_1_0, dynamoDbDescriptor());

        newFilter().filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(400, response.getValue().getStatus());
        assertTrue(entityString(response.getValue()).contains("\"__type\":\"IncompleteSignatureException\""),
                entityString(response.getValue()));
    }

    @Test
    void anEmptyHeaderOnARestRequestIsTreatedAsUnsigned() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        stubNoQueryParameters(containerRequest);
        when(containerRequest.getHeaderString("Authorization")).thenReturn("");
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY)).thenReturn(ProtocolClaim.rest());

        newFilter(resourceInfo(S3Controller.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
    }

    @Test
    void aHeaderNamingNoAccessKeyOnAJsonCallIsRejected() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        when(containerRequest.getHeaderString("Authorization")).thenReturn("Bearer not-an-aws-credential");
        stubClaim(containerRequest, WireProtocol.AWS_JSON_1_0, dynamoDbDescriptor());

        newFilter().filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(400, response.getValue().getStatus());
        assertTrue(entityString(response.getValue()).contains("\"__type\":\"IncompleteSignatureException\""),
                entityString(response.getValue()));
        verifyNoInteractions(iamService, evaluator);
    }

    @Test
    void aHeaderNamingNoAccessKeyOnAnOperationAwsServesWithoutCredentialsIsLeftAlone() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        when(containerRequest.getHeaderString("Authorization")).thenReturn("Bearer not-an-aws-credential");
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(new ProtocolClaim(WireProtocol.AWS_JSON_1_1,
                        descriptor("cognito-idp", ServiceProtocol.JSON, Set.of("cognito-idp"), null),
                        "InitiateAuth", "AWSCognitoIdentityProviderService.InitiateAuth"));

        newFilter().filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
    }

    @Test
    void aSigV4HeaderNamingNoAccessKeyOnAMappedS3RouteIsRejectedWithTheS3ErrorCode() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        when(containerRequest.getHeaderString("Authorization"))
                .thenReturn("AWS4-HMAC-SHA256 Credential=/20260629/us-east-1/s3/aws4_request, "
                        + "SignedHeaders=host, Signature=garbage");
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY)).thenReturn(ProtocolClaim.rest());
        when(catalog.servicesOf(S3Controller.class))
                .thenReturn(List.of(descriptor("s3", ServiceProtocol.REST_XML, Set.of("s3"), S3Controller.class)));
        when(actionRegistry.resolveRoute("s3", containerRequest)).thenReturn("s3:ListAllMyBuckets");

        newFilter(resourceInfo(S3Controller.class)).filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(400, response.getValue().getStatus());
        assertTrue(entityString(response.getValue()).contains("<Code>AuthorizationHeaderMalformed</Code>"),
                entityString(response.getValue()));
    }

    @Test
    void aBearerTokenOnAMappedRestRouteIsTreatedAsUnsigned() {
        // AppSync, CodeArtifact's package endpoints and API Gateway's authorizers take their own tokens.
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        when(containerRequest.getHeaderString("Authorization")).thenReturn("Bearer not-an-aws-credential");
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY)).thenReturn(ProtocolClaim.rest());
        when(catalog.servicesOf(S3Controller.class))
                .thenReturn(List.of(descriptor("s3", ServiceProtocol.REST_XML, Set.of("s3"), S3Controller.class)));
        when(actionRegistry.resolveRoute("s3", containerRequest)).thenReturn("s3:ListAllMyBuckets");

        newFilter(resourceInfo(S3Controller.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
    }

    @Test
    void anUnsignedRequestOnARestJsonRouteIsRefusedAsAwsRefusesIt() {
        // Captured against Lambda's GetCodeSigningConfig and API Gateway's GetRestApi.
        ContainerRequestContext containerRequest = restRequest(null, "lambda", ServiceProtocol.REST_JSON,
                LambdaController.class, "lambda:GetCodeSigningConfig");

        newFilter(resourceInfo(LambdaController.class)).filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(403, response.getValue().getStatus());
        assertEquals("MissingAuthenticationTokenException", response.getValue().getHeaderString("x-amzn-ErrorType"));
        assertEquals(Map.of("message", "Missing Authentication Token"), response.getValue().getEntity());
    }

    @Test
    void anUnsignedRequestOnARestXmlRouteIsRefusedInItsErrorResponse() {
        // Captured against Route 53's GetHostedZone.
        ContainerRequestContext containerRequest = restRequest(null, "route53", ServiceProtocol.REST_XML,
                Route53Controller.class, "route53:GetHostedZone");

        newFilter(resourceInfo(Route53Controller.class)).filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(403, response.getValue().getStatus());
        String body = entityString(response.getValue());
        assertTrue(body.contains("<ErrorResponse><Error><Type>Sender</Type><Code>MissingAuthenticationToken</Code>"
                + "<Message>Request is missing Authentication Token</Message></Error>"), body);
    }

    @Test
    void anUnsignedRequestOnAnOperationAwsServesWithoutCredentialsIsLeftAlone() {
        ContainerRequestContext containerRequest = restRequest(null, "sso-oauth", ServiceProtocol.REST_JSON,
                SsoOidcController.class, "sso-oauth:CreateToken");
        when(actionRegistry.routeModelOperation("sso-oauth", containerRequest))
                .thenReturn(Optional.of(new ModelOperation("sso-oidc", "CreateToken")));

        newFilter(resourceInfo(SsoOidcController.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
    }

    @Test
    void anUnsignedRequestOnAnotherOperationOfTheSameClientIsRefused() {
        ContainerRequestContext containerRequest = restRequest(null, "sso-oauth", ServiceProtocol.REST_JSON,
                SsoOidcController.class, "sso-oauth:CreateTokenWithIAM");
        when(actionRegistry.routeModelOperation("sso-oauth", containerRequest))
                .thenReturn(Optional.of(new ModelOperation("sso-oidc", "CreateTokenWithIAM")));

        newFilter(resourceInfo(SsoOidcController.class)).filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(403, response.getValue().getStatus());
    }

    @Test
    void anUnsignedRequestOnAnS3RouteIsLeftToS3() {
        // S3 decides an anonymous request itself, from the bucket policy and ACLs.
        ContainerRequestContext containerRequest = restRequest(null, "s3", ServiceProtocol.REST_XML,
                S3Controller.class, "s3:GetObject");

        newFilter(resourceInfo(S3Controller.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
    }

    @Test
    void anUnsignedRequestNoRouteOfAModelTakesIsLeftAlone() {
        // The API Gateway execute path, like function URLs and CloudFront serving, is no service's route.
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        stubNoQueryParameters(containerRequest);
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY)).thenReturn(ProtocolClaim.rest());

        newFilter(resourceInfo(ApiGatewayExecuteController.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
    }

    @Test
    void anUnsignedRequestWithAMethodTheModelDoesNotGiveOnItsPathIsRefused() {
        ContainerRequestContext containerRequest = restRequest(null, "iot", ServiceProtocol.REST_JSON,
                IotController.class, null);
        when(actionRegistry.takesPath("iot", containerRequest)).thenReturn(true);

        newFilter(resourceInfo(IotController.class)).filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(403, response.getValue().getStatus());
        assertEquals("MissingAuthenticationTokenException", response.getValue().getHeaderString("x-amzn-ErrorType"));
    }

    @Test
    void aRequestAlreadyResolvedToAnAccountIsLeftAloneWhateverItsMethod() {
        // Floci's own query engine sends the Glue Iceberg REST endpoint the token Floci minted for it.
        ContainerRequestContext containerRequest = restRequest("Bearer minted-by-floci", "glue",
                ServiceProtocol.REST_JSON, GlueIcebergController.class, null);
        lenient().when(actionRegistry.takesPath("glue", containerRequest)).thenReturn(true);
        when(containerRequest.getProperty(AccountContextFilter.PINNED_ACCOUNT_PROPERTY)).thenReturn("000000000000");

        newFilter(resourceInfo(GlueIcebergController.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
    }

    @Test
    void aBearerTokenOnARestRouteOfASigV4OperationIsRefusedAsAnIncompleteSignature() {
        ContainerRequestContext containerRequest = restRequest("Bearer not-an-aws-credential", "lambda",
                ServiceProtocol.REST_JSON, LambdaController.class, "lambda:GetFunction");

        newFilter(resourceInfo(LambdaController.class)).filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(400, response.getValue().getStatus());
        assertTrue(entityString(response.getValue()).contains("\"__type\":\"IncompleteSignatureException\""),
                entityString(response.getValue()));
    }

    @Test
    void aBearerTokenThatIsNoUsableApiKeyIsRefusedAsAnUnrecognizedClient() {
        // The account filter reads a usable Bedrock API key as its credential; this one it did not read as any.
        ContainerRequestContext containerRequest = apiKeyRequest("Bearer bedrock-api-key-not-a-key");

        newFilter(resourceInfo(BedrockRuntimeController.class)).filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(403, response.getValue().getStatus());
        assertTrue(entityString(response.getValue()).contains("\"__type\":\"UnrecognizedClientException\""),
                entityString(response.getValue()));
        verifyNoInteractions(evaluator);
    }

    /**
     * A short-term key the account filter read acts as the key that signed it, and needs the action controlling the
     * use of a key besides its own, with the key's kind: the Bedrock guide's "bedrock:CallWithBearerToken - Controls
     * the use of an API key through the Amazon Bedrock endpoint".
     */
    @Test
    void anApiKeyIsCheckedForTheActionControllingItsUseWithItsKind() {
        ContainerRequestContext containerRequest = apiKeyRequest("Bearer bedrock-api-key-c2lnbmVk");
        when(containerRequest.getProperty(BedrockApiKeys.PROPERTY)).thenReturn(new BedrockApiKeys.ApiKey(
                "AKIAUSER", null, "AKIAUSER/20261211/us-east-1/bedrock/aws4_request", "000000000000", true));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:InvokeModel"), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:CallWithBearerToken"), any(),
                any())).thenReturn(IamPolicyEvaluator.Decision.DENY);

        newFilter(resourceInfo(BedrockRuntimeController.class)).filter(containerRequest);

        ArgumentCaptor<Response> refusal = ArgumentCaptor.forClass(Response.class);
        verify(containerRequest).abortWith(refusal.capture());
        assertEquals(403, refusal.getValue().getStatus());
        assertTrue(String.valueOf(refusal.getValue().getEntity()).contains("bedrock:CallWithBearerToken"),
                String.valueOf(refusal.getValue().getEntity()));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, List<String>>> context = ArgumentCaptor.forClass(Map.class);
        verify(evaluator).evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:CallWithBearerToken"),
                eq("*"), context.capture());
        assertEquals(List.of("SHORT_TERM"), context.getValue().get("bedrock:BearerTokenType"));
    }

    @Test
    void aLongTermApiKeyIsServedAsItsUserWhenAllowedBothActions() {
        ContainerRequestContext containerRequest = apiKeyRequest("Bearer long-term-secret");
        when(containerRequest.getProperty(BedrockApiKeys.PROPERTY)).thenReturn(new BedrockApiKeys.ApiKey(
                "ACCAKEYCREDENTIAL", null, null, "000000000000", false));
        when(iamService.resolveCallerContext(eq("ACCAKEYCREDENTIAL"), any())).thenReturn(CallerContext.of(List.of()));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        newFilter(resourceInfo(BedrockRuntimeController.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, List<String>>> context = ArgumentCaptor.forClass(Map.class);
        verify(evaluator).evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:CallWithBearerToken"),
                eq("*"), context.capture());
        assertEquals(List.of("LONG_TERM"), context.getValue().get("bedrock:BearerTokenType"));
    }

    @Test
    void anApiKeysIdInASignatureIsRefusedAsAKeyIamDoesNotHold() {
        // Only the key itself, sent as a bearer token, stands for its user; its credential id is listable.
        String auth = "AWS4-HMAC-SHA256 Credential=ACCAKEYCREDENTIAL/20261211/us-east-1/bedrock/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        ContainerRequestContext containerRequest = apiKeyRequest(auth);
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ACCAKEYCREDENTIAL");
        when(iamService.isApiKeyId("ACCAKEYCREDENTIAL")).thenReturn(true);
        when(iamService.resolveCallerContext(eq("ACCAKEYCREDENTIAL"), any())).thenReturn(CallerContext.of(List.of()));

        newFilter(resourceInfo(BedrockRuntimeController.class)).filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(403, response.getValue().getStatus());
        assertTrue(entityString(response.getValue()).contains("UnrecognizedClientException"),
                entityString(response.getValue()));
    }

    /**
     * A resource a request reaches through a thing it names is checked with the keys its own operation's routes give,
     * not those of the action it is authorized as: StartAsyncInvoke, which requires {@code bedrock:InvokeModel},
     * names its model in its body, where InvokeModel names it in its path.
     */
    @Test
    void aReachedResourceIsCheckedWithTheKeysOfTheRequestsOwnOperation() {
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20261217/us-east-1/bedrock/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        ContainerRequestContext containerRequest = apiKeyRequest(auth);
        when(actionRegistry.routeModelOperation("bedrock", containerRequest))
                .thenReturn(Optional.of(new ModelOperation("bedrock-runtime", "StartAsyncInvoke")));
        when(containerRequest.getProperty(IamEnforcementFilter.RESOLVED_OPERATION_PROPERTY))
                .thenReturn("bedrock:StartAsyncInvoke");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        newFilter(resourceInfo(BedrockRuntimeController.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        verify(conditionContextResolver, atLeastOnce()).putRoutedKeys(eq("bedrock:StartAsyncInvoke"), anyString(),
                eq(containerRequest), eq("us-east-1"), eq("000000000000"), any());
        verify(conditionContextResolver, never()).putRoutedKeys(eq("bedrock:InvokeModel"), any(), any(), any(), any(),
                any());
    }

    /**
     * A resource a request reaches through a thing it names that the thing's route checks as an action of its own is
     * checked as that action, whatever the request's own is: a ConverseStream naming a profile of a model that also
     * needs {@code bedrock:InvokeModel} on the account's default project is refused as that action on the project,
     * its own {@code bedrock:InvokeModelWithResponseStream} allowed.
     */
    @Test
    void aResourceARouteChecksAsAnActionOfItsOwnIsCheckedAsThatAction() {
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20261217/us-east-1/bedrock/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        String project = "arn:aws:bedrock:us-east-1:000000000000:project/default";
        ContainerRequestContext containerRequest = apiKeyRequest(auth);
        when(actionRegistry.resolveRoute("bedrock", containerRequest))
                .thenReturn("bedrock:InvokeModelWithResponseStream");
        when(actionRegistry.operationForRoute("bedrock", "bedrock:InvokeModelWithResponseStream", containerRequest))
                .thenReturn("bedrock:ConverseStream");
        when(actionRegistry.routeModelOperation("bedrock", containerRequest))
                .thenReturn(Optional.of(new ModelOperation("bedrock-runtime", "ConverseStream")));
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(arnBuilder.routedChecks("bedrock", "bedrock:ConverseStream", containerRequest, "us-east-1",
                "000000000000", "aws"))
                .thenReturn(List.of(new RequestResources.Routed(project, Map.of(), "bedrock:InvokeModel")));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("bedrock:InvokeModel"), eq(project),
                any())).thenReturn(IamPolicyEvaluator.Decision.DENY);

        newFilter(resourceInfo(BedrockRuntimeController.class)).filter(containerRequest);

        verify(evaluator).evaluateResolvedResourcePolicy(any(), any(), any(),
                eq("bedrock:InvokeModelWithResponseStream"), eq("*"), any());
        ArgumentCaptor<Response> denied = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(denied.capture());
        assertTrue(entityString(denied.getValue()).contains("perform: bedrock:InvokeModel on resource: " + project),
                entityString(denied.getValue()));
    }

    /**
     * A request to Bedrock Runtime's InvokeModel, which takes a Bedrock API key as its bearer token, sent as one is,
     * with POST to the path naming its model.
     */
    private ContainerRequestContext apiKeyRequest(String authorization) {
        ContainerRequestContext containerRequest = restRequest(authorization, "bedrock", ServiceProtocol.REST_JSON,
                BedrockRuntimeController.class, "bedrock:InvokeModel");
        UriInfo uriInfo = containerRequest.getUriInfo();
        when(uriInfo.getPath()).thenReturn("/model/amazon.nova-pro-v1:0/invoke");
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost/model/amazon.nova-pro-v1:0/invoke"));
        when(uriInfo.getBaseUri()).thenReturn(URI.create("http://localhost/"));
        when(containerRequest.getMethod()).thenReturn("POST");
        when(containerRequest.getHeaders()).thenReturn(new MultivaluedHashMap<>());
        when(actionRegistry.routeModelOperation("bedrock", containerRequest))
                .thenReturn(Optional.of(new ModelOperation("bedrock-runtime", "InvokeModel")));
        requestContext.setAccountId("000000000000");
        requestContext.setRegion("us-east-1");
        requestContext.setPartition("aws");
        when(iamService.resolveCallerContext(eq("AKIAUSER"), any())).thenReturn(CallerContext.of(List.of()));
        return containerRequest;
    }

    @Test
    void anotherSchemeOnAnOperationThatTakesABearerTokenIsRefused() {
        ContainerRequestContext containerRequest = restRequest("Basic dXNlcjpwYXNz", "bedrock",
                ServiceProtocol.REST_JSON, BedrockRuntimeController.class, "bedrock:InvokeModel");
        when(actionRegistry.routeModelOperation("bedrock", containerRequest))
                .thenReturn(Optional.of(new ModelOperation("bedrock-runtime", "InvokeModel")));

        newFilter(resourceInfo(BedrockRuntimeController.class)).filter(containerRequest);

        verify(containerRequest).abortWith(any());
    }

    @Test
    void aTokenAFilterResolvedToItsAccountIsLeftAlone() {
        // As GlueIcebergRouteFilter resolves a token Floci minted for its own query engine.
        ContainerRequestContext containerRequest = restRequest("Bearer minted-token", "glue",
                ServiceProtocol.REST_JSON, GlueIcebergController.class, "glue:GetCatalog");
        when(containerRequest.getProperty(AccountContextFilter.PINNED_ACCOUNT_PROPERTY)).thenReturn("111122223333");

        newFilter(resourceInfo(GlueIcebergController.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
    }

    @Test
    void anEmptyHeaderOnARestXmlRouteIsRefusedInItsErrorResponse() {
        ContainerRequestContext containerRequest = restRequest("", "route53", ServiceProtocol.REST_XML,
                Route53Controller.class, "route53:GetHostedZone");

        newFilter(resourceInfo(Route53Controller.class)).filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(response.capture());
        assertEquals(400, response.getValue().getStatus());
        String body = entityString(response.getValue());
        assertTrue(body.contains("<Code>IncompleteSignature</Code>"), body);
    }

    /**
     * A REST request carrying {@code authorization} (none when null) that the controller of the service the scope
     * names serves, on a route mapping {@code action}.
     */
    private ContainerRequestContext restRequest(String authorization, String scope, ServiceProtocol protocol,
                                                Class<?> controller, String action) {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        stubNoQueryParameters(containerRequest);
        when(containerRequest.getHeaderString("Authorization")).thenReturn(authorization);
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY)).thenReturn(ProtocolClaim.rest());
        ServiceDescriptor descriptor = descriptor(scope, protocol, Set.of(scope), controller);
        when(catalog.servicesOf(controller)).thenReturn(List.of(descriptor));
        when(catalog.byCredentialScope(scope)).thenReturn(Optional.of(descriptor));
        when(actionRegistry.resolveRoute(scope, containerRequest)).thenReturn(action);
        return containerRequest;
    }

    @Test
    void aKnownCredentialWithoutAMappableCallerContextStillPassesThrough() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=ASIAIDENTITYSESSION/20260629/us-east-1/lambda/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIAIDENTITYSESSION");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("lambda", containerRequest)).thenReturn("lambda:InvokeFunction");
        when(iamService.resolveCallerContext(eq("ASIAIDENTITYSESSION"), any())).thenReturn(null);
        when(iamService.isKnownAccessKey("ASIAIDENTITYSESSION")).thenReturn(true);

        newFilter().filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        verifyNoInteractions(evaluator);
    }

    @Test
    void presignedCredentialCannotBypassAnUnmappedAction() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=ASIASCOPE/20260927/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getMethod()).thenReturn("POST");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIASCOPE");
        when(actionRegistry.resolve("s3", containerRequest)).thenReturn(null);
        when(iamService.presignedScope("ASIASCOPE"))
                .thenReturn(Optional.of(new IamService.PresignedScope(
                        "s3:GetObject", "arn:aws:s3:::bucket/key")));

        newFilter().filter(containerRequest);

        verify(containerRequest).abortWith(any());
    }

    /** A scoped presigned request whose resources are not its URL's own object is refused. */
    @Test
    void aScopedPresignedRequestOnAnotherResourceIsDenied() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=ASIASCOPE/20260927/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIASCOPE");
        when(actionRegistry.resolve("s3", containerRequest)).thenReturn("s3:GetObject");
        when(iamService.resolveCallerContext(eq("ASIASCOPE"), any()))
                .thenReturn(CallerContext.of(List.of("{\"Version\":\"2012-10-17\",\"Statement\":[]}")));
        when(iamService.presignedScope("ASIASCOPE"))
                .thenReturn(Optional.of(new IamService.PresignedScope(
                        "s3:GetObject", "arn:aws:s3:::bucket/key")));

        newFilter().filter(containerRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.forClass(Response.class);
        verify(containerRequest).abortWith(response.capture());
        assertEquals(403, response.getValue().getStatus());
    }

    /**
     * A scoped presigned request is checked on the resources its request names, as its service reads them: an S3 key
     * keeps the slashes it was sent with, so {@code /bucket//key} is the object {@code /key}.
     */
    @Test
    void aScopedPresignedRequestIsCheckedOnTheResourcesItsRequestNames() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=ASIASCOPE/20260927/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIASCOPE");
        when(actionRegistry.resolve("s3", containerRequest)).thenReturn("s3:GetObject");
        when(iamService.resolveCallerContext(eq("ASIASCOPE"), any()))
                .thenReturn(CallerContext.of(List.of("{\"Version\":\"2012-10-17\",\"Statement\":[]}")));
        when(iamService.presignedScope("ASIASCOPE"))
                .thenReturn(Optional.of(new IamService.PresignedScope(
                        "s3:GetObject", "arn:aws:s3:::bucket//key")));
        when(arnBuilder.buildResources(eq("s3"), any(), eq(containerRequest), any(), any(), any()))
                .thenReturn(List.of("arn:aws:s3:::bucket//key"));
        when(conditionContextResolver.resolveRemainingTargets("s3", "s3:GetObject", containerRequest))
                .thenReturn(List.of());
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        newFilter().filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        verify(evaluator).evaluateResolvedResourcePolicy(any(), any(), any(),
                eq("s3:GetObject"), eq("arn:aws:s3:::bucket//key"), any());
    }

    @Test
    void aScopedPresignedPutCannotApplyASettingItsUrlDoesNotGrant() {
        // A generated URL's session policy grants only its own action, and the scope guard refuses
        // the extra actions of an object creation on its own: the policies here allow everything,
        // so only the guard can deny the legal hold.
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(containerRequest.getUriInfo()).thenReturn(uriInfo);
        when(containerRequest.getMethod()).thenReturn("PUT");
        String auth = "AWS4-HMAC-SHA256 Credential=ASIASCOPE/20260927/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getHeaderString("x-amz-object-lock-legal-hold")).thenReturn("ON");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIASCOPE");
        when(actionRegistry.resolve("s3", containerRequest)).thenReturn("s3:PutObject");
        when(iamService.resolveCallerContext(eq("ASIASCOPE"), any()))
                .thenReturn(CallerContext.of(List.of("{\"Version\":\"2012-10-17\",\"Statement\":[]}")));
        when(iamService.presignedScope("ASIASCOPE"))
                .thenReturn(Optional.of(new IamService.PresignedScope(
                        "s3:PutObject", "arn:aws:s3:::bucket/key")));
        when(arnBuilder.buildResources(eq("s3"), any(), eq(containerRequest), any(), any(), any()))
                .thenReturn(List.of("arn:aws:s3:::bucket/key"));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        newFilter().filter(containerRequest);

        ArgumentCaptor<Response> denied = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(denied.capture());
        assertEquals(403, denied.getValue().getStatus());
        assertTrue(entityString(denied.getValue()).contains("s3:PutObjectLegalHold"));
    }

    @Test
    void bareAccountIdKeyWithNoScpCeilingStillPassesThrough() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=000000000000/20260629/us-east-1/lambda/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("000000000000");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("lambda", containerRequest)).thenReturn("lambda:InvokeFunction");
        when(iamService.resolveCallerContext(eq("000000000000"), any())).thenReturn(null);

        newFilter().filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        verify(iamService, never()).isKnownAccessKey(any());
    }

    @Test
    void filterBuildsResourceArnForDynamoDbTable() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=ASIASESSION/20260902/us-east-1/dynamodb/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        requestContext.setRegion("us-east-1");

        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIASESSION");
        when(accountResolver.resolve(auth)).thenReturn("000000000000");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("dynamodb", containerRequest)).thenReturn("dynamodb:GetItem");
        when(iamService.resolveCallerContext(eq("ASIASESSION"), any()))
                .thenReturn(CallerContext.of(List.of("""
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Allow","Action":"dynamodb:GetItem",
                           "Resource":"arn:aws:dynamodb:us-east-1:000000000000:table/FgacTable"}
                        ]}""")));
        when(arnBuilder.buildResources(eq("dynamodb"), any(), eq(containerRequest), eq("us-east-1"), eq("000000000000"), eq("aws")))
                .thenReturn(List.of("arn:aws:dynamodb:us-east-1:000000000000:table/FgacTable"));
        when(evaluator.evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("dynamodb:GetItem"),
                eq("arn:aws:dynamodb:us-east-1:000000000000:table/FgacTable"),
                isNull()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        when(conditionContextResolver.resolve("dynamodb", "dynamodb:GetItem", containerRequest))
                .thenReturn(null);

        IamEnforcementFilter filter = newFilter();

        filter.filter(containerRequest);

        verify(arnBuilder).buildResources(eq("dynamodb"), any(), eq(containerRequest), eq("us-east-1"), eq("000000000000"), eq("aws"));
        verify(containerRequest, never()).abortWith(any());
    }

    @Test
    void filterEvaluatesAllResourcesForMultiTableDynamoDbRequestAndAllowsWhenAllAllowed() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=ASIASESSION/20260902/us-east-1/dynamodb/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        requestContext.setRegion("us-east-1");

        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIASESSION");
        when(accountResolver.resolve(auth)).thenReturn("000000000000");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("dynamodb", containerRequest)).thenReturn("dynamodb:BatchGetItem");
        when(iamService.resolveCallerContext(eq("ASIASESSION"), any()))
                .thenReturn(CallerContext.of(List.of("{}")));
        when(arnBuilder.buildResources(eq("dynamodb"), any(), eq(containerRequest), eq("us-east-1"), eq("000000000000"), eq("aws")))
                .thenReturn(List.of(
                        "arn:aws:dynamodb:us-east-1:000000000000:table/TableA",
                        "arn:aws:dynamodb:us-east-1:000000000000:table/TableB"
                ));
        when(evaluator.evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("dynamodb:BatchGetItem"),
                eq("arn:aws:dynamodb:us-east-1:000000000000:table/TableA"),
                sameContext(globalContext(null, "arn:aws:dynamodb:us-east-1:000000000000:table/TableA", "000000000000"))))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        when(evaluator.evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("dynamodb:BatchGetItem"),
                eq("arn:aws:dynamodb:us-east-1:000000000000:table/TableB"),
                sameContext(globalContext(null, "arn:aws:dynamodb:us-east-1:000000000000:table/TableB", "000000000000"))))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        when(conditionContextResolver.resolve("dynamodb", "dynamodb:BatchGetItem", containerRequest))
                .thenReturn(null);

        IamEnforcementFilter filter = newFilter();
        filter.filter(containerRequest);

        verify(evaluator).evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("dynamodb:BatchGetItem"),
                eq("arn:aws:dynamodb:us-east-1:000000000000:table/TableA"),
                sameContext(globalContext(null, "arn:aws:dynamodb:us-east-1:000000000000:table/TableA", "000000000000")));
        verify(evaluator).evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("dynamodb:BatchGetItem"),
                eq("arn:aws:dynamodb:us-east-1:000000000000:table/TableB"),
                sameContext(globalContext(null, "arn:aws:dynamodb:us-east-1:000000000000:table/TableB", "000000000000")));
        verify(containerRequest, never()).abortWith(any());
    }

    @Test
    void filterAbortsWhenAnyResourceInMultiTableRequestIsDenied() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=ASIASESSION/20260902/us-east-1/dynamodb/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        requestContext.setRegion("us-east-1");

        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIASESSION");
        when(accountResolver.resolve(auth)).thenReturn("000000000000");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("dynamodb", containerRequest)).thenReturn("dynamodb:BatchGetItem");
        when(iamService.resolveCallerContext(eq("ASIASESSION"), any()))
                .thenReturn(CallerContext.of(List.of("{}")));
        when(arnBuilder.buildResources(eq("dynamodb"), any(), eq(containerRequest), eq("us-east-1"), eq("000000000000"), eq("aws")))
                .thenReturn(List.of(
                        "arn:aws:dynamodb:us-east-1:000000000000:table/TableA",
                        "arn:aws:dynamodb:us-east-1:000000000000:table/TableB"
                ));
        when(evaluator.evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("dynamodb:BatchGetItem"),
                eq("arn:aws:dynamodb:us-east-1:000000000000:table/TableA"),
                sameContext(globalContext(null, "arn:aws:dynamodb:us-east-1:000000000000:table/TableA", "000000000000"))))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        when(evaluator.evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("dynamodb:BatchGetItem"),
                eq("arn:aws:dynamodb:us-east-1:000000000000:table/TableB"),
                sameContext(globalContext(null, "arn:aws:dynamodb:us-east-1:000000000000:table/TableB", "000000000000"))))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);
        when(conditionContextResolver.resolve("dynamodb", "dynamodb:BatchGetItem", containerRequest))
                .thenReturn(null);

        IamEnforcementFilter filter = newFilter();
        filter.filter(containerRequest);

        verify(containerRequest).abortWith(any());
    }

    @Test
    void temporaryFederationCallerIsRefusedWithoutReachingTheHandler() {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=ASIASESSION/20261013/us-east-1/sts/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIASESSION");
        when(request.getHeaderString("Authorization")).thenReturn(auth);
        when(request.getMediaType()).thenReturn(MediaType.APPLICATION_FORM_URLENCODED_TYPE);
        when(actionRegistry.resolve("sts", request)).thenReturn("sts:GetFederationToken");
        when(iamService.isKnownAccessKey("ASIASESSION")).thenReturn(true);
        when(iamService.sessionTokenRefusal("ASIASESSION", "sts:GetFederationToken"))
                .thenReturn(Optional.of(IamService.sessionCredentialRefusal("GetFederationToken")));

        newFilter().filter(request);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(request).abortWith(response.capture());
        assertEquals(403, response.getValue().getStatus());
        assertTrue(entityString(response.getValue()).contains("<Code>AccessDenied</Code>"));
        assertTrue(entityString(response.getValue()).contains(
                "<Message>Cannot call GetFederationToken with session credentials</Message>"));
        verifyNoInteractions(evaluator);
    }

    @Test
    void getCallerIdentityBypassesPolicyEnforcement() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=ASIASESSION/20260720/us-east-1/sts/aws4_request, "
                + "SignedHeaders=host, Signature=abc";

        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIASESSION");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("sts", containerRequest)).thenReturn("sts:GetCallerIdentity");
        // A caller whose policies deny everything: the key is checked, the policies are not.
        when(iamService.resolveCallerContext(eq("ASIASESSION"), any())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"*","Resource":"*"}]}""")));

        IamEnforcementFilter filter = newFilter();

        filter.filter(containerRequest);

        verify(iamService).resolveCallerContext(eq("ASIASESSION"), any());
        verifyNoInteractions(evaluator);
        verify(containerRequest, never()).abortWith(any());
    }

    @Test
    void filterPassesEc2ResourceTagConditionContextAndHonoursTheDeny() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        Map<String, List<String>> conditions = Map.of("aws:ResourceTag/Team", List.of("engineering"));

        String auth = "AWS4-HMAC-SHA256 Credential=AKIATAGGED/20260907/us-east-1/ec2/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("222233334444");
        requestContext.setRegion("us-east-1");

        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIATAGGED");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("ec2", containerRequest)).thenReturn("ec2:TerminateInstances");
        when(iamService.resolveCallerContext(eq("AKIATAGGED"), any()))
                .thenReturn(CallerContext.of(List.of("""
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Allow","Action":"ec2:TerminateInstances","Resource":"*",
                           "Condition":{"StringEquals":{"aws:ResourceTag/Team":"payments"}}}
                        ]}""")));
        when(conditionContextResolver.resolve("ec2", "ec2:TerminateInstances", containerRequest))
                .thenReturn(conditions);
        when(evaluator.evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("ec2:TerminateInstances"),
                eq("*"),
                sameContext(globalContext(conditions, "*", "222233334444", "ec2:TerminateInstances"))))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);

        newFilter().filter(containerRequest);

        verify(evaluator).evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("ec2:TerminateInstances"),
                eq("*"),
                sameContext(globalContext(conditions, "*", "222233334444", "ec2:TerminateInstances")));
        verify(containerRequest).abortWith(any(Response.class));
    }

    /**
     * Launches of one fleet config that use a resource making alike are checked on it once: what each makes is its own
     * object, and two holding the same keys give one check, as two taking the same resource do.
     */
    @Test
    void launchesMakingResourcesHoldingTheSameKeysAreCheckedOnThemOnce() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAFLEET/20261219/us-east-1/ec2/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        String volumes = "arn:aws:ec2:us-east-1:000000000000:volume/*";
        requestContext.setAccountId("000000000000");
        requestContext.setRegion("us-east-1");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAFLEET");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("ec2", containerRequest)).thenReturn("ec2:CreateFleet");
        when(iamService.resolveCallerContext(eq("AKIAFLEET"), any())).thenReturn(CallerContext.of(List.of()));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        RequestResources.Inheritance template = new RequestResources.Inheritance(
                "arn:aws:ec2:us-east-1:000000000000:launch-template/lt-0abc", Set.of(), Set.of());
        when(arnBuilder.launches(any(), any(), any(), any(), any(), any())).thenReturn(List.of(
                new RequestResources.Launch("ec2:RunInstances", template, List.of(volumes),
                        Map.of("volume", List.of(new Object()))),
                new RequestResources.Launch("ec2:RunInstances", template, List.of(volumes),
                        Map.of("volume", List.of(new Object())))));

        newFilter().filter(containerRequest);

        verify(evaluator, times(1)).evaluateResolvedResourcePolicy(any(), any(), any(), eq("ec2:RunInstances"),
                eq(volumes), any());
        verify(containerRequest, never()).abortWith(any());
    }

    /**
     * Of the resources a caller needs only one of, those their policies refuse are left out and the handler is given
     * the values of the ones they allow; with every one refused the request is.
     */
    @Test
    void oneAllowedResourceOfThoseARequestNeedsOneOfIsEnough() {
        String roles = "arn:aws:airflow:us-east-1:000000000000:role/etl/";
        when(arnBuilder.buildResources(any(), any(), any(), any(), any(), any()))
                .thenReturn(List.of(roles + "Admin", roles + "Op", roles + "Viewer"));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), eq(roles + "Viewer"), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        ContainerRequestContext allowed = webLogin();

        newFilter().filter(allowed);

        verify(allowed, never()).abortWith(any());
        assertEquals(new AuthorizedValues(List.of("Viewer"), List.of("Admin", "Op", "Viewer")),
                requestContext.getAuthorizedValues());

        requestContext.setAuthorizedValues(null);
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), eq(roles + "Viewer"), any()))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);
        ContainerRequestContext refused = webLogin();

        newFilter().filter(refused);

        verify(refused).abortWith(any(Response.class));
        assertNull(requestContext.getAuthorizedValues());
    }

    private ContainerRequestContext webLogin() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAMWAA/20261223/us-east-1/airflow/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("000000000000");
        requestContext.setRegion("us-east-1");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAMWAA");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("airflow", containerRequest)).thenReturn("airflow:CreateWebLoginToken");
        when(iamService.resolveCallerContext(eq("AKIAMWAA"), any())).thenReturn(CallerContext.of(List.of()));
        return containerRequest;
    }

    @Test
    void filterDeniesWhenALaterTargetOfAMultiResourceRequestFailsThePolicy() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        Map<String, List<String>> first = Map.of("aws:ResourceTag/Team", List.of("payments"));
        Map<String, List<String>> second = Map.of("aws:ResourceTag/Team", List.of("engineering"));
        stubTaggedTerminate(containerRequest, first, List.of(second));
        when(evaluator.evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("ec2:TerminateInstances"),
                eq("*"),
                sameContext(globalContext(first, "*", "222233334444", "ec2:TerminateInstances"))))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        when(evaluator.evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("ec2:TerminateInstances"),
                eq("*"),
                sameContext(globalContext(second, "*", "222233334444", "ec2:TerminateInstances"))))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);

        newFilter().filter(containerRequest);

        verify(evaluator).evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("ec2:TerminateInstances"),
                eq("*"),
                sameContext(globalContext(second, "*", "222233334444", "ec2:TerminateInstances")));
        verify(containerRequest).abortWith(any(Response.class));
    }

    @Test
    void filterAllowsAMultiResourceRequestWhenEveryTargetPassesThePolicy() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        Map<String, List<String>> first = Map.of("aws:ResourceTag/Team", List.of("payments"));
        Map<String, List<String>> second = Map.of("aws:ResourceTag/Team", List.of("payments"));
        stubTaggedTerminate(containerRequest, first, List.of(second));
        when(evaluator.evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("ec2:TerminateInstances"),
                eq("*"),
                any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        newFilter().filter(containerRequest);

        verify(evaluator, times(2))
                .evaluateResolvedResourcePolicy(
                        any(),
                        eq(ResourcePolicyDecision.NEUTRAL),
                        eq(ResourceAccountRelationship.SAME_ACCOUNT),
                        eq("ec2:TerminateInstances"),
                        eq("*"),
                        any());
        verify(containerRequest, never()).abortWith(any());
    }

    // These cases stub no resource policy, so the filter resolves no owner and passes null. Where
    // the ARN carries an account the key is still populated from it; where it does not, such as an
    // S3 bucket ARN or a bare "*", the key is correctly absent rather than defaulted to the caller.
    private static Map<String, List<String>> globalContext(Map<String, List<String>> serviceContext,
                                                            String resourceArn, String accountId) {
        return IamConditionContextResolver.withGlobalContext(
                serviceContext, resourceArn, "us-east-1", accountId, null);
    }

    // The context of a request for an action taking a key the global context fills, as ec2:Region of every EC2 action.
    private static Map<String, List<String>> globalContext(Map<String, List<String>> serviceContext,
                                                            String resourceArn, String accountId, String action) {
        return IamConditionContextResolver.withGlobalContext(
                serviceContext, resourceArn, "us-east-1", accountId, null, action);
    }

    // aws:CurrentTime and aws:EpochTime are the time of the request, so an expected context built
    // apart from it cannot carry the same values: both keys must be there, and the rest must match.
    private static Map<String, List<String>> sameContext(Map<String, List<String>> expected) {
        return argThat(actual -> actual != null
                && actual.containsKey("aws:CurrentTime")
                && actual.containsKey("aws:EpochTime")
                && withoutRequestTime(actual).equals(withoutRequestTime(expected)));
    }

    private static Map<String, List<String>> withoutRequestTime(Map<String, List<String>> context) {
        Map<String, List<String>> rest = new LinkedHashMap<>(context);
        rest.remove("aws:CurrentTime");
        rest.remove("aws:EpochTime");
        return rest;
    }

    private void stubTaggedTerminate(ContainerRequestContext containerRequest,
                                     Map<String, List<String>> first,
                                     List<Map<String, List<String>>> remaining) {
        String auth = "AWS4-HMAC-SHA256 Credential=AKIATAGGED/20260907/us-east-1/ec2/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("222233334444");
        requestContext.setRegion("us-east-1");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIATAGGED");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("ec2", containerRequest)).thenReturn("ec2:TerminateInstances");
        when(iamService.resolveCallerContext(eq("AKIATAGGED"), any()))
                .thenReturn(CallerContext.of(List.of("""
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Allow","Action":"ec2:TerminateInstances","Resource":"*",
                           "Condition":{"StringEquals":{"aws:ResourceTag/Team":"payments"}}}
                        ]}""")));
        when(conditionContextResolver.resolve("ec2", "ec2:TerminateInstances", containerRequest))
                .thenReturn(first);
        when(conditionContextResolver.resolveRemainingTargets("ec2", "ec2:TerminateInstances", containerRequest))
                .thenReturn(remaining);
    }

    @Test
    void filterPassesS3ListBucketConditionContext() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        Map<String, List<String>> conditions = Map.of("s3:prefix", List.of("my_namespace/table/"));

        String auth = "AWS4-HMAC-SHA256 Credential=ASIASESSION/20260706/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("222233334444");
        requestContext.setRegion("us-east-1");

        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIASESSION");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("s3", containerRequest)).thenReturn("s3:ListBucket");
        when(iamService.resolveCallerContext(eq("ASIASESSION"), any()))
                .thenReturn(CallerContext.of(List.of("""
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Allow","Action":"s3:ListBucket","Resource":"*"}
                        ]}""")));
        when(arnBuilder.buildResources(eq("s3"), any(), eq(containerRequest), eq("us-east-1"), eq("222233334444"), eq("aws")))
                .thenReturn(List.of("arn:aws:s3:::bucket"));
        when(conditionContextResolver.resolve("s3", "s3:ListBucket", containerRequest))
                .thenReturn(conditions);
        when(evaluator.evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("s3:ListBucket"),
                eq("arn:aws:s3:::bucket"),
                sameContext(globalContext(conditions, "arn:aws:s3:::bucket", "222233334444"))))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        IamEnforcementFilter filter = newFilter();

        filter.filter(containerRequest);

        verify(evaluator).evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("s3:ListBucket"),
                eq("arn:aws:s3:::bucket"),
                sameContext(globalContext(conditions, "arn:aws:s3:::bucket", "222233334444")));
    }

    @Test
    void aSigningNameThatIsNoNamespaceIsEnforcedUnderItsNamespace() {
        // The IoT data plane signs with iotdata, which is no IAM namespace: its actions are iot's. Everything keyed
        // by scope (action rules, ARN building, condition keys) knows only "iot", so unmoved the action would resolve
        // to null and the filter would allow the request through unchecked.
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);

        String auth = "AWS4-HMAC-SHA256 Credential=ASIASESSION/20260726/us-east-1/iotdata/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("222233334444");
        requestContext.setRegion("us-east-1");

        when(catalog.canonicalCredentialScope("iotdata")).thenReturn("iot");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIASESSION");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("iot", containerRequest)).thenReturn("iot:Publish");
        when(iamService.resolveCallerContext(eq("ASIASESSION"), any()))
                .thenReturn(CallerContext.of(List.of("""
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Allow","Action":"iot:Subscribe","Resource":"*"}
                        ]}""")));
        when(arnBuilder.buildResources(eq("iot"), any(), eq(containerRequest), anyString(), anyString(), anyString()))
                .thenReturn(List.of("arn:aws:iot:us-east-1:222233334444:topic/sensors"));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);

        newFilter().filter(containerRequest);

        // Everything keyed by scope must see the namespace, not the signing name.
        verify(actionRegistry).resolve("iot", containerRequest);
        verify(arnBuilder).buildResources(eq("iot"), any(), eq(containerRequest), anyString(), anyString(),
                anyString());
        verify(conditionContextResolver).resolve("iot", "iot:Publish", containerRequest);
        // The policy above grants only iot:Subscribe, so a Publish signed as iotdata is denied.
        verify(containerRequest).abortWith(any(Response.class));
    }

    private static final String SCRATCH_OBJECT = "arn:aws:s3:::floci-internal-redshift-spectrum-scratch/"
            + "spectrum-123e4567-e89b-12d3-a456-426614174000.csv";

    private IamEnforcementFilter newFilterWithRealEvaluator() {
        return newFilterWithRealEvaluator(null);
    }

    private IamEnforcementFilter newFilterWithRealEvaluator(Instance<S3Service> s3ServiceProvider) {
        @SuppressWarnings("unchecked")
        Instance<ScpProvider> scpProvider = mock(Instance.class);
        when(scpProvider.isResolvable()).thenReturn(false);
        return new IamEnforcementFilter(
                config, accountResolver, iamService, new IamPolicyEvaluator(JacksonConfig.jsonMapper()),
                actionRegistry, arnBuilder, requestContext, conditionContextResolver,
                mock(CloudTrailService.class),
                mock(CurrentVertxRequest.class),
                catalog, scpProvider, sessionAccountLookup, null, s3ServiceProvider);
    }

    private void stubSignedS3Request(ContainerRequestContext containerRequest, String action, String resource,
                                     IamService.CallerArns callerArns, String identityPolicy) {
        String auth = "AWS4-HMAC-SHA256 Credential=ASIASESSION/20260726/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("222233334444");
        requestContext.setRegion("us-east-1");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIASESSION");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("s3", containerRequest)).thenReturn(action);
        when(iamService.resolveCallerContext(eq("ASIASESSION"), any()))
                .thenReturn(CallerContext.of(List.of(identityPolicy)));
        when(iamService.resolveCallerArns("ASIASESSION")).thenReturn(Optional.of(callerArns));
        when(iamService.scratchResourceArn("ASIASESSION")).thenReturn(Optional.of(SCRATCH_OBJECT));
        when(arnBuilder.buildResources(eq("s3"), any(), eq(containerRequest), anyString(), anyString(), anyString()))
                .thenReturn(List.of(resource));
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(containerRequest.getUriInfo()).thenReturn(uriInfo);
        when(containerRequest.getMethod()).thenReturn("PUT");
    }

    private static IamService.CallerArns assumedRoleArns() {
        return new IamService.CallerArns("arn:aws:sts::222233334444:assumed-role/SpectrumRole/session",
                "arn:aws:iam::222233334444:role/SpectrumRole", IamService.CallerArns.TYPE_ASSUMED_ROLE, null, null,
                false);
    }

    private static final String NO_STATEMENTS = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

    @Test
    void anAssumedRoleSessionMayWriteTheSpectrumScratchBucketWithoutAPolicyNamingIt() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        stubSignedS3Request(containerRequest, "s3:PutObject", SCRATCH_OBJECT, assumedRoleArns(), NO_STATEMENTS);

        scratchFilter(S3ScratchSpace.SPECTRUM, true).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
    }

    @Test
    void spectrumScratchWriteIsAuthorizedAheadOfRolePoliciesAndDenies() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        stubSignedS3Request(containerRequest, "s3:PutObject", SCRATCH_OBJECT, assumedRoleArns(),
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\",\"Action\":\"s3:*\","
                        + "\"Resource\":\"*\"}]}");

        scratchFilter(S3ScratchSpace.SPECTRUM, true).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
    }

    @Test
    void scratchWriteDeniedWhenBucketIsNotInternalScratchBucket() {
        @SuppressWarnings("unchecked")
        Instance<S3Service> s3ServiceProvider = mock(Instance.class);
        S3Service s3Service = mock(S3Service.class);
        when(s3ServiceProvider.isResolvable()).thenReturn(true);
        when(s3ServiceProvider.get()).thenReturn(s3Service);
        when(s3Service.isScratchBucket(S3Service.REDSHIFT_SPECTRUM_SCRATCH_BUCKET, "222233334444")).thenReturn(false);

        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        stubSignedS3Request(containerRequest, "s3:PutObject", SCRATCH_OBJECT, assumedRoleArns(), NO_STATEMENTS);

        newFilterWithRealEvaluator(s3ServiceProvider).filter(containerRequest);

        verify(containerRequest).abortWith(any(Response.class));
    }

    @Test
    void theScratchBucketAllowDoesNotCoverReadsOtherBucketsOrOtherKeys() {
        String bucket = "arn:aws:s3:::floci-internal-redshift-spectrum-scratch/";
        for (String[] attempt : new String[][] {
                {"s3:GetObject", SCRATCH_OBJECT},
                {"s3:PutObject", "arn:aws:s3:::user-bucket/spectrum-123e4567-e89b-12d3-a456-426614174000.csv"},
                {"s3:PutObject", bucket + "nested/other.csv"}}) {
            ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
            stubSignedS3Request(containerRequest, attempt[0], attempt[1], assumedRoleArns(), NO_STATEMENTS);

            scratchFilter(S3ScratchSpace.SPECTRUM, true).filter(containerRequest);

            verify(containerRequest).abortWith(any(Response.class));
        }
    }

    @Test
    void theScratchBucketAllowDoesNotCoverAnIamUser() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        stubSignedS3Request(containerRequest, "s3:PutObject", SCRATCH_OBJECT,
                new IamService.CallerArns("arn:aws:iam::222233334444:user/alice",
                        "arn:aws:iam::222233334444:user/alice", IamService.CallerArns.TYPE_USER, null, "alice",
                        false), NO_STATEMENTS);

        scratchFilter(S3ScratchSpace.SPECTRUM, true).filter(containerRequest);

        verify(containerRequest).abortWith(any(Response.class));
    }

    @Test
    void anUnrelatedRoleSessionCannotWriteTheSpectrumScratchBucket() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        stubSignedS3Request(containerRequest, "s3:PutObject", SCRATCH_OBJECT, assumedRoleArns(), NO_STATEMENTS);
        when(iamService.scratchResourceArn("ASIASESSION")).thenReturn(Optional.empty());

        scratchFilter(S3ScratchSpace.SPECTRUM, true).filter(containerRequest);

        verify(containerRequest).abortWith(any(Response.class));
    }

    private static final String UNLOAD_PREFIX = "arn:aws:s3:::floci-internal-redshift-unload-staging/"
            + "unload/123e4567-e89b-12d3-a456-426614174000/";

    private IamEnforcementFilter scratchFilter(S3ScratchSpace space, boolean internalBucket) {
        @SuppressWarnings("unchecked")
        Instance<S3Service> provider = mock(Instance.class);
        S3Service s3 = mock(S3Service.class);
        when(provider.isResolvable()).thenReturn(true);
        when(provider.get()).thenReturn(s3);
        when(s3.isScratchBucket(space.bucketName(), "222233334444")).thenReturn(internalBucket);
        return newFilterWithRealEvaluator(provider);
    }

    @Test
    void unloadScratchAccessIsScopedAheadOfRoleDenies() {
        for (String action : List.of("s3:GetObject", "s3:PutObject", "s3:AbortMultipartUpload", "s3:DeleteObject")) {
            ContainerRequestContext ctx = mock(ContainerRequestContext.class);
            stubSignedS3Request(ctx, action, UNLOAD_PREFIX + "output.parquet/data_0.parquet", assumedRoleArns(),
                    "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\",\"Action\":\"s3:*\",\"Resource\":\"*\"}]}");
            when(iamService.scratchResourceArn("ASIASESSION")).thenReturn(Optional.of(UNLOAD_PREFIX));
            scratchFilter(S3ScratchSpace.UNLOAD, true).filter(ctx);
            verify(ctx, never()).abortWith(any());
        }
    }

    @Test
    void unloadScratchListingsCannotEscapeTheTransferPrefix() {
        for (String prefix : List.of("unload/123e4567-e89b-12d3-a456-426614174000/output.parquet/", "", "unload/", "other/")) {
            ContainerRequestContext ctx = mock(ContainerRequestContext.class);
            stubSignedS3Request(ctx, "s3:ListBucket", "arn:aws:s3:::floci-internal-redshift-unload-staging", assumedRoleArns(), NO_STATEMENTS);
            when(iamService.scratchResourceArn("ASIASESSION")).thenReturn(Optional.of(UNLOAD_PREFIX));
            ctx.getUriInfo().getQueryParameters().putSingle("prefix", prefix);
            scratchFilter(S3ScratchSpace.UNLOAD, true).filter(ctx);
            if (prefix.startsWith("unload/123e4567-e89b-12d3-a456-426614174000/")) {
                verify(ctx, never()).abortWith(any());
            } else {
                verify(ctx).abortWith(any(Response.class));
            }
        }
    }

    @Test
    void unloadScratchAllowanceRejectsOtherKeysSessionsAndBuckets() {
        for (String resource : List.of("arn:aws:s3:::user-destination/file.parquet",
                "arn:aws:s3:::floci-internal-redshift-unload-staging/unload/other/input.csv", UNLOAD_PREFIX + "input.csv")) {
            ContainerRequestContext ctx = mock(ContainerRequestContext.class);
            stubSignedS3Request(ctx, "s3:GetObject", resource, assumedRoleArns(), NO_STATEMENTS);
            when(iamService.scratchResourceArn("ASIASESSION"))
                    .thenReturn(resource.equals(UNLOAD_PREFIX + "input.csv") ? Optional.empty() : Optional.of(UNLOAD_PREFIX));
            scratchFilter(S3ScratchSpace.UNLOAD, true).filter(ctx);
            verify(ctx).abortWith(any(Response.class));
        }
        ContainerRequestContext ctx = mock(ContainerRequestContext.class);
        stubSignedS3Request(ctx, "s3:PutObject", UNLOAD_PREFIX + "input.csv", assumedRoleArns(), NO_STATEMENTS);
        when(iamService.scratchResourceArn("ASIASESSION")).thenReturn(Optional.of(UNLOAD_PREFIX));
        scratchFilter(S3ScratchSpace.UNLOAD, false).filter(ctx);
        verify(ctx).abortWith(any(Response.class));
    }

    // FullAWSAccess baseline auto-attached to every OU/account when SCP enforcement is on.
    private static final String FULL_AWS_ACCESS =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}]}";
    private static final String DENY_LEAVE_ORG =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
            + "\"Action\":\"organizations:LeaveOrganization\",\"Resource\":\"*\"}]}";

    /**
     * Filter whose SCP provider is resolvable (returns {@code scp}) and whose policy evaluator is
     * real, so the SCP deny-ceiling is exercised in-process rather than mocked away.
     */
    private IamEnforcementFilter newFilterWithScp(ScpProvider scp) {
        @SuppressWarnings("unchecked")
        Instance<ScpProvider> scpProvider = mock(Instance.class);
        when(scpProvider.isResolvable()).thenReturn(true);
        when(scpProvider.get()).thenReturn(scp);
        return new IamEnforcementFilter(
                config, accountResolver, iamService, new IamPolicyEvaluator(JacksonConfig.jsonMapper()),
                actionRegistry, arnBuilder, requestContext, conditionContextResolver,
                mock(CloudTrailService.class),
                mock(CurrentVertxRequest.class),
                catalog, scpProvider, sessionAccountLookup);
    }

    @Test
    void scpDeniesLeaveOrganizationForBareAccountRootPrincipal() {
        // floci's account-root principal is a bare 12-digit account-id key: resolveCallerContext
        // returns null for it, but in AWS the account root is still bounded by SCPs. A workload OU
        // carrying a Deny on organizations:LeaveOrganization must therefore block the member.
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String account = "111122223333";
        String auth = "AWS4-HMAC-SHA256 Credential=" + account
                + "/20260629/us-east-1/organizations/aws4_request, SignedHeaders=host, Signature=abc";
        requestContext.setAccountId(account);
        requestContext.setRegion("us-east-1");

        when(accountResolver.extractAccessKeyId(auth)).thenReturn(account);
        when(accountResolver.resolve(auth)).thenReturn(account);
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getMediaType())
                .thenReturn(MediaType.valueOf("application/x-amz-json-1.1"));
        when(actionRegistry.resolve("organizations", containerRequest))
                .thenReturn("organizations:LeaveOrganization");
        when(iamService.resolveCallerContext(eq(account), any())).thenReturn(null); // account root: not an IAM identity
        when(arnBuilder.build(eq("organizations"), eq(containerRequest), eq("us-east-1"), eq(account)))
                .thenReturn("*");
        when(conditionContextResolver.resolve(eq("organizations"), anyString(), eq(containerRequest)))
                .thenReturn(null);

        ScpProvider scp = mock(ScpProvider.class);
        // root(FullAWSAccess) → OU(FullAWSAccess + DenyLeaveOrg) → account(FullAWSAccess)
        when(scp.effectiveScpLevels(account)).thenReturn(List.of(
                List.of(FULL_AWS_ACCESS),
                List.of(FULL_AWS_ACCESS, DENY_LEAVE_ORG),
                List.of(FULL_AWS_ACCESS)));

        ArgumentCaptor<Response> captor = ArgumentCaptor.forClass(Response.class);

        newFilterWithScp(scp).filter(containerRequest);

        verify(containerRequest).abortWith(captor.capture());
        assertEquals(403, captor.getValue().getStatus());
    }

    @Test
    void scpAllowsNonDeniedActionForBareAccountRootPrincipal() {
        // Same account root + SCP chain, but an action the SCP does not deny must pass: the
        // FullAWSAccess baseline allows it at every level, so we must not over-block.
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String account = "111122223333";
        String auth = "AWS4-HMAC-SHA256 Credential=" + account
                + "/20260629/us-east-1/organizations/aws4_request, SignedHeaders=host, Signature=abc";
        requestContext.setAccountId(account);
        requestContext.setRegion("us-east-1");

        when(accountResolver.extractAccessKeyId(auth)).thenReturn(account);
        when(accountResolver.resolve(auth)).thenReturn(account);
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("organizations", containerRequest))
                .thenReturn("organizations:DescribeOrganization");
        when(iamService.resolveCallerContext(eq(account), any())).thenReturn(null);
        when(arnBuilder.buildResources(eq("organizations"), any(), eq(containerRequest), eq("us-east-1"), eq(account), eq("aws")))
                .thenReturn(List.of("*"));
        when(conditionContextResolver.resolve(eq("organizations"), anyString(), eq(containerRequest)))
                .thenReturn(null);

        ScpProvider scp = mock(ScpProvider.class);
        when(scp.effectiveScpLevels(account)).thenReturn(List.of(
                List.of(FULL_AWS_ACCESS),
                List.of(FULL_AWS_ACCESS, DENY_LEAVE_ORG),
                List.of(FULL_AWS_ACCESS)));

        newFilterWithScp(scp).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        // Prove the request went THROUGH evaluation rather than taking the unknown-key bypass:
        // arnBuilder.buildResources sits after the caller-resolution branch, so it only fires for a request
        // that was actually evaluated. Without this, the never()-abort assertion would also pass on
        // a bypass, making it no stronger than the pre-fix behavior.
        verify(arnBuilder).buildResources(eq("organizations"), any(), eq(containerRequest), eq("us-east-1"), eq(account), eq("aws"));
    }

    // The realistic baseline guardrail from .temp/org-functional-test.sh: DenyLeaveOrg plus a
    // DenyRootUser that fires when aws:PrincipalArn matches the account root. floci now populates
    // aws:PrincipalArn as arn:aws:iam::<account>:root for the synthesized account-root principal
    // (the same principal SCPs already enforce against), so this guardrail's DenyRootUser
    // statement fires for every action the account-root principal takes — not just the one
    // DenyLeaveOrg explicitly targets. This test locks in that faithful behavior: a maintainer
    // review (pgermosen, PR #2637) flagged the earlier inert-DenyRootUser behavior as an
    // inconsistency, since SCPs already treat this principal as root but the condition context
    // didn't reflect it.
    private static final String WORKLOAD_GUARDRAILS =
            "{\"Version\":\"2012-10-17\",\"Statement\":["
            + "{\"Sid\":\"DenyLeaveOrg\",\"Effect\":\"Deny\","
            + "\"Action\":[\"organizations:LeaveOrganization\"],\"Resource\":\"*\"},"
            + "{\"Sid\":\"DenyRootUser\",\"Effect\":\"Deny\",\"Action\":\"*\",\"Resource\":\"*\","
            + "\"Condition\":{\"StringLike\":{\"aws:PrincipalArn\":\"arn:aws:iam::*:root\"}}}]}";

    @Test
    void workloadGuardrailDenyRootUserFiresForAccountRootPrincipal() {
        // A non-DenyLeaveOrg action is now ALSO denied under the two-statement baseline guardrail:
        // DenyRootUser's blanket Action:"*" fires because aws:PrincipalArn now matches the
        // synthesized account-root ARN.
        ContainerRequestContext otherAction = mock(ContainerRequestContext.class);
        String account = "111122223333";
        String auth = "AWS4-HMAC-SHA256 Credential=" + account
                + "/20260629/us-east-1/organizations/aws4_request, SignedHeaders=host, Signature=abc";
        requestContext.setAccountId(account);
        requestContext.setRegion("us-east-1");

        when(accountResolver.extractAccessKeyId(auth)).thenReturn(account);
        when(accountResolver.resolve(auth)).thenReturn(account);
        when(otherAction.getHeaderString("Authorization")).thenReturn(auth);
        when(otherAction.getMediaType()).thenReturn(MediaType.valueOf("application/x-amz-json-1.1"));
        when(actionRegistry.resolve("organizations", otherAction))
                .thenReturn("organizations:DescribeOrganization");
        when(iamService.resolveCallerContext(eq(account), any())).thenReturn(null);
        when(arnBuilder.build(eq("organizations"), eq(otherAction), eq("us-east-1"), eq(account)))
                .thenReturn("*");
        when(conditionContextResolver.resolve(eq("organizations"), anyString(), eq(otherAction)))
                .thenReturn(null);

        ScpProvider scp = mock(ScpProvider.class);
        when(scp.effectiveScpLevels(account)).thenReturn(List.of(
                List.of(FULL_AWS_ACCESS),
                List.of(FULL_AWS_ACCESS, WORKLOAD_GUARDRAILS)));

        ArgumentCaptor<Response> otherCaptor = ArgumentCaptor.forClass(Response.class);
        newFilterWithScp(scp).filter(otherAction);
        verify(otherAction).abortWith(otherCaptor.capture());
        assertEquals(403, otherCaptor.getValue().getStatus());

        // ...and the action DenyLeaveOrg explicitly targets is denied too (doubly so now).
        ContainerRequestContext denied = mock(ContainerRequestContext.class);
        when(denied.getHeaderString("Authorization")).thenReturn(auth);
        when(denied.getMediaType()).thenReturn(MediaType.valueOf("application/x-amz-json-1.1"));
        when(actionRegistry.resolve("organizations", denied))
                .thenReturn("organizations:LeaveOrganization");
        when(arnBuilder.build(eq("organizations"), eq(denied), eq("us-east-1"), eq(account)))
                .thenReturn("*");
        when(conditionContextResolver.resolve(eq("organizations"), anyString(), eq(denied)))
                .thenReturn(null);

        ArgumentCaptor<Response> captor = ArgumentCaptor.forClass(Response.class);
        newFilterWithScp(scp).filter(denied);
        verify(denied).abortWith(captor.capture());
        assertEquals(403, captor.getValue().getStatus());
    }

    @Test
    void accountRootPrincipalPopulatesRootPrincipalArnInConditionContext() {
        // Direct assertion that aws:PrincipalArn is set to the AWS root-ARN shape for the
        // synthesized account-root principal: an SCP level that allows everything except an
        // action explicitly conditioned on the exact root ARN must deny only that action.
        String account = "444455556666";
        String rootArnDeny = "{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Deny\",\"Action\":\"s3:ListBucket\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:PrincipalArn\":\"arn:aws:iam::"
                + account + ":root\"}}}]}";
        String auth = "AWS4-HMAC-SHA256 Credential=" + account
                + "/20260629/us-east-1/s3/aws4_request, SignedHeaders=host, Signature=abc";
        requestContext.setAccountId(account);
        requestContext.setRegion("us-east-1");

        ContainerRequestContext ctx = mock(ContainerRequestContext.class);
        when(ctx.getHeaderString("Authorization")).thenReturn(auth);
        when(ctx.getMediaType()).thenReturn(MediaType.valueOf("application/x-amz-json-1.1"));
        when(accountResolver.extractAccessKeyId(auth)).thenReturn(account);
        when(accountResolver.resolve(auth)).thenReturn(account);
        when(actionRegistry.resolve("s3", ctx)).thenReturn("s3:ListBucket");
        when(iamService.resolveCallerContext(eq(account), any())).thenReturn(null);
        when(arnBuilder.build(eq("s3"), eq(ctx), eq("us-east-1"), eq(account))).thenReturn("*");
        when(conditionContextResolver.resolve(eq("s3"), anyString(), eq(ctx))).thenReturn(null);

        ScpProvider scp = mock(ScpProvider.class);
        when(scp.effectiveScpLevels(account)).thenReturn(List.of(
                List.of(FULL_AWS_ACCESS), List.of(FULL_AWS_ACCESS, rootArnDeny)));

        ArgumentCaptor<Response> captor = ArgumentCaptor.forClass(Response.class);
        newFilterWithScp(scp).filter(ctx);
        verify(ctx).abortWith(captor.capture());
        assertEquals(403, captor.getValue().getStatus());
    }

    // aws:PrincipalArn is populated only for principals whose ARN is known — IAM users and
    // assumed-role sessions (IamService.resolveCallerArns). A condition-scoped SCP keyed on the
    // principal ARN must therefore fire for a real IAM identity. It stays inert for the bare
    // account-root key, whose resolveCallerArns is empty (see the workload-guardrails test above).
    private static final String DENY_IAM_USER_PRINCIPAL =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\",\"Action\":\"*\","
            + "\"Resource\":\"*\",\"Condition\":{\"StringLike\":"
            + "{\"aws:PrincipalArn\":\"arn:aws:iam::*:user/*\"}}}]}";

    @Test
    void scpConditionOnPrincipalArnDeniesRealIamIdentity() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String account = "111122223333";
        String akid = "AKIAALICEEXAMPLE";
        String auth = "AWS4-HMAC-SHA256 Credential=" + akid
                + "/20260629/us-east-1/organizations/aws4_request, SignedHeaders=host, Signature=abc";
        requestContext.setAccountId(account);
        requestContext.setRegion("us-east-1");

        when(accountResolver.extractAccessKeyId(auth)).thenReturn(akid);
        when(accountResolver.resolve(auth)).thenReturn(account);
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getMediaType()).thenReturn(MediaType.valueOf("application/x-amz-json-1.1"));
        when(actionRegistry.resolve("organizations", containerRequest))
                .thenReturn("organizations:DescribeOrganization");
        // A real IAM user: full-access identity policy plus a known principal ARN.
        when(iamService.resolveCallerContext(eq(akid), any()))
                .thenReturn(CallerContext.of(List.of(FULL_AWS_ACCESS)));
        String userArn = "arn:aws:iam::" + account + ":user/alice";
        when(iamService.resolveCallerArns(akid)).thenReturn(Optional.of(new CallerArns(userArn, userArn)));
        when(arnBuilder.build(eq("organizations"), eq(containerRequest), eq("us-east-1"), eq(account)))
                .thenReturn("*");
        when(conditionContextResolver.resolve(eq("organizations"), anyString(), eq(containerRequest)))
                .thenReturn(null);

        ScpProvider scp = mock(ScpProvider.class);
        when(scp.effectiveScpLevels(account)).thenReturn(List.of(
                List.of(FULL_AWS_ACCESS),
                List.of(FULL_AWS_ACCESS, DENY_IAM_USER_PRINCIPAL)));

        ArgumentCaptor<Response> captor = ArgumentCaptor.forClass(Response.class);
        newFilterWithScp(scp).filter(containerRequest);

        // aws:PrincipalArn is now populated for the IAM user, so the principal-scoped Deny matches.
        verify(containerRequest).abortWith(captor.capture());
        assertEquals(403, captor.getValue().getStatus());
    }

    // Populating aws:PrincipalArn is bidirectional: it lets a principal-scoped Deny fire (above) AND
    // lets a principal-scoped Allow match. An identity policy that grants access only when the caller
    // is an IAM user must therefore ALLOW a real IAM user. Before aws:PrincipalArn was populated the
    // key was absent, the StringLike failed, the sole Allow never matched, and the request was denied
    // by default, so stubbing resolveCallerArns empty makes this test RED, proving it is load-bearing.
    private static final String ALLOW_IF_IAM_USER_PRINCIPAL =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"*\","
            + "\"Resource\":\"*\",\"Condition\":{\"StringLike\":"
            + "{\"aws:PrincipalArn\":\"arn:aws:iam::*:user/*\"}}}]}";

    @Test
    void identityPolicyAllowGatedOnPrincipalArnMatchesRealIamIdentity() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String account = "111122223333";
        String akid = "AKIABOBEXAMPLE";
        String auth = "AWS4-HMAC-SHA256 Credential=" + akid
                + "/20260629/us-east-1/organizations/aws4_request, SignedHeaders=host, Signature=abc";
        requestContext.setAccountId(account);
        requestContext.setRegion("us-east-1");

        when(accountResolver.extractAccessKeyId(auth)).thenReturn(akid);
        when(accountResolver.resolve(auth)).thenReturn(account);
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("organizations", containerRequest))
                .thenReturn("organizations:DescribeOrganization");
        // A real IAM user whose ONLY grant is conditional on being an IAM-user principal.
        when(iamService.resolveCallerContext(eq(akid), any()))
                .thenReturn(CallerContext.of(List.of(ALLOW_IF_IAM_USER_PRINCIPAL)));
        String userArn = "arn:aws:iam::" + account + ":user/bob";
        when(iamService.resolveCallerArns(akid)).thenReturn(Optional.of(new CallerArns(userArn, userArn)));
        when(arnBuilder.buildResources(eq("organizations"), any(), eq(containerRequest), eq("us-east-1"), eq(account), eq("aws")))
                .thenReturn(List.of("*"));
        when(conditionContextResolver.resolve(eq("organizations"), anyString(), eq(containerRequest)))
                .thenReturn(null);

        // No SCP ceiling (effectiveScpLevels → null) so the identity-policy Allow is the deciding factor.
        ScpProvider scp = mock(ScpProvider.class);
        when(scp.effectiveScpLevels(account)).thenReturn(null);

        newFilterWithScp(scp).filter(containerRequest);

        // aws:PrincipalArn matches arn:aws:iam::*:user/* → the conditional Allow grants access.
        verify(containerRequest, never()).abortWith(any());
        verify(arnBuilder).buildResources(eq("organizations"), any(), eq(containerRequest), eq("us-east-1"), eq(account), eq("aws"));
    }

    @Test
    void aRoleSessionReachesResourcePoliciesAsItsRoleWithItsPath() {
        // The session ARN names the role without its path; a Principal naming the role is matched
        // against the role's own ARN, which the caller lookup returns alongside it.
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String account = "111122223333";
        String akid = "ASIASESSIONEXAMPLE";
        String auth = "AWS4-HMAC-SHA256 Credential=" + akid
                + "/20260629/us-east-1/s3/aws4_request, SignedHeaders=host, Signature=abc";
        requestContext.setAccountId(account);
        requestContext.setRegion("us-east-1");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn(akid);
        when(accountResolver.resolve(auth)).thenReturn(account);
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("s3", containerRequest)).thenReturn("s3:GetObject");
        when(iamService.resolveCallerContext(eq(akid), any())).thenReturn(CallerContext.of(List.of()));
        String sessionArn = "arn:aws:sts::" + account + ":assumed-role/App/s";
        String roleArn = "arn:aws:iam::" + account + ":role/team/App";
        when(iamService.resolveCallerArns(akid)).thenReturn(Optional.of(new CallerArns(sessionArn, roleArn)));

        newFilter().filter(containerRequest);

        verify(evaluator, atLeastOnce()).evaluateResourcePolicyFor(
                any(), eq(RequestPrincipal.roleSession(sessionArn, roleArn)), any(), any(), any());
    }

    // --- Presigned URL query-string credential (#3195): a presigned PUT/GET carries its
    // SigV4 credential in X-Amz-Credential, never in the Authorization header, so the filter
    // must fall back to the query parameter instead of bypassing IAM evaluation entirely.

    @Test
    void filterEvaluatesPolicyForPresignedUrlDenyingWhenIdentityPolicyDenies() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        requestContext.setAccountId("222233334444");
        requestContext.setRegion("us-east-1");

        stubPresignedCredential(containerRequest,
                "AKIADENIEDUSER/20260907/us-east-1/s3/aws4_request");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(null);
        when(containerRequest.getMediaType()).thenReturn(null);
        when(accountResolver.extractAccessKeyId("AWS4-HMAC-SHA256 Credential=AKIADENIEDUSER/20260907/us-east-1/s3/aws4_request"))
                .thenReturn("AKIADENIEDUSER");
        when(actionRegistry.resolve("s3", containerRequest)).thenReturn("s3:PutObject");
        when(iamService.resolveCallerContext(eq("AKIADENIEDUSER"), any()))
                .thenReturn(CallerContext.of(List.of("""
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Deny","Action":"s3:PutObject","Resource":"*"}
                        ]}""")));
        when(arnBuilder.buildResources(eq("s3"), any(), eq(containerRequest), eq("us-east-1"), eq("222233334444"), eq("aws")))
                .thenReturn(List.of("arn:aws:s3:::some-bucket/test.txt"));
        when(conditionContextResolver.resolve("s3", "s3:PutObject", containerRequest))
                .thenReturn(null);
        when(evaluator.evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("s3:PutObject"),
                eq("arn:aws:s3:::some-bucket/test.txt"),
                any()))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);

        newFilter().filter(containerRequest);

        verify(containerRequest).abortWith(any(Response.class));
    }

    @Test
    void filterFallsBackToPresignedCredentialWhenAuthorizationHeaderIsBlank() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        requestContext.setAccountId("222233334444");
        requestContext.setRegion("us-east-1");

        stubPresignedCredential(containerRequest,
                "AKIADENIEDUSER/20260907/us-east-1/s3/aws4_request");
        when(containerRequest.getHeaderString("Authorization")).thenReturn("   ");
        when(containerRequest.getMediaType()).thenReturn(null);
        when(accountResolver.extractAccessKeyId("AWS4-HMAC-SHA256 Credential=AKIADENIEDUSER/20260907/us-east-1/s3/aws4_request"))
                .thenReturn("AKIADENIEDUSER");
        when(actionRegistry.resolve("s3", containerRequest)).thenReturn("s3:PutObject");
        when(iamService.resolveCallerContext(eq("AKIADENIEDUSER"), any()))
                .thenReturn(CallerContext.of(List.of("""
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Deny","Action":"s3:PutObject","Resource":"*"}
                        ]}""")));
        when(arnBuilder.buildResources(eq("s3"), any(), eq(containerRequest), eq("us-east-1"), eq("222233334444"), eq("aws")))
                .thenReturn(List.of("arn:aws:s3:::some-bucket/test.txt"));
        when(conditionContextResolver.resolve("s3", "s3:PutObject", containerRequest))
                .thenReturn(null);
        when(evaluator.evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("s3:PutObject"),
                eq("arn:aws:s3:::some-bucket/test.txt"),
                any()))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);

        newFilter().filter(containerRequest);

        verify(containerRequest).abortWith(any(Response.class));
    }

    @Test
    void filterAllowsPresignedUrlWhenIdentityPolicyAllows() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        requestContext.setAccountId("222233334444");
        requestContext.setRegion("us-east-1");

        stubPresignedCredential(containerRequest,
                "AKIAALLOWEDUSER/20260907/us-east-1/s3/aws4_request");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(null);
        when(accountResolver.extractAccessKeyId("AWS4-HMAC-SHA256 Credential=AKIAALLOWEDUSER/20260907/us-east-1/s3/aws4_request"))
                .thenReturn("AKIAALLOWEDUSER");
        when(actionRegistry.resolve("s3", containerRequest)).thenReturn("s3:PutObject");
        when(iamService.resolveCallerContext(eq("AKIAALLOWEDUSER"), any()))
                .thenReturn(CallerContext.of(List.of("""
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Allow","Action":"s3:PutObject","Resource":"*"}
                        ]}""")));
        when(arnBuilder.buildResources(eq("s3"), any(), eq(containerRequest), eq("us-east-1"), eq("222233334444"), eq("aws")))
                .thenReturn(List.of("arn:aws:s3:::some-bucket/test.txt"));
        when(conditionContextResolver.resolve("s3", "s3:PutObject", containerRequest))
                .thenReturn(null);
        when(evaluator.evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("s3:PutObject"),
                eq("arn:aws:s3:::some-bucket/test.txt"),
                any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        newFilter().filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        verify(evaluator).evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.SAME_ACCOUNT),
                eq("s3:PutObject"),
                eq("arn:aws:s3:::some-bucket/test.txt"),
                any());
    }

    @Test
    void filterBypassesWhenNeitherAuthorizationHeaderNorPresignedCredentialIsPresent() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        stubNoQueryParameters(containerRequest);
        when(containerRequest.getHeaderString("Authorization")).thenReturn(null);

        newFilter().filter(containerRequest);

        verify(iamService, never()).resolveCallerContext(any(), any());
        verify(containerRequest, never()).abortWith(any());
    }

    private static void stubNoQueryParameters(ContainerRequestContext containerRequest) {
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(containerRequest.getUriInfo()).thenReturn(uriInfo);
    }

    private void stubPresignedCredential(ContainerRequestContext containerRequest, String credential) {
        UriInfo uriInfo = mock(UriInfo.class);
        MultivaluedHashMap<String, String> queryParams = new MultivaluedHashMap<>();
        queryParams.putSingle("X-Amz-Credential", credential);
        when(uriInfo.getQueryParameters()).thenReturn(queryParams);
        when(containerRequest.getUriInfo()).thenReturn(uriInfo);
    }

    @Test
    void queryProtocolGetsXmlErrorResponse() {
        // Ordinary Query services retain ErrorResponse; EC2 uses its own envelope.
        Response r = IamEnforcementFilter.accessDeniedResponse(
                "iam:ListUsers", "iam", MediaType.APPLICATION_FORM_URLENCODED_TYPE);

        assertEquals(403, r.getStatus());
        assertEquals(MediaType.APPLICATION_XML_TYPE, r.getMediaType());
        String body = entityString(r);
        assertTrue(body.contains("<ErrorResponse>"), body);
        assertTrue(body.contains("<Code>AccessDenied</Code>"), body);
        assertTrue(body.contains("<Type>Sender</Type>"), body);
        assertTrue(body.contains("User is not authorized to perform: iam:ListUsers"), body);
        assertTrue(body.contains("<RequestId>"), body);
    }

    @ParameterizedTest
    @CsvSource({"ec2,ec2:DescribeVpcs,UnauthorizedOperation", "iam,iam:ListUsers,AccessDenied",
            "sts,sts:AssumeRole,AccessDenied", "sns,sns:ListTopics,AuthorizationError"})
    void queryDenialsUseTheServiceErrorEnvelope(String scope, String action, String code) {
        Response response = IamEnforcementFilter.accessDeniedResponse(
                action, scope, MediaType.APPLICATION_FORM_URLENCODED_TYPE);
        String body = entityString(response);
        assertEquals(403, response.getStatus());
        assertEquals(MediaType.APPLICATION_XML_TYPE, response.getMediaType());
        assertTrue(body.contains("<Code>" + code + "</Code>"), body);
        if ("ec2".equals(scope)) {
            assertTrue(body.contains("<Response><Errors><Error>"), body);
            assertTrue(body.contains("<Message>You are not authorized to perform this operation."), body);
            assertTrue(body.contains("<RequestID>"), body);
        } else {
            assertTrue(body.contains("<ErrorResponse><Error>"), body);
            assertTrue(body.contains("<RequestId>"), body);
        }
    }

    @Test
    void blankContentTypePreservesTheUnrecognizedClientError() {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getHeaderString("Content-Type")).thenReturn(" ");
        when(request.getMediaType()).thenAnswer(invocation -> MediaType.valueOf(" "));

        Response response = IamEnforcementFilter.unrecognizedClientResponse("logs", request);

        assertEquals(403, response.getStatus());
        assertEquals(MediaType.APPLICATION_JSON_TYPE, response.getMediaType());
        assertEquals("UnrecognizedClientException", ((AwsErrorResponse) response.getEntity()).type());
    }

    @ParameterizedTest
    @CsvSource({"ec2,AuthFailure", "iam,InvalidClientTokenId", "sts,InvalidClientTokenId"})
    void unknownQueryAccessKeysUseTheServiceErrorEnvelope(String scope, String code) {
        ContainerRequestContext context = mock(ContainerRequestContext.class);
        when(context.getMediaType()).thenReturn(MediaType.APPLICATION_FORM_URLENCODED_TYPE);
        Response response = IamEnforcementFilter.unrecognizedClientResponse(scope, context);
        String body = entityString(response);
        assertEquals("ec2".equals(scope) ? 401 : 403, response.getStatus());
        assertTrue(body.contains("ec2".equals(scope)
                ? "AWS was not able to validate the provided access credentials"
                : "The security token included in the request is invalid"), body);
        assertTrue(body.contains("<Code>" + code + "</Code>"), body);
        assertTrue(body.contains("ec2".equals(scope) ? "<RequestID>" : "<RequestId>"), body);
    }

    @ParameterizedTest
    @CsvSource({"REST_XML, application/xml", "REST_JSON, application/json"})
    void restDenialUsesTheServiceCatalogProtocol(ServiceProtocol serviceProtocol, String expectedContentType) {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20261030/us-east-1/catalog-service/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        ServiceDescriptor descriptor = descriptor("catalog-service", serviceProtocol, Set.of("catalog-service"), null);
        requestContext.setAccountId("000000000000");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAUSER");
        when(request.getHeaderString("Authorization")).thenReturn(auth);
        stubClaim(request, WireProtocol.REST, descriptor);
        when(catalog.byCredentialScope("catalog-service")).thenReturn(Optional.of(descriptor));
        when(actionRegistry.resolveRoute("catalog-service", request)).thenReturn("catalog-service:Read");
        when(iamService.resolveCallerContext(eq("AKIAUSER"), any())).thenReturn(CallerContext.of(List.of()));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("catalog-service:Read"), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);

        newFilter().filter(request);

        ArgumentCaptor<Response> response = ArgumentCaptor.captor();
        verify(request).abortWith(response.capture());
        assertEquals(403, response.getValue().getStatus());
        assertEquals(MediaType.valueOf(expectedContentType), response.getValue().getMediaType());
    }

    /**
     * SNS refuses with its own {@code AuthorizationError}, the 403 every SNS operation lists, whichever action is
     * denied (a role it is passed as well as its own); another Query service still answers {@code AccessDenied}.
     */
    @Test
    void snsRefusesWithItsAuthorizationError() {
        for (String action : List.of("sns:Publish", "iam:PassRole")) {
            Response r = IamEnforcementFilter.accessDeniedResponse(
                    action, "sns", MediaType.APPLICATION_FORM_URLENCODED_TYPE);

            assertEquals(403, r.getStatus());
            String body = entityString(r);
            assertTrue(body.contains("<Code>AuthorizationError</Code>"), body);
            assertTrue(body.contains("<Type>Sender</Type>"), body);
            assertTrue(body.contains("User is not authorized to perform: " + action), body);
        }
        String sqs = entityString(IamEnforcementFilter.accessDeniedResponse(
                "sqs:SendMessage", "sqs", MediaType.APPLICATION_FORM_URLENCODED_TYPE));
        assertTrue(sqs.contains("<Code>AccessDenied</Code>"), sqs);
    }

    @Test
    void onlySqsAnswersADeniedJsonRequestWith403() {
        assertEquals(403, IamEnforcementFilter.accessDeniedResponse("sqs:SendMessage", "sqs",
                MediaType.APPLICATION_JSON_TYPE, null, WireProtocol.AWS_JSON_1_0).getStatus());
        assertEquals(400, IamEnforcementFilter.accessDeniedResponse("dynamodb:PutItem", "dynamodb",
                MediaType.APPLICATION_JSON_TYPE, null, WireProtocol.AWS_JSON_1_0).getStatus());
        assertEquals(400, IamEnforcementFilter.accessDeniedResponse("bedrock:InvokeDataAutomationAsync", "bedrock",
                MediaType.APPLICATION_JSON_TYPE, null, WireProtocol.AWS_JSON_1_1).getStatus());
    }

    @ParameterizedTest
    @CsvSource({"sqs,sqs:SendMessage,sqs:sendmessage", "sns,sns:Publish,SNS:Publish"})
    void anIntegrationIsAnsweredWithTheActionAsTheServiceWritesIt(String service, String action, String written) {
        String refusal = "User: x is not authorized to perform: %s on resource: y because no identity-based policy "
                + "allows the %s action";

        String body = entityString(IamEnforcementFilter.accessDeniedAnswer(service, WireProtocol.AWS_QUERY,
                refusal.formatted(action, action)));

        assertTrue(body.contains(refusal.formatted(written, written)), body);
    }

    @Test
    void s3GetsS3FlavoredXmlError() {
        // S3 — credential-scope is "s3"; S3 errors are <Error>... at the root, no <ErrorResponse> wrapper.
        Response r = IamEnforcementFilter.accessDeniedResponse(
                "s3:GetObject", "s3", null);

        assertEquals(403, r.getStatus());
        assertEquals(MediaType.APPLICATION_XML_TYPE, r.getMediaType());
        String body = entityString(r);
        assertTrue(body.startsWith("<?xml"), body);
        assertTrue(body.contains("<Error>"), body);
        assertTrue(body.contains("<Code>AccessDenied</Code>"), body);
        assertTrue(body.contains("User is not authorized to perform: s3:GetObject"), body);
        // S3 errors do not have the Query <Type>Sender</Type> envelope.
        assertTrue(!body.contains("<ErrorResponse>"), body);
    }

    @ParameterizedTest
    @CsvSource({
            "AWS_JSON_1_0, application/x-amz-json-1.0, dynamodb, PutItem",
            "AWS_JSON_1_1, application/x-amz-json-1.1, ssm, GetParameter"
    })
    void jsonProtocolGetsJsonErrorResponse(WireProtocol protocol, String contentType, String scope, String operation) {
        String action = scope + ":" + operation;
        Response r = IamEnforcementFilter.accessDeniedResponse(
                action, scope, MediaType.valueOf(contentType), null, protocol);

        assertEquals(400, r.getStatus());
        assertEquals(MediaType.APPLICATION_JSON_TYPE, r.getMediaType());
        String body = entityString(r);
        assertTrue(body.contains("\"__type\":\"AccessDeniedException\""), body);
        assertTrue(body.contains("User is not authorized to perform: " + action), body);
    }

    @Test
    void restJsonProtocolGetsJsonErrorResponse() {
        // Lambda / API Gateway — REST-JSON.
        Response r = IamEnforcementFilter.accessDeniedResponse(
                "lambda:InvokeFunction", "lambda", MediaType.APPLICATION_JSON_TYPE);

        assertEquals(403, r.getStatus());
        assertEquals(MediaType.APPLICATION_JSON_TYPE, r.getMediaType());
        String body = entityString(r);
        assertTrue(body.contains("\"__type\":\"AccessDeniedException\""), body);
    }

    @Test
    void formEncodedTakesPrecedenceOverNonS3Service() {
        // Even if the credentialScope isn't recognized, a form-encoded body
        // means we're talking to a Query-protocol service — XML response.
        Response r = IamEnforcementFilter.accessDeniedResponse(
                "rds:CreateDBInstance", "rds", MediaType.APPLICATION_FORM_URLENCODED_TYPE);

        assertEquals(MediaType.APPLICATION_XML_TYPE, r.getMediaType());
        assertTrue(entityString(r).contains("<ErrorResponse>"));
    }

    @Test
    void s3WithFormEncodedBodyStillGetsS3XmlShape() {
        // S3 presigned POST uploads use multipart/form-data, not x-www-form-urlencoded,
        // but if a form-encoded body ever does land here, the s3 scope must still win.
        Response r = IamEnforcementFilter.accessDeniedResponse(
                "s3:PutObject", "s3", MediaType.APPLICATION_FORM_URLENCODED_TYPE);

        String body = entityString(r);
        assertTrue(body.contains("<Error>"));
        assertTrue(!body.contains("<ErrorResponse>"));
    }

    @Test
    void unknownContentTypeFallsBackToJson() {
        // No Content-Type at all — most likely a GET against a REST-JSON service.
        Response r = IamEnforcementFilter.accessDeniedResponse(
                "kms:Decrypt", "kms", null);

        assertEquals(MediaType.APPLICATION_JSON_TYPE, r.getMediaType());
        assertTrue(entityString(r).contains("\"__type\":\"AccessDeniedException\""));
    }

    private static String entityString(Response r) {
        Object entity = r.getEntity();
        assertNotNull(entity, "response body should not be null");
        if (entity instanceof byte[] b) {
            return new String(b, StandardCharsets.UTF_8);
        }
        if (entity instanceof AwsErrorResponse error) {
            // Serialized as the response writer serializes it.
            try {
                return JacksonConfig.jsonMapper().writeValueAsString(error);
            } catch (JacksonException e) {
                throw new AssertionError(e);
            }
        }
        return entity.toString();
    }

    @Test
    void aDeniedExtraActionNamesThePermissionAndRecordsTheOperation() {
        // A PutObject placing a legal hold also needs s3:PutObjectLegalHold. The denial names that
        // permission, while CloudTrail records PutObject, the operation that was refused.
        assertEquals("PutObject", deniedExtraActionEvent("s3:PutObject", "PUT", new MultivaluedHashMap<>(),
                "x-amz-object-lock-legal-hold", "ON", "s3:PutObject", "s3:PutObjectLegalHold"));
        // A retention change asking for the bypass is recorded as the retention change, under the name the
        // S3 user guide gives it, PutObjectLockRetention.
        MultivaluedHashMap<String, String> retention = new MultivaluedHashMap<>();
        retention.putSingle("retention", "");
        assertEquals("PutObjectLockRetention", deniedExtraActionEvent("s3:PutObjectRetention", "PUT", retention,
                "x-amz-bypass-governance-retention", "true", "s3:PutObjectRetention",
                "s3:BypassGovernanceRetention"));
        // GetObjectAttributes is checked as the read and as its own action; denied the second, it is
        // recorded as GetObjectAttributes, not as the read.
        MultivaluedHashMap<String, String> attributes = new MultivaluedHashMap<>();
        attributes.putSingle("attributes", "");
        assertEquals("GetObjectAttributes", deniedExtraActionEvent("s3:GetObjectAttributes", "GET", attributes,
                "x-amz-object-attributes", "ETag", "s3:GetObject", "s3:GetObjectAttributes"));
    }

    @Test
    void aDeniedRequestIsRecordedAsTheOperationItMatched() {
        // CreateMultipartUpload and CompleteMultipartUpload are both checked as s3:PutObject, and are
        // recorded as the operation each request matched. An upload placing a legal hold also needs
        // s3:PutObjectLegalHold, and a conditional complete needs s3:GetObject.
        MultivaluedHashMap<String, String> create = new MultivaluedHashMap<>();
        create.putSingle("uploads", "");
        assertEquals("CreateMultipartUpload", deniedExtraActionEvent("s3:CreateMultipartUpload", "POST", create,
                "x-amz-object-lock-legal-hold", "ON", "s3:PutObject", "s3:PutObjectLegalHold"));
        MultivaluedHashMap<String, String> complete = new MultivaluedHashMap<>();
        complete.putSingle("uploadId", "u1");
        assertEquals("CompleteMultipartUpload", deniedExtraActionEvent("s3:CompleteMultipartUpload", "POST",
                complete, "If-Match", "\"etag\"", "s3:PutObject", "s3:GetObject"));
        // HeadBucket is checked as s3:ListBucket, as ListObjects is, and is recorded as itself; CopyObject is
        // checked as s3:PutObject and is recorded as itself; ListObjectsV2 is recorded as ListObjects.
        assertEquals("HeadBucket", deniedExtraActionEvent("s3:HeadBucket", "HEAD", new MultivaluedHashMap<>(),
                "x-amz-expected-bucket-owner", "222233334444", "s3:ListBucket", "s3:ListBucket"));
        assertEquals("CopyObject", deniedExtraActionEvent("s3:CopyObject", "PUT", new MultivaluedHashMap<>(),
                "x-amz-copy-source", "/source/key", "s3:PutObject", "s3:PutObject"));
        assertEquals("ListObjects", deniedExtraActionEvent("s3:ListObjectsV2", "GET", new MultivaluedHashMap<>(),
                "x-amz-expected-bucket-owner", "222233334444", "s3:ListBucket", "s3:ListBucket"));
    }

    @Test
    void aDeniedRequestWhoseOperationIsNoDataEventIsNotRecordedAsOne() {
        // ListBuckets and GetBucketPolicy are management events, not data events.
        assertNull(deniedExtraActionEvent("s3:ListBuckets", "GET", new MultivaluedHashMap<>(),
                "x-amz-expected-bucket-owner", "222233334444", "s3:ListAllMyBuckets", "s3:ListAllMyBuckets"));
        MultivaluedHashMap<String, String> policy = new MultivaluedHashMap<>();
        policy.putSingle("policy", "");
        assertNull(deniedExtraActionEvent("s3:GetBucketPolicy", "GET", policy,
                "x-amz-expected-bucket-owner", "222233334444", "s3:GetBucketPolicy", "s3:GetBucketPolicy"));
    }

    @Test
    void theGovernanceBypassDecisionIsRecordedForS3ToHonour() {
        // S3Controller lets a delete bypass a lock only as far as this check approved it, so a lock set
        // after the check is refused rather than bypassed without the permission.
        assertEquals(Boolean.FALSE, governanceBypassDecision(false));
        assertEquals(Boolean.TRUE, governanceBypassDecision(true));
    }

    /** Runs an allowed versioned delete sending the bypass header and returns the decision recorded. */
    private Boolean governanceBypassDecision(boolean overrides) {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        UriInfo uriInfo = mock(UriInfo.class);
        MultivaluedHashMap<String, String> query = new MultivaluedHashMap<>();
        query.putSingle("versionId", "v1");
        when(uriInfo.getPath()).thenReturn("/bucket/object");
        when(uriInfo.getQueryParameters()).thenReturn(query);
        when(containerRequest.getUriInfo()).thenReturn(uriInfo);
        when(containerRequest.getMethod()).thenReturn("DELETE");
        String auth = "AWS4-HMAC-SHA256 Credential=AKIABYPASS/20260706/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("222233334444");
        requestContext.setRegion("us-east-1");
        requestContext.setIamGovernanceBypass(null);
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIABYPASS");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getHeaderString("x-amz-bypass-governance-retention")).thenReturn("true");
        // Matched to its route, as S3's REST requests are: the operation is DeleteObject, its action the version's.
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY)).thenReturn(ProtocolClaim.rest());
        when(actionRegistry.resolveRoute("s3", containerRequest)).thenReturn("s3:DeleteObjectVersion");
        when(actionRegistry.operationForRoute("s3", "s3:DeleteObjectVersion", containerRequest))
                .thenReturn("s3:DeleteObject");
        when(iamService.resolveCallerContext(eq("AKIABYPASS"), any())).thenReturn(CallerContext.of(List.of()));
        when(arnBuilder.buildResources(eq("s3"), any(), eq(containerRequest), eq("us-east-1"), eq("222233334444"), eq("aws")))
                .thenReturn(List.of("arn:aws:s3:::bucket/object"));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        when(conditionContextResolver.s3OverridesGovernanceRetention(any())).thenReturn(overrides);

        newFilter(mock(CurrentVertxRequest.class), mock(CloudTrailService.class)).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        return requestContext.getIamGovernanceBypass();
    }

    /**
     * Runs an S3 request matched to {@code operation} whose own action is allowed and whose extra action is
     * denied, asserts the denial names the extra action, and returns the event name CloudTrail recorded for
     * it, or null when it recorded none. The same action given twice is the request's own action, denied.
     */
    private String deniedExtraActionEvent(String operation, String method, MultivaluedHashMap<String, String> query,
                                          String header, String headerValue, String allowedAction,
                                          String deniedAction) {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        when(containerRequest.getProperty(IamEnforcementFilter.RESOLVED_OPERATION_PROPERTY)).thenReturn(operation);
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getPath()).thenReturn("/bucket/object");
        when(uriInfo.getQueryParameters()).thenReturn(query);
        when(containerRequest.getUriInfo()).thenReturn(uriInfo);
        when(containerRequest.getMethod()).thenReturn(method);
        String auth = "AWS4-HMAC-SHA256 Credential=AKIAEXTRA/20260706/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("222233334444");
        requestContext.setRegion("us-east-1");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("AKIAEXTRA");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(containerRequest.getHeaderString(header)).thenReturn(headerValue);
        // Matched to the route of the operation, as S3's REST requests are.
        when(containerRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY)).thenReturn(ProtocolClaim.rest());
        when(actionRegistry.resolveRoute("s3", containerRequest)).thenReturn(allowedAction);
        when(actionRegistry.operationForRoute("s3", allowedAction, containerRequest)).thenReturn(operation);
        when(iamService.resolveCallerContext(eq("AKIAEXTRA"), any())).thenReturn(CallerContext.of(List.of()));
        when(arnBuilder.buildResources(eq("s3"), any(), eq(containerRequest), eq("us-east-1"), eq("222233334444"), eq("aws")))
                .thenReturn(List.of("arn:aws:s3:::bucket/object"));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq(allowedAction), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq(deniedAction), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);
        // A bypass header counts only on a request that overrides a governance lock.
        when(conditionContextResolver.s3OverridesGovernanceRetention(any())).thenReturn(true);
        CloudTrailService cloudTrail = mock(CloudTrailService.class);

        newFilter(mock(CurrentVertxRequest.class), cloudTrail).filter(containerRequest);

        ArgumentCaptor<Response> denied = ArgumentCaptor.captor();
        verify(containerRequest).abortWith(denied.capture());
        assertEquals(403, denied.getValue().getStatus());
        assertTrue(entityString(denied.getValue()).contains(deniedAction));
        ArgumentCaptor<CloudTrailService.S3EventInput> event = ArgumentCaptor.captor();
        verify(cloudTrail, atMost(1)).emitS3DataEvent(event.capture());
        return event.getAllValues().isEmpty() ? null : event.getValue().eventName();
    }

    @Test
    void s3ResourceAccountIsTheBucketOwnerNotTheCallerOnCrossAccountAccess() {
        // An S3 bucket ARN carries no account, so aws:ResourceAccount has to come from S3 state.
        // The caller is 222233334444 and the bucket belongs to 111111111111; a policy conditioned
        // on aws:ResourceAccount must see the owner, not the caller.
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        Map<String, List<String>> conditions = Map.of("s3:prefix", List.of("shared/"));

        String auth = "AWS4-HMAC-SHA256 Credential=ASIACROSS/20260706/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("222233334444");
        requestContext.setRegion("us-east-1");

        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIACROSS");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("s3", containerRequest)).thenReturn("s3:ListBucket");
        when(iamService.resolveCallerContext(eq("ASIACROSS"), any()))
                .thenReturn(CallerContext.of(List.of("""
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Allow","Action":"s3:ListBucket","Resource":"*"}
                        ]}""")));
        when(arnBuilder.buildResources(eq("s3"), any(), eq(containerRequest), eq("us-east-1"), eq("222233334444"), eq("aws")))
                .thenReturn(List.of("arn:aws:s3:::partner-bucket"));
        when(conditionContextResolver.resolve("s3", "s3:ListBucket", containerRequest))
                .thenReturn(conditions);

        Map<String, List<String>> expected = IamConditionContextResolver.withGlobalContext(
                conditions, "arn:aws:s3:::partner-bucket", "us-east-1", "222233334444", "111111111111", "s3:ListBucket");
        assertEquals(List.of("111111111111"), expected.get("aws:ResourceAccount"));

        when(evaluator.evaluateResourcePolicyFor(any(), any(), anyString(), anyString(), any()))
                .thenReturn(ResourcePolicyDecision.NEUTRAL);
        when(evaluator.evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.CROSS_ACCOUNT),
                eq("s3:ListBucket"),
                eq("arn:aws:s3:::partner-bucket"),
                sameContext(expected)))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        filterWithBucketOwner("111111111111").filter(containerRequest);

        verify(evaluator).evaluateResolvedResourcePolicy(
                any(),
                eq(ResourcePolicyDecision.NEUTRAL),
                eq(ResourceAccountRelationship.CROSS_ACCOUNT),
                eq("s3:ListBucket"),
                eq("arn:aws:s3:::partner-bucket"),
                sameContext(expected));
    }

    private static final String METHOD_ARN = "arn:aws:execute-api:us-east-1:111122223333:abc123/v1/GET/open";
    private static final String METHOD_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*",
              "Action":"execute-api:Invoke","Resource":"arn:aws:execute-api:us-east-1:111122223333:abc123/*"}]}""";
    private static final Map<String, List<String>> SOURCE_IP = Map.of("aws:SourceIp", List.of("203.0.113.9"));

    @ParameterizedTest
    @EnumSource(value = ResourcePolicyDecision.class, names = {"ALLOW", "EXPLICIT_DENY", "NEUTRAL"})
    void anAnonymousCallerGetsWhatTheResourcePolicyDecides(ResourcePolicyDecision decided) {
        when(evaluator.evaluateResourcePolicyFor(eq(List.of(METHOD_POLICY)), any(), eq("execute-api:Invoke"),
                eq(METHOD_ARN), any())).thenReturn(decided);
        IamEnforcementFilter filter = filterWithPolicy(METHOD_POLICY, "111122223333");

        assertEquals(decided, filter.anonymousCallerDecision("execute-api:Invoke", METHOD_ARN, SOURCE_IP));
        assertEquals(decided == ResourcePolicyDecision.ALLOW,
                filter.allowsAnonymousCaller("execute-api:Invoke", METHOD_ARN, SOURCE_IP));

        ArgumentCaptor<RequestPrincipal> principal = ArgumentCaptor.captor();
        ArgumentCaptor<Map<String, List<String>>> context = ArgumentCaptor.captor();
        verify(evaluator, times(2)).evaluateResourcePolicyFor(any(), principal.capture(), any(), any(),
                context.capture());
        assertEquals(RequestPrincipal.anonymous(), principal.getValue());
        assertEquals(List.of("203.0.113.9"), context.getValue().get("aws:SourceIp"));
        assertEquals(List.of("111122223333"), context.getValue().get("aws:ResourceAccount"));
        // Catches: a caller no credential names given a principal, or a transport the request never showed
        assertFalse(context.getValue().containsKey("aws:PrincipalArn"));
        assertFalse(context.getValue().containsKey("aws:PrincipalAccount"));
        assertFalse(context.getValue().containsKey("aws:SecureTransport"));
    }

    @Test
    void anAnonymousCallerOfAResourceWithoutAPolicyHasNoAllow() {
        IamEnforcementFilter filter = newFilter();

        assertEquals(ResourcePolicyDecision.NEUTRAL,
                filter.anonymousCallerDecision("execute-api:Invoke", METHOD_ARN, SOURCE_IP));
        assertFalse(filter.allowsAnonymousCaller("execute-api:Invoke", METHOD_ARN, SOURCE_IP));
        verify(evaluator, never()).evaluateResourcePolicyFor(any(), any(), any(), any(), any());
    }

    @Test
    void anAnonymousCallerIsAllowedWithEnforcementOff() {
        when(iamConfig.enforcementEnabled()).thenReturn(false);
        IamEnforcementFilter filter = filterWithPolicy(METHOD_POLICY, "111122223333");

        assertEquals(ResourcePolicyDecision.ALLOW,
                filter.anonymousCallerDecision("execute-api:Invoke", METHOD_ARN, SOURCE_IP));
        assertTrue(filter.allowsAnonymousCaller("execute-api:Invoke", METHOD_ARN, SOURCE_IP));
        verify(evaluator, never()).evaluateResourcePolicyFor(any(), any(), any(), any(), any());
    }

    /** A policy denying an address has to hold for a write made after the request from that address was answered. */
    @Test
    void aCheckAskedAfterTheRequestIsMadeInTheContextOfItsConnection() {
        signedForExecuteApi("ASIAROLEB");
        requestContext.setAccessKeyId("ASIAROLEB");
        requestContext.setAccountId("111122223333");
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("s3:PutObject"), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.remoteAddress()).thenReturn(SocketAddress.inetSocketAddress(4000, "203.0.113.9"));
        when(request.getHeader("User-Agent")).thenReturn("agent/1");
        RoutingContext routing = mock(RoutingContext.class);
        when(routing.request()).thenReturn(request);
        CurrentVertxRequest current = mock(CurrentVertxRequest.class);
        when(current.getCurrent()).thenReturn(routing);
        IamEnforcementFilter filter = newFilter(current);

        Optional<String> during = filter.serviceRequestRefusal("s3:PutObject", "arn:aws:s3:::data/t/f");
        BiFunction<String, String, Optional<String>> check = filter.serviceRequestCheck();
        when(current.getCurrent()).thenReturn(null);
        Optional<String> after = check.apply("s3:PutObject", "arn:aws:s3:::data/t/f");

        assertTrue(during.isPresent());
        assertEquals(during, after);
        ArgumentCaptor<Map<String, List<String>>> context = ArgumentCaptor.captor();
        verify(evaluator, times(2)).evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(),
                context.capture());
        assertTrue(context.getValue().toString().contains("agent/1"), context.getValue().toString());
        Map<String, List<String>> asked = new HashMap<>(context.getAllValues().getFirst());
        Map<String, List<String>> askedAfter = new HashMap<>(context.getValue());
        for (String clock : List.of("aws:CurrentTime", "aws:EpochTime")) {
            asked.remove(clock);
            askedAfter.remove(clock);
        }
        assertEquals(asked, askedAfter);
    }

    /**
     * A caller IAM no longer holds when a check is asked after its request was answered has nothing a policy allows it:
     * the IAM user guide's forward access sessions page has the service receiving such a request check "the
     * permissions of the same IAM principal". The refusal names the caller as the request did.
     */
    @Test
    void aCheckAskedAfterTheRequestRefusesACallerIamNoLongerHolds() {
        String sessionArn = callingAfterTheRequest();
        IamEnforcementFilter filter = newFilter();

        BiFunction<String, String, Optional<String>> check = filter.serviceRequestCheck();
        when(iamService.resolveCallerContext(eq("ASIAROLEB"), any())).thenReturn(null);

        assertEquals(Optional.of("User: " + sessionArn + " is not authorized to perform: s3:GetObject on resource: "
                        + "arn:aws:s3:::data/t/f because no identity-based policy allows the s3:GetObject action"),
                check.apply("s3:GetObject", "arn:aws:s3:::data/t/f"));
    }

    /** A user whose access key is deactivated after its request was answered is refused as the filter refuses it. */
    @Test
    void aCheckAskedAfterTheRequestRefusesACallerWhoseKeyIsNoLongerActive() {
        signedForExecuteApi("AKIAUSERB");
        requestContext.setAccessKeyId("AKIAUSERB");
        requestContext.setAccountId("111122223333");
        String userArn = "arn:aws:iam::111122223333:user/user-b";
        when(iamService.resolveCallerArns("AKIAUSERB")).thenReturn(Optional.of(new CallerArns(userArn, userArn)));
        IamEnforcementFilter filter = newFilter();

        BiFunction<String, String, Optional<String>> check = filter.serviceRequestCheck();
        when(iamService.isInactiveAccessKey("AKIAUSERB")).thenReturn(true);

        assertEquals(Optional.of("User: " + userArn + " is not authorized to perform: s3:PutObject on resource: "
                        + "arn:aws:s3:::data/t/f because no identity-based policy allows the s3:PutObject action"),
                check.apply("s3:PutObject", "arn:aws:s3:::data/t/f"));
    }

    /**
     * A request a service makes to another as its caller, asked after the caller's request was answered, is decided on
     * the resource its service holds by the name given, read in the caller's account, with the condition keys the
     * request carries.
     */
    @Test
    void aForwardedCheckAskedAfterTheRequestDecidesTheServicesRequestAsItsCaller() {
        String sessionArn = callingAfterTheRequest();
        StoredResourceArns kms = heldKey(true);
        when(conditionContextResolver.forwardedConditions(eq(DECRYPT_THROUGH_S3), eq(KEY_ARN), eq("us-east-1"), any(),
                eq("111122223333"), isNull()))
                .thenReturn(new HashMap<>(Map.of("kms:ViaService", List.of("s3.us-east-1.amazonaws.com"))));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("kms:Decrypt"), eq(KEY_ARN), any()))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);
        IamEnforcementFilter filter = newFilter();

        IamEnforcementFilter.ForwardedRequestCheck check = filter.forwardedRequestCheck();
        Optional<String> refusal = check.refusal(null, DECRYPT_THROUGH_S3, "alias/data", null, "us-east-1", null);

        assertTrue(refusal.orElseThrow().startsWith("User: " + sessionArn + " is not authorized to perform: "
                + "kms:Decrypt on resource: " + KEY_ARN), refusal.toString());
        verify(kms).findInAccount("key", List.of("alias/data"), "111122223333", "us-east-1");
        ArgumentCaptor<Map<String, List<String>>> context = ArgumentCaptor.captor();
        verify(evaluator, atLeastOnce()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("kms:Decrypt"),
                eq(KEY_ARN), context.capture());
        assertEquals(List.of("s3.us-east-1.amazonaws.com"), context.getValue().get("kms:ViaService"));
    }

    /**
     * The request the service sends is decided on no connection, as {@code authorizeForwarded} decides it: the address
     * the caller's own request arrived from is not one it carries where IAM decided that request on none, nor its VPC
     * endpoint the one it goes through.
     */
    @Test
    void aForwardedCheckIsDecidedOnNoConnectionAsTheRequestItsServiceSends() {
        callingAfterTheRequest();
        heldKey(true);
        when(conditionContextResolver.forwardedConditions(any(), any(), any(), any(), any(), any()))
                .thenReturn(forwardedCall(Map.of("kms:ViaService", List.of("s3.us-east-1.amazonaws.com"))));
        CurrentVertxRequest current = arrivingFrom("203.0.113.9");
        IamEnforcementFilter filter = newFilter(current);

        IamEnforcementFilter.ForwardedRequestCheck check = filter.forwardedRequestCheck();
        when(current.getCurrent()).thenReturn(null);
        check.refusal(null, DECRYPT_THROUGH_S3, "alias/data", null, "us-east-1", null);

        ArgumentCaptor<Map<String, List<String>>> context = ArgumentCaptor.captor();
        verify(evaluator, atLeastOnce()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("kms:Decrypt"),
                eq(KEY_ARN), context.capture());
        assertEquals(List.of("s3.us-east-1.amazonaws.com"), context.getValue().get("kms:ViaService"));
        assertFalse(context.getValue().containsKey("aws:SourceIp"), context.getValue().toString());
    }

    /**
     * The forward access sessions page: "A FAS request can occur after an initial request reaches a public AWS service
     * endpoint. In this case, subsequent FAS requests use the same aws:SourceIP condition key value". A request the
     * service sends after the caller's carries the address IAM decided the caller's request on, though asked in another
     * scope, and not the one of the connection it is asked on.
     */
    @Test
    void aForwardedCheckCarriesTheAddressTheCallersRequestWasDecidedOn() {
        callingAfterTheRequest();
        heldKey(true);
        when(conditionContextResolver.forwardedConditions(any(), any(), any(), any(), any(), any()))
                .thenReturn(forwardedCall(Map.of("kms:ViaService", List.of("s3.us-east-1.amazonaws.com"))));
        requestContext.decidedOnForwardedConnectionKeys(Map.of("aws:SourceIp", List.of("203.0.113.9")));
        IamEnforcementFilter filter = newFilter(arrivingFrom("10.0.1.15"));

        IamEnforcementFilter.ForwardedRequestCheck check = filter.forwardedRequestCheck();
        // Another scope, holding none of the request's keys.
        requestContext.decidedOnForwardedConnectionKeys(Map.of());
        check.refusal(null, DECRYPT_THROUGH_S3, "alias/data", null, "us-east-1", null);

        ArgumentCaptor<Map<String, List<String>>> context = ArgumentCaptor.captor();
        verify(evaluator, atLeastOnce()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("kms:Decrypt"),
                eq(KEY_ARN), context.capture());
        assertEquals(List.of("203.0.113.9"), context.getValue().get("aws:SourceIp"));
    }

    /**
     * A request a service makes as its caller is not sent through the VPC endpoint the caller's own request is: the
     * forward access sessions page says the values the endpoint gives the caller's request "are not used in FAS
     * requests", so the endpoint's policy does not decide it. The caller's own request asked again still goes through
     * the endpoint, whose policy refuses it.
     */
    @Test
    void aCallerRequestCheckIsNotSentThroughTheVpcEndpointTheCallersRequestIs() {
        callingAfterTheRequest();
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        String denyAll = """
                {"Statement":[{"Effect":"Deny","Principal":"*","Action":"*","Resource":"*"}]}""";
        when(evaluator.evaluateResourcePolicyFor(eq(List.of(denyAll)), any(), any(), any(), any()))
                .thenReturn(ResourcePolicyDecision.EXPLICIT_DENY);
        RequestEndpoint endpoint = new RequestEndpoint("vpce-0123456789abcdef0", "vpc-0a1b2c3d",
                "arn:aws:ec2:us-east-1:111122223333:vpc/vpc-0a1b2c3d", "10.0.1.15", "111122223333", null, null,
                denyAll);
        RequestEndpoints endpoints = mock(RequestEndpoints.class);
        when(endpoints.route(any(), any(), any())).thenAnswer(call -> call.getArgument(0) == null ? null
                : call.<RequestConnection>getArgument(0).through(endpoint));
        CurrentVertxRequest current = arrivingFrom("10.0.1.15");
        IamEnforcementFilter filter = routingFilter(current, endpoints);

        IamEnforcementFilter.CallerRequestCheck check = filter.callerRequestCheck();
        IamEnforcementFilter.OperationRecheck recheck = filter.operationRecheck();
        when(current.getCurrent()).thenReturn(null);

        assertEquals(Optional.empty(), check.refusal("dynamodb", "s3:GetObject", "arn:aws:s3:::data/t/f"));
        assertTrue(recheck.action("dynamodb:ImportTable", TABLE_ARN).isPresent());
        ArgumentCaptor<Map<String, List<String>>> made = ArgumentCaptor.captor();
        verify(evaluator, atLeastOnce()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("s3:GetObject"),
                eq("arn:aws:s3:::data/t/f"), made.capture());
        assertFalse(made.getValue().containsKey("aws:SourceVpce"), made.getValue().toString());
    }

    /**
     * The filter keeps the address it decided the request on for the calls its service makes as the caller: the
     * request's own, made to a public endpoint, and none for one its client's route sends through a VPC endpoint,
     * which carries no aws:SourceIp. It is settled on the request's own resources, so a check decided after them on
     * another connection leaves it.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theFilterKeepsTheAddressItDecidedTheRequestOnForTheCallsItsServiceMakes(boolean throughEndpoint) {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        String auth = "AWS4-HMAC-SHA256 Credential=ASIASESSION/20260629/us-east-1/s3/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        requestContext.setAccountId("222233334444");
        requestContext.setRegion("us-east-1");
        when(accountResolver.extractAccessKeyId(auth)).thenReturn("ASIASESSION");
        when(accountResolver.resolve(auth)).thenReturn("000000000000");
        when(containerRequest.getHeaderString("Authorization")).thenReturn(auth);
        when(actionRegistry.resolve("s3", containerRequest)).thenReturn("s3:GetObject");
        when(iamService.resolveCallerContext(eq("ASIASESSION"), any())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:GetObject","Resource":"arn:aws:s3:::mybucket/obj"}]}""")));
        when(arnBuilder.buildResources(eq("s3"), any(), eq(containerRequest), eq("us-east-1"), eq("222233334444"),
                eq("aws"))).thenReturn(List.of("arn:aws:s3:::mybucket/obj"));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("s3:GetObject"),
                eq("arn:aws:s3:::mybucket/obj"), any())).thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        RequestEndpoint endpoint = new RequestEndpoint("vpce-0123456789abcdef0", "vpc-0a1b2c3d",
                "arn:aws:ec2:us-east-1:222233334444:vpc/vpc-0a1b2c3d", "10.0.1.15", "222233334444", null, null, null);
        when(evaluator.evaluateResourcePolicyFor(eq(List.of(endpoint.policy())), any(), any(), any(), any()))
                .thenReturn(ResourcePolicyDecision.ALLOW);
        RequestEndpoints endpoints = mock(RequestEndpoints.class);
        when(endpoints.route(any(), any(), any())).thenAnswer(call -> throughEndpoint && call.getArgument(0) != null
                ? call.<RequestConnection>getArgument(0).through(endpoint) : call.getArgument(0));

        routingFilter(arrivingFrom("203.0.113.9"), endpoints).filter(containerRequest);

        verify(containerRequest, never()).abortWith(any());
        assertEquals(throughEndpoint ? Map.of() : Map.of("aws:SourceIp", List.of("203.0.113.9")),
                requestContext.getForwardedConnectionKeys());
        requestContext.decidedOnForwardedConnectionKeys(Map.of());
        assertEquals(throughEndpoint ? Map.of() : Map.of("aws:SourceIp", List.of("203.0.113.9")),
                requestContext.getForwardedConnectionKeys());
    }

    /** {@code keys} with the values the guide gives a call a service makes with forward access sessions. */
    private static Map<String, List<String>> forwardedCall(Map<String, List<String>> keys) {
        Map<String, List<String>> forwarded = new HashMap<>(keys);
        IamConditionContextResolver.putForwardedCallValues(forwarded);
        return forwarded;
    }

    /** A filter routing each request's connection as {@code endpoints} routes it. */
    private IamEnforcementFilter routingFilter(CurrentVertxRequest current, RequestEndpoints endpoints) {
        @SuppressWarnings("unchecked")
        Instance<ScpProvider> scpProvider = mock(Instance.class);
        when(scpProvider.isResolvable()).thenReturn(false);
        return new IamEnforcementFilter(config, accountResolver, iamService, evaluator, actionRegistry,
                new AwsQueryServiceResolver(catalog), arnBuilder, requestContext, conditionContextResolver,
                mock(CloudTrailService.class), current, catalog, scpProvider, sessionAccountLookup, null, null,
                Clock.systemUTC(), null, null, endpoints);
    }

    /**
     * The IAM user guide: "When FAS requests are made, aws:CalledVia, aws:CalledViaFirst, and aws:CalledViaLast
     * condition keys are populated with the service principal of the service that initiated the FAS call", "Additional
     * FAS requests can be made by services who have received a FAS request", and "The aws:CalledVia key contains an
     * ordered list of each service in the chain": the request S3 makes to AWS KMS for one DynamoDB made as the caller
     * is called via DynamoDB and then S3.
     */
    @Test
    void aForwardedCheckOfARequestAnotherServiceMadeIsCalledViaBothInTheirOrder() {
        callingAfterTheRequest();
        heldKey(true);
        when(conditionContextResolver.forwardedConditions(any(), any(), any(), any(), any(), any()))
                .thenReturn(new HashMap<>(Map.of("kms:ViaService", List.of("s3.us-east-1.amazonaws.com"))));
        IamEnforcementFilter filter = newFilter();

        filter.forwardedRequestCheck().refusal("dynamodb", DECRYPT_THROUGH_S3, "alias/data", null, "us-east-1", null);

        ArgumentCaptor<Map<String, List<String>>> context = ArgumentCaptor.captor();
        verify(evaluator, atLeastOnce()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("kms:Decrypt"),
                eq(KEY_ARN), context.capture());
        assertEquals(List.of("dynamodb.amazonaws.com", "s3.amazonaws.com"), context.getValue().get("aws:CalledVia"));
        assertEquals(List.of("dynamodb.amazonaws.com"), context.getValue().get("aws:CalledViaFirst"));
        assertEquals(List.of("s3.amazonaws.com"), context.getValue().get("aws:CalledViaLast"));
        assertEquals(List.of("s3.us-east-1.amazonaws.com"), context.getValue().get("kms:ViaService"));
    }

    /**
     * A request a service makes as its caller is called via that service alone, the one making it; one whose service
     * is not named holds none of the keys.
     */
    @Test
    void aCallerRequestCheckIsCalledViaTheServiceMakingIt() {
        callingAfterTheRequest();
        IamEnforcementFilter filter = newFilter();

        filter.callerRequestCheck().refusal("dynamodb", "s3:GetObject", "arn:aws:s3:::data/t/f");
        filter.serviceRequestCheck().apply("s3:PutObject", "arn:aws:s3:::data/t/f");

        ArgumentCaptor<Map<String, List<String>>> made = ArgumentCaptor.captor();
        verify(evaluator, atLeastOnce()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("s3:GetObject"),
                eq("arn:aws:s3:::data/t/f"), made.capture());
        assertEquals(List.of("dynamodb.amazonaws.com"), made.getValue().get("aws:CalledVia"));
        assertEquals(List.of("dynamodb.amazonaws.com"), made.getValue().get("aws:CalledViaFirst"));
        assertEquals(List.of("dynamodb.amazonaws.com"), made.getValue().get("aws:CalledViaLast"));
        ArgumentCaptor<Map<String, List<String>>> unnamed = ArgumentCaptor.captor();
        verify(evaluator, atLeastOnce()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("s3:PutObject"),
                eq("arn:aws:s3:::data/t/f"), unnamed.capture());
        assertFalse(unnamed.getValue().containsKey("aws:CalledVia"), unnamed.getValue().toString());
    }

    /**
     * The service-linked role DynamoDB creates as the caller is asked of IAM with the keys of the request that creates
     * it ({@link IamConditionContextResolver#createdRoleConditions}), the service it is called via among them.
     */
    @Test
    void aCreatedRoleIsDecidedWithTheKeysOfTheRequestCreatingIt() {
        callingAfterTheRequest();
        IamAuthorizedActions.CreatedRole created = IamAuthorizedActions
                .createdRoles("dynamodb:UpdateContributorInsights").getFirst();
        String roleArn = "arn:aws:iam::111122223333:role/aws-service-role/" + created.principal() + "/"
                + created.role();
        when(conditionContextResolver.createdRoleConditions(created)).thenReturn(Map.of(
                "aws:CalledVia", List.of("dynamodb.amazonaws.com"),
                "aws:CalledViaLast", List.of("dynamodb.amazonaws.com")));
        IamEnforcementFilter filter = newFilter();

        filter.createdRoleRefusal(created, roleArn);

        ArgumentCaptor<Map<String, List<String>>> context = ArgumentCaptor.captor();
        verify(evaluator, atLeastOnce()).evaluateResolvedResourcePolicy(any(), any(), any(),
                eq("iam:CreateServiceLinkedRole"), eq(roleArn), context.capture());
        assertEquals(List.of("dynamodb.amazonaws.com"), context.getValue().get("aws:CalledVia"));
        assertEquals(List.of("dynamodb.amazonaws.com"), context.getValue().get("aws:CalledViaLast"));
    }

    /** A key KMS holds but no longer acts on is refused as {@code authorizeForwarded} refuses it, with S3's words. */
    @Test
    void aForwardedCheckRefusesAResourceItsServiceNoLongerActsOn() {
        callingAfterTheRequest();
        heldKey(false);
        IamEnforcementFilter filter = newFilter();

        assertEquals(Optional.of("Access Denied"), filter.forwardedRequestCheck()
                .refusal(null, DECRYPT_THROUGH_S3, "alias/data", null, "us-east-1", null));
        verify(evaluator, never()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("kms:Decrypt"), any(), any());
    }

    /** A name the service holds nothing under is not checked, as the handler answers for it. */
    @Test
    void aForwardedCheckChecksNothingOnANameItsServiceHoldsNothingUnder() {
        callingAfterTheRequest();
        when(arnBuilder.storedResourceArns("kms")).thenReturn(mock(StoredResourceArns.class));
        IamEnforcementFilter filter = newFilter();

        assertEquals(Optional.empty(), filter.forwardedRequestCheck()
                .refusal(null, DECRYPT_THROUGH_S3, "alias/missing", null, "us-east-1", null));
    }

    /**
     * What an operation's service checks again while the operation runs is the start's decision made again: the
     * operation's action is the caller's own request, on the connection it arrived on, made through no service.
     */
    @Test
    void aRecheckDecidesTheOperationsActionAgainAsTheCallersOwnRequestOnItsConnection() {
        String sessionArn = callingAfterTheRequest();
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("dynamodb:BulkPutItems"), eq(TABLE_ARN),
                any())).thenReturn(IamPolicyEvaluator.Decision.DENY);
        CurrentVertxRequest current = arrivingFrom("203.0.113.9");
        IamEnforcementFilter filter = newFilter(current);

        IamEnforcementFilter.OperationRecheck recheck = filter.operationRecheck();
        when(current.getCurrent()).thenReturn(null);
        Optional<String> refusal = recheck.action("dynamodb:BulkPutItems", TABLE_ARN);

        assertTrue(refusal.orElseThrow().startsWith("User: " + sessionArn + " is not authorized to perform: "
                + "dynamodb:BulkPutItems on resource: " + TABLE_ARN), refusal.toString());
        ArgumentCaptor<Map<String, List<String>>> context = ArgumentCaptor.captor();
        verify(evaluator, atLeastOnce()).evaluateResolvedResourcePolicy(any(), any(), any(),
                eq("dynamodb:BulkPutItems"), eq(TABLE_ARN), context.capture());
        assertEquals(List.of("203.0.113.9"), context.getValue().get("aws:SourceIp"));
        assertEquals(List.of("false"), context.getValue().get("aws:ViaAWSService"));
    }

    /**
     * A request the operation makes to another service on what its resource holds is checked again as the start
     * checked it: on the customer managed key the table's record holds, with the keys the request carries.
     */
    @Test
    void aRecheckDecidesTheRequestOnWhatTheResourceHoldsAgain() {
        String sessionArn = callingAfterTheRequest();
        StoredResourceArns kms = tableUnderKey(true);
        when(conditionContextResolver.forwardedConditions(any(), eq(KEY_ARN), eq("us-east-1"), any(),
                eq("111122223333"), any()))
                .thenReturn(new HashMap<>(Map.of("kms:ViaService", List.of("dynamodb.us-east-1.amazonaws.com"))));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("kms:Decrypt"), eq(KEY_ARN), any()))
                .thenReturn(IamPolicyEvaluator.Decision.DENY);
        IamEnforcementFilter filter = newFilter();

        Optional<String> refusal = filter.operationRecheck().held(STARTED_HELD_USE, TABLE_ARN);

        assertTrue(refusal.orElseThrow().startsWith("User: " + sessionArn + " is not authorized to perform: "
                + "kms:Decrypt on resource: " + KEY_ARN), refusal.toString());
        verify(kms).findInAccount("key", List.of(KEY_ARN), "111122223333", "us-east-1");
        ArgumentCaptor<Map<String, List<String>>> context = ArgumentCaptor.captor();
        verify(evaluator, atLeastOnce()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("kms:Decrypt"),
                eq(KEY_ARN), context.capture());
        assertEquals(List.of("dynamodb.us-east-1.amazonaws.com"), context.getValue().get("kms:ViaService"));
    }

    /** A key KMS no longer acts on is refused in the words the request's own check refuses it with. */
    @Test
    void aRecheckRefusesAKeyItsServiceNoLongerActsOn() {
        callingAfterTheRequest();
        tableUnderKey(false);
        IamEnforcementFilter filter = newFilter();

        assertEquals(Optional.of("User is not authorized to perform: kms:Decrypt"),
                filter.operationRecheck().held(STARTED_HELD_USE, TABLE_ARN));
        verify(evaluator, never()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("kms:Decrypt"), any(), any());
    }

    /** A table whose key is one of another manager than its customer has nothing checked again on a key. */
    @Test
    void aRecheckChecksNothingOnATableUnderAKeyOfAnotherManager() {
        callingAfterTheRequest();
        StoredResourceArns kms = tableUnderKey(true);
        when(kms.recorded(KEY_ARN, "KeyManager")).thenReturn(Optional.of("AWS"));
        IamEnforcementFilter filter = newFilter();

        assertEquals(Optional.empty(), filter.operationRecheck().held(STARTED_HELD_USE, TABLE_ARN));
        verify(evaluator, never()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("kms:Decrypt"), any(), any());
    }

    /** A table whose record holds no key has nothing checked again on one, and KMS is not asked for any. */
    @Test
    void aRecheckChecksNothingOnATableHoldingNoKey() {
        callingAfterTheRequest();
        StoredResourceArns kms = tableUnderKey(true);
        when(arnBuilder.storedResourceArns("dynamodb").recordedValues(TABLE_ARN,
                List.of("SSEDescription.KMSMasterKeyArn"))).thenReturn(Map.of());
        IamEnforcementFilter filter = newFilter();

        assertEquals(Optional.empty(), filter.operationRecheck().held(STARTED_HELD_USE, TABLE_ARN));
        verify(kms, never()).findInAccount(any(), any(), any(), any());
        verify(evaluator, never()).evaluateResolvedResourcePolicy(any(), any(), any(), eq("kms:Decrypt"), any(), any());
    }

    @Test
    void aRecheckChecksNothingWithEnforcementOff() {
        when(iamConfig.enforcementEnabled()).thenReturn(false);

        assertSame(IamEnforcementFilter.OperationRecheck.UNCHECKED, newFilter().operationRecheck());
    }

    /** DynamoDB holding {@link #TABLE_ARN} under the customer managed key {@link #KEY_ARN}, KMS acting on it or not. */
    private StoredResourceArns tableUnderKey(boolean usable) {
        StoredResourceArns dynamodb = mock(StoredResourceArns.class);
        when(dynamodb.recordedValues(TABLE_ARN, List.of("SSEDescription.KMSMasterKeyArn")))
                .thenReturn(Map.of("SSEDescription.KMSMasterKeyArn", List.of(KEY_ARN)));
        when(arnBuilder.storedResourceArns("dynamodb")).thenReturn(dynamodb);
        StoredResourceArns kms = mock(StoredResourceArns.class);
        when(kms.findInAccount("key", List.of(KEY_ARN), "111122223333", "us-east-1")).thenReturn(Optional.of(KEY_ARN));
        when(kms.recorded(KEY_ARN, "KeyManager")).thenReturn(Optional.of("CUSTOMER"));
        when(kms.usable(KEY_ARN)).thenReturn(usable);
        when(arnBuilder.storedResourceArns("kms")).thenReturn(kms);
        return kms;
    }

    /** The current request, arriving from {@code address}. */
    private static CurrentVertxRequest arrivingFrom(String address) {
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.remoteAddress()).thenReturn(SocketAddress.inetSocketAddress(4000, address));
        RoutingContext routing = mock(RoutingContext.class);
        when(routing.request()).thenReturn(request);
        CurrentVertxRequest current = mock(CurrentVertxRequest.class);
        when(current.getCurrent()).thenReturn(routing);
        return current;
    }

    /** The caller a check asked after the request acts as, by the session ARN IAM gives its key. */
    private String callingAfterTheRequest() {
        signedForExecuteApi("ASIAROLEB");
        requestContext.setAccessKeyId("ASIAROLEB");
        requestContext.setAccountId("111122223333");
        String sessionArn = "arn:aws:sts::111122223333:assumed-role/role-b/session";
        when(iamService.resolveCallerArns("ASIAROLEB"))
                .thenReturn(Optional.of(new CallerArns(sessionArn, "arn:aws:iam::111122223333:role/role-b")));
        return sessionArn;
    }

    /** KMS holding {@code alias/data} as {@link #KEY_ARN}, acting on it or not. */
    private StoredResourceArns heldKey(boolean usable) {
        StoredResourceArns kms = mock(StoredResourceArns.class);
        when(kms.findInAccount(eq("key"), eq(List.of("alias/data")), any(), any())).thenReturn(Optional.of(KEY_ARN));
        when(kms.usable(KEY_ARN)).thenReturn(usable);
        when(arnBuilder.storedResourceArns("kms")).thenReturn(kms);
        return kms;
    }

    @Test
    void aSignedCallerAPolicyRefusesIsReturnedAsTheCallerAndThePolicyTypeThatRefusedIt() {
        String auth = signedForExecuteApi("ASIAROLEB");
        String sessionArn = "arn:aws:sts::111122223333:assumed-role/role-b/session";
        String roleArn = "arn:aws:iam::111122223333:role/role-b";
        when(iamService.resolveCallerArns("ASIAROLEB")).thenReturn(Optional.of(new CallerArns(sessionArn, roleArn)));
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("execute-api:Invoke"),
                eq(METHOD_ARN), any())).thenReturn(IamPolicyEvaluator.Decision.DENY);
        IamEnforcementFilter filter = filterWithPolicy(METHOD_POLICY, "111122223333");

        IamEnforcementFilter.CallerRefusal refusal =
                filter.signedCallerRefusal(auth, "execute-api:Invoke", METHOD_ARN, SOURCE_IP).orElseThrow();

        String reason = "because no identity-based policy allows the execute-api:Invoke action";
        assertEquals(sessionArn, refusal.callerArn());
        assertEquals(reason, refusal.reason());
        assertEquals("User: " + sessionArn + " is not authorized to perform: execute-api:Invoke on resource: \""
                + METHOD_ARN + "\" " + reason, refusal.message());
        // Catches: the throwing form worded or coded differently once it reads the returned refusal
        AwsException thrown = assertThrows(AwsException.class,
                () -> filter.authorizeSignedCaller(auth, "execute-api:Invoke", METHOD_ARN, SOURCE_IP));
        assertEquals("AccessDenied", thrown.getErrorCode());
        assertEquals(403, thrown.getHttpStatus());
        assertEquals(refusal.message(), thrown.getMessage());
        ArgumentCaptor<Map<String, List<String>>> context = ArgumentCaptor.captor();
        verify(evaluator, times(2)).evaluateResolvedResourcePolicy(any(), any(),
                eq(ResourceAccountRelationship.SAME_ACCOUNT), any(), any(), context.capture());
        assertEquals(List.of("203.0.113.9"), context.getValue().get("aws:SourceIp"));
        // The message names the session, and a policy's aws:PrincipalArn is the role it assumed
        assertEquals(List.of(roleArn), context.getValue().get("aws:PrincipalArn"));
        assertFalse(context.getValue().containsKey("aws:SecureTransport"));
    }

    @Test
    void anOperationAwsDoesNotModelIsCheckedAsTheActionAndWithTheKeysTheTableGivesIt() {
        String arn = "arn:aws:airflow:us-east-1:111122223333:environment/env";
        String auth = signedForExecuteApi("ASIAROLEC").replace("/execute-api/", "/airflow/");
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("airflow:AccessAirflowResource"),
                eq(arn), any())).thenReturn(IamPolicyEvaluator.Decision.ALLOW);

        assertTrue(filterWithPolicy(METHOD_POLICY, "111122223333").signedCallerOperationRefusal(auth,
                "airflow:CheckAuthorization", arn, Map.of("ResourceType", List.of("asset_alias"),
                        "ResourceAction", List.of("GET"), "TeamNames", List.of("data", "ops"))).isEmpty());

        ArgumentCaptor<Map<String, List<String>>> context = ArgumentCaptor.captor();
        verify(evaluator).evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), context.capture());
        assertEquals(List.of("AssetAlias"), context.getValue().get("airflow:ResourceType"));
        assertEquals(List.of("GET"), context.getValue().get("airflow:ResourceAction"));
        assertEquals(List.of("data", "ops"), context.getValue().get("airflow:TeamNames"));
        // What the request leaves out is absent, so a policy naming a DAG does not match the DAG list.
        assertFalse(context.getValue().containsKey("airflow:ResourceId"));
    }

    @Test
    void aSignedCallerThePoliciesAllowHasNoRefusal() {
        String auth = signedForExecuteApi("ASIAROLEA");
        when(evaluator.evaluateResolvedResourcePolicy(any(), any(), any(), eq("execute-api:Invoke"),
                eq(METHOD_ARN), any())).thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        IamEnforcementFilter filter = filterWithPolicy(METHOD_POLICY, "111122223333");

        assertTrue(filter.signedCallerRefusal(auth, "execute-api:Invoke", METHOD_ARN, SOURCE_IP).isEmpty());
        filter.authorizeSignedCaller(auth, "execute-api:Invoke", METHOD_ARN, SOURCE_IP);
        verify(evaluator, times(2)).evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any());
    }

    @Test
    void aSignedCallerWhoseCredentialCannotBeCheckedIsThrownNotReturned() {
        IamEnforcementFilter filter = filterWithPolicy(METHOD_POLICY, "111122223333");

        AwsException unsigned = assertThrows(AwsException.class,
                () -> filter.signedCallerRefusal(null, "execute-api:Invoke", METHOD_ARN, SOURCE_IP));
        assertEquals("MissingAuthenticationTokenException", unsigned.getErrorCode());

        String forAnotherService = signedForExecuteApi("ASIAROLEB").replace("/execute-api/", "/lambda/");
        AwsException wrongScope = assertThrows(AwsException.class,
                () -> filter.signedCallerRefusal(forAnotherService, "execute-api:Invoke", METHOD_ARN, SOURCE_IP));
        assertEquals("InvalidSignatureException", wrongScope.getErrorCode());
        verify(evaluator, never()).evaluateResolvedResourcePolicy(any(), any(), any(), any(), any(), any());
    }

    @Test
    void aSignedCallerHasNoRefusalWithEnforcementOff() {
        when(iamConfig.enforcementEnabled()).thenReturn(false);

        assertTrue(newFilter().signedCallerRefusal(null, "execute-api:Invoke", METHOD_ARN, SOURCE_IP).isEmpty());
    }

    /** A header signed for execute-api by a session key IAM knows, of account 111122223333, holding no policy. */
    private String signedForExecuteApi(String akid) {
        when(accountResolver.extractAccessKeyId(anyString())).thenReturn(akid);
        when(sessionAccountLookup.resolveAccountId(akid)).thenReturn(Optional.of("111122223333"));
        when(iamService.isKnownAccessKey(akid)).thenReturn(true);
        when(iamService.resolveCallerContext(eq(akid), any())).thenReturn(CallerContext.of(List.of()));
        return "AWS4-HMAC-SHA256 Credential=" + akid + "/20260629/us-east-1/execute-api/aws4_request, "
                + "SignedHeaders=host;x-amz-date, Signature=abc";
    }

    /** Builds a filter whose only resource-policy provider supplies the given policy and owner for every ARN. */
    private IamEnforcementFilter filterWithPolicy(String document, String ownerAccountId) {
        ResourcePolicyProvider provider = (scope, arn) ->
                List.of(new ResourcePolicyProvider.ResourcePolicy(document, ownerAccountId));
        @SuppressWarnings("unchecked")
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.isUnsatisfied()).thenReturn(false);
        when(providers.iterator()).thenAnswer(invocation -> List.of(provider).iterator());
        @SuppressWarnings("unchecked")
        Instance<ScpProvider> scpProvider = mock(Instance.class);
        when(scpProvider.isResolvable()).thenReturn(false);
        return new IamEnforcementFilter(
                config, accountResolver, iamService, evaluator, actionRegistry, arnBuilder,
                requestContext, conditionContextResolver,
                mock(CloudTrailService.class),
                mock(CurrentVertxRequest.class),
                catalog, scpProvider, sessionAccountLookup, providers);
    }

    /** Builds a filter whose only resource-policy provider reports the given bucket owner. */
    private IamEnforcementFilter filterWithBucketOwner(String ownerAccountId) {
        ResourcePolicyProvider provider = (scope, arn) ->
                List.of(new ResourcePolicyProvider.ResourcePolicy(null, ownerAccountId));
        @SuppressWarnings("unchecked")
        Instance<ResourcePolicyProvider> providers =
                mock(Instance.class);
        when(providers.isUnsatisfied()).thenReturn(false);
        when(providers.iterator()).thenAnswer(invocation -> List.of(provider).iterator());
        @SuppressWarnings("unchecked")
        Instance<ScpProvider> scpProvider =
                mock(Instance.class);
        when(scpProvider.isResolvable()).thenReturn(false);
        return new IamEnforcementFilter(
                config, accountResolver, iamService, evaluator, actionRegistry, arnBuilder,
                requestContext, conditionContextResolver,
                mock(CloudTrailService.class),
                mock(CurrentVertxRequest.class),
                catalog, scpProvider, sessionAccountLookup, providers);
    }

    /** The record of a stubbed decision: a refusal is the identity policies' missing allow, as most are. */
    private static DecisionRecord recordOf(IamPolicyEvaluator.Decision decision) {
        return decision == IamPolicyEvaluator.Decision.DENY
                ? new DecisionRecord(Outcome.IMPLICIT_DENY, PolicyLayer.IDENTITY, null,
                        new Refusal(Outcome.IMPLICIT_DENY, PolicyLayer.IDENTITY, null))
                : new DecisionRecord(Outcome.ALLOW, PolicyLayer.IDENTITY, null);
    }

    /**
     * A completion's If-Match read, checked as s3:GetObject, is offered none of the encryption its upload recorded,
     * which the request condition key table gives the completion for s3:PutObject only; the completion's own check
     * keeps it, and a PutObject's encryption, sent in its own headers, is kept for its read as well.
     */
    @Test
    void aPreconditionReadIsOfferedNoneOfWhatTheUploadRecordedForTheActionAlone() {
        Map<String, List<String>> completion = Map.of(
                "s3:x-amz-server-side-encryption", List.of("aws:kms"),
                "s3:x-amz-server-side-encryption-aws-kms-key-id", List.of("arn:aws:kms:us-east-1:000000000000:key/k"),
                "s3:if-match", List.of("\"etag\""));
        assertEquals(List.of(Map.of("s3:if-match", List.of("\"etag\""))), IamEnforcementFilter.withoutUploadKeys(
                List.of(completion), "s3:CompleteMultipartUpload", "s3:PutObject", "s3:GetObject"));
        assertEquals(List.of(completion), IamEnforcementFilter.withoutUploadKeys(
                List.of(completion), "s3:CompleteMultipartUpload", "s3:PutObject", "s3:PutObject"));
        assertEquals(List.of(completion), IamEnforcementFilter.withoutUploadKeys(
                List.of(completion), "s3:PutObject", "s3:PutObject", "s3:GetObject"));
    }
}
