package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsProtocolClaimFilter;
import io.floci.aws.core.common.ProtocolClaim;
import io.floci.aws.core.common.SignedServiceRoute;
import io.floci.aws.core.common.WireProtocol;
import io.floci.aws.testing.ParallelLocks;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.resteasy.reactive.server.core.ResteasyReactiveRequestContext;
import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveContainerRequestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link IamActionRegistry}, focused on the protocol-aware
 * {@code Action} extraction. The HTTP filter path is covered by SDK
 * compatibility tests; these tests pin the resolver behavior directly.
 */
@ResourceLock(ParallelLocks.PORTS)
class IamActionRegistryTest {

    private final IamActionRegistry registry = new IamActionRegistry();

    @Test
    void aPathRoutesToTheOneOperationWhoseRouteTakesItByAnyMethodWithItsLabels() {
        String function = "arn:aws:lambda:us-east-1:000000000000:function:orders";
        assertEquals(Optional.of(new IamActionRegistry.RoutedPath("Invoke", Map.of("FunctionName", function))),
                IamActionRegistry.pathOperation("lambda", "/2015-03-31/functions/" + function + "/invocations"));
        assertEquals("InvokeWithResponseStream", IamActionRegistry.pathOperation("lambda",
                "/2021-11-15/functions/" + function + "/response-streaming-invocations").orElseThrow().operation());
        assertTrue(IamActionRegistry.pathOperation("lambda", "/2015-03-31/functions/orders/nowhere").isEmpty());
        // GetFunction and DeleteFunction take the path by GET and DELETE: routes of several operations route nothing.
        assertTrue(IamActionRegistry.pathOperation("lambda", "/2015-03-31/functions/" + function).isEmpty());
    }

    @Test
    void aModelHasTheOperationsTheRouteTableRoutesForIt() {
        assertTrue(IamActionRegistry.modelHasOperation("apigateway", "apigateway:ImportRestApi"));
        assertTrue(IamActionRegistry.modelHasOperation("apigatewayv2", "apigateway:ImportApi"));
        assertFalse(IamActionRegistry.modelHasOperation("apigateway", "apigateway:ImportApi"));
        assertFalse(IamActionRegistry.modelHasOperation("apigatewayv2", "apigateway:ImportRestApi"));
        assertFalse(IamActionRegistry.modelHasOperation("apigatewayv2", "execute-api:ImportApi"));
        assertFalse(IamActionRegistry.modelHasOperation("apigateway", "ImportRestApi"));
    }

    /**
     * A REST request is checked as the operation whose vendored route it matches, as that operation's
     * action, when Floci checks it on the resources AWS does: built by hand for its namespace ({@code Invoke} as
     * {@code lambda:InvokeFunction}), read by the vendored request resources ({@code DescribeRepositories}, and
     * {@code DescribeDomain} and {@code GetAnalyzer} from their paths), or none, AWS authorizing its action on no
     * resource type ({@code ListDomainNames}). One AWS checks on a resource Floci does not read stays unmapped
     * ({@code GetThingShadow}, which IoT Data signs as {@code iotdata}), as does a request matching no route.
     */
    @Test
    void aRouteIsCheckedAsItsOperationWhenFlociChecksItAsAwsDoes() throws IOException {
        IamRestRoutes routes = IamRestRoutes.parse(new ByteArrayInputStream("""
                {"models": {
                   "opensearch": {"credentialScope": "es", "operations": {
                     "ListDomainNames": {"method": "GET", "requestUri": "/unmapped/domain"},
                     "DescribeDomain": {"method": "GET", "requestUri": "/unmapped/domain/{DomainName}"}
                   }},
                   "accessanalyzer": {"credentialScope": "access-analyzer", "operations": {
                     "GetAnalyzer": {"method": "GET", "requestUri": "/unmapped/analyzer/{analyzerName}"}
                   }},
                   "iot-data": {"credentialScope": "iotdata", "operations": {
                     "GetThingShadow": {"method": "GET", "requestUri": "/unmapped/things/{thingName}/shadow"}
                   }},
                   "ecr": {"credentialScope": "ecr", "operations": {
                     "DescribeRepositories": {"method": "GET", "requestUri": "/unmapped/repositories"}
                   }},
                   "lambda": {"credentialScope": "lambda", "operations": {
                     "Invoke": {"method": "POST", "requestUri": "/unmapped/{FunctionName}/invocations"}
                   }}
                 }}""".getBytes(StandardCharsets.UTF_8)));
        IamActionRegistry routed = new IamActionRegistry(routes);
        MultivaluedMap<String, String> none = new MultivaluedHashMap<>();
        assertEquals("es:ListDomainNames", routed.resolveRoute("es", mockCtx("GET", "/unmapped/domain", none, null, "")));
        assertEquals("es:DescribeDomain", routed.resolveRoute("es", mockCtx("GET", "/unmapped/domain/logs", none, null, "")));
        assertEquals("access-analyzer:GetAnalyzer", routed.resolveRoute("access-analyzer",
                mockCtx("GET", "/unmapped/analyzer/a", none, null, "")));
        assertNull(routed.resolveRoute("iotdata", mockCtx("GET", "/unmapped/things/t/shadow", none, null, "")));
        assertNull(routed.resolveRoute("es", mockCtx("GET", "/other/domain", none, null, "")));
        assertNull(routed.resolveRoute("other", mockCtx("GET", "/unmapped/domain", none, null, "")));
        assertEquals("lambda:InvokeFunction", routed.resolveRoute("lambda",
                mockCtx("POST", "/unmapped/fn/invocations", none, null, "")));
        assertEquals("ecr:DescribeRepositories", routed.resolveRoute("ecr",
                mockCtx("GET", "/unmapped/repositories", none, null, "")));
    }

    /**
     * With the vendored routes, OpenSearch's and Access Analyzer's requests whose actions act on no resource type
     * are checked as their operations, the OpenSearch VPC endpoint operations among them, in both API versions.
     */
    @ParameterizedTest
    @CsvSource({"es,GET,/2021-01-01/domain,es:ListDomainNames",
            "es,GET,/2015-01-01/domain,es:ListDomainNames",
            "es,GET,/2021-01-01/opensearch/versions,es:ListVersions",
            "es,POST,/2021-01-01/opensearch/vpcEndpoints,es:CreateVpcEndpoint",
            "es,GET,/2021-01-01/opensearch/vpcEndpoints,es:ListVpcEndpoints",
            "es,POST,/2021-01-01/opensearch/vpcEndpoints/describe,es:DescribeVpcEndpoints",
            "es,POST,/2021-01-01/opensearch/vpcEndpoints/update,es:UpdateVpcEndpoint",
            "es,DELETE,/2021-01-01/opensearch/vpcEndpoints/aos-123,es:DeleteVpcEndpoint",
            "es,GET,/2021-01-01/opensearch/domain/logs/vpcEndpoints,es:ListVpcEndpointsForDomain",
            "es,GET,/2015-01-01/es/vpcEndpoints,es:ListVpcEndpoints",
            "access-analyzer,GET,/analyzer,access-analyzer:ListAnalyzers",
            "access-analyzer,POST,/policy/validation,access-analyzer:ValidatePolicy"})
    void aVendoredRouteOfNoResourceTypeIsCheckedAsItsOperation(String scope, String method, String path,
                                                                 String action) {
        assertEquals(action, registry.resolveRoute(scope, mockCtx(method, path, new MultivaluedHashMap<>(), null, "")));
    }

    /**
     * API Gateway's management routes, v1 and v2, are checked as the Service Reference gives their operations: the
     * action their HTTP method names, {@code TagResource} a PUT in v1 and a POST in v2 and the shared tags
     * controller's bare POST, with an ARN sent encoded or not; and the operations AWS authorizes by an action of
     * their own name as that action, Floci serving none of them. A path no route of either model has, such as a
     * deployed API's execute path, is no management call.
     */
    @ParameterizedTest
    @CsvSource({"GET,/restapis,apigateway:GET",
            "PATCH,/restapis/abc,apigateway:PATCH",
            "DELETE,/v2/apis/abc/stages/prod,apigateway:DELETE",
            "GET,/v2/apis/abc/stages/prod,apigateway:GET",
            "PUT,/tags/arn%3Aaws%3Aapigateway%3Aus-east-1%3A%3A%2Frestapis%2Fabc,apigateway:PUT",
            "PUT,/tags/arn:aws:apigateway:us-east-1::/restapis/abc,apigateway:PUT",
            "DELETE,/tags/arn:aws:apigateway:us-east-1::/restapis/abc,apigateway:DELETE",
            "POST,/tags,apigateway:POST",
            "POST,/v2/tags/arn%3Aaws%3Aapigateway%3Aus-east-1%3A%3A%2Fapis%2Fabc,apigateway:POST",
            "GET,/v2/tags/arn%3Aaws%3Aapigateway%3Aus-east-1%3A%3A%2Fapis%2Fabc,apigateway:GET",
            "POST,/rejectdomainnameaccessassociations,apigateway:RejectAccessAssociation",
            "PUT,/v2/domainnames/example.com/routingrules/r1,apigateway:UpdateRoutingRule",
            "POST,/v2/domainnames/example.com/routingrules,apigateway:CreateRoutingRule",
            "POST,/v2/portals,apigateway:CreatePortal",
            "PATCH,/v2/portals/p1,apigateway:UpdatePortal"})
    void anApiGatewayRouteIsCheckedAsTheServiceReferenceGivesItsOperation(String method, String path, String action) {
        assertEquals(action, apiGatewayAction(method, path));
    }

    @ParameterizedTest
    @CsvSource({"GET,/execute-api/abc/prod/pets", "POST,/restapis/abc/prod/_user_request_/pets"})
    void anApiGatewayPathNoModelRoutesIsNoManagementCall(String method, String path) {
        assertNull(apiGatewayAction(method, path));
    }

    private String apiGatewayAction(String method, String path) {
        return registry.resolveRoute("apigateway",
                mockCtx(method, path, new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}"));
    }

    @Test
    void anApiGatewayV2TagRouteTakesAnArnSentUnencodedOnTheValueTheRouterGaveIt() {
        // API Gateway v2's controller serves /v2/tags/{resourceArn: .+}, so an ARN may come with its slashes
        // unencoded: the model's route gives it one segment, and the request is that route on the value the router
        // gave the path parameter.
        String arn = "arn:aws:apigateway:us-east-1::/apis/abc";
        assertNull(apiGatewayAction("POST", "/v2/tags/" + arn));
        assertEquals("apigateway:POST", registry.resolveRoute("apigateway",
                routed(mockCtx("POST", "/v2/tags/" + arn, new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE,
                        "{}"), "resourceArn", arn)));
    }

    /** The context as the router dispatched it, giving the path parameters of the method serving it these values. */
    private static ContainerRequestContext routed(ContainerRequestContext ctx, String... namesAndValues) {
        MultivaluedMap<String, String> parameters = new MultivaluedHashMap<>();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            parameters.add(namesAndValues[i], namesAndValues[i + 1]);
        }
        when(ctx.getUriInfo().getPathParameters()).thenReturn(parameters);
        return ctx;
    }

    /**
     * Access Analyzer's analyzer routes are checked as their operations, the vendored request resources reading the
     * analyzer from the path or the body, and so are those of its archive rules, findings and access previews, which
     * Floci does not serve.
     */
    @ParameterizedTest
    @CsvSource({"PUT,/analyzer,access-analyzer:CreateAnalyzer",
            "GET,/analyzer/default,access-analyzer:GetAnalyzer",
            "DELETE,/analyzer/default,access-analyzer:DeleteAnalyzer",
            "PUT,/analyzer/default/archive-rule,access-analyzer:CreateArchiveRule",
            "GET,/analyzer/default/archive-rule/rule,access-analyzer:GetArchiveRule",
            "POST,/finding,access-analyzer:ListFindings",
            "GET,/access-preview/preview,access-analyzer:GetAccessPreview"})
    void anAccessAnalyzerAnalyzerRouteIsCheckedAsItsOperation(String method, String path, String action) {
        assertEquals(action, registry.resolveRoute("access-analyzer",
                mockCtx(method, path, new MultivaluedHashMap<>(), null, "")));
    }

    /**
     * OpenSearch's domain routes, in both API versions, are checked as their operations, the vendored request
     * resources reading the domain from the path, the body or the query, and the labels the routed path gives the
     * route are the ones the request resources read.
     */
    @ParameterizedTest
    @CsvSource({"GET,/2021-01-01/opensearch/domain/logs,es:DescribeDomain",
            "POST,/2021-01-01/opensearch/domain,es:CreateDomain",
            "DELETE,/2021-01-01/opensearch/domain/logs,es:DeleteDomain",
            "GET,/2021-01-01/opensearch/domain/logs/config,es:DescribeDomainConfig",
            "GET,/2015-01-01/es/domain/logs,es:DescribeElasticsearchDomain",
            "POST,/2015-01-01/es/domain/logs/config,es:UpdateElasticsearchDomainConfig"})
    void anOpenSearchDomainRouteIsCheckedAsItsOperation(String method, String path, String action) {
        assertEquals(action, registry.resolveRoute("es", mockCtx(method, path, new MultivaluedHashMap<>(), null, "")));
    }

    @Test
    void aRequestIsOnAPathOfAServicesModelOnlyAsTheModelGivesIt() {
        MultivaluedMap<String, String> none = new MultivaluedHashMap<>();
        String encoded = "/tags/arn%3Aaws%3Ascheduler%3Aus-east-1%3A000000000000%3Aschedule-group%2Freports";
        // Scheduler's /tags/{ResourceArn} takes the ARN as one segment, encoded as an SDK sends it, whatever method
        // a request sends there.
        assertTrue(IamActionRegistry.modelRoutes("scheduler", mockCtx("POST", encoded, none, null, "").getUriInfo()));
        assertTrue(IamActionRegistry.modelRoutes("scheduler", mockCtx("PUT", encoded, none, null, "").getUriInfo()));
        assertFalse(IamActionRegistry.modelRoutes("scheduler",
                mockCtx("POST", "/tags/arn:aws:scheduler:us-east-1:000000000000:schedule-group/reports", none, null, "")
                        .getUriInfo()));
        assertFalse(IamActionRegistry.modelRoutes("scheduler", mockCtx("POST", "/tags", none, null, "").getUriInfo()));
        // Control Tower's generated routes give the bare path the shared tags controller also serves it on.
        assertTrue(IamActionRegistry.modelRoutes("controltower",
                mockCtx("POST", "/tags", none, null, "").getUriInfo()));
        // A scope whose routes are not vendored is not one the model can answer for.
        assertTrue(IamActionRegistry.modelRoutes("sqs", mockCtx("POST", "/tags", none, null, "").getUriInfo()));
    }

    @Test
    void theLabelsOfTheVendoredRouteARequestMatchesAreItsPathsValuesDecoded() {
        MultivaluedMap<String, String> none = new MultivaluedHashMap<>();
        assertEquals(Map.of("DomainName", "logs"),
                IamActionRegistry.pathLabels("es", mockCtx("GET", "/2021-01-01/opensearch/domain/logs", none, null, "")));
        assertEquals(Map.of("DomainName", "logs", "IndexName", "a b"), IamActionRegistry.pathLabels("es",
                mockCtx("GET", "/2021-01-01/opensearch/domain/logs/index/a%20b", none, null, "")));
        assertEquals(Map.of(), IamActionRegistry.pathLabels("es", mockCtx("GET", "/nothing", none, null, "")));
        assertEquals(Map.of(), IamActionRegistry.pathLabels("sqs", mockCtx("GET", "/queue", none, null, "")));
    }

    @ParameterizedTest
    @CsvSource({"/policy/validation", "/%70olicy/validation", "/policy/%76alidation",
            "/policy;ignored=yes/validation", "/policy/validation;ignored=yes",
            "/%70olicy;ignored=yes/%76alidation;ignored=yes/", "/policy/%2e/validation",
            "/x/%2e%2e/policy/validation", "//policy//validation"})
    void validatePolicyResolvesThroughTheRouteTable(String path) {
        ContainerRequestContext sent = mockCtx("POST", path,
                new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}");
        UriInfo uriInfo = sent.getUriInfo();
        ResteasyReactiveContainerRequestContext ctx = Mockito.mock(ResteasyReactiveContainerRequestContext.class);
        ResteasyReactiveRequestContext routed = Mockito.mock(ResteasyReactiveRequestContext.class);
        when(ctx.getMethod()).thenReturn("POST");
        when(ctx.getUriInfo()).thenReturn(uriInfo);
        when(ctx.getServerRequestContext()).thenReturn(routed);
        when(routed.getPathWithoutPrefix()).thenReturn("/policy/validation");
        assertEquals("access-analyzer:ValidatePolicy", registry.resolveRoute("access-analyzer", ctx));
    }

    @ParameterizedTest
    @CsvSource({"/policy%2Fvalidation", "/policy%253Bignored/validation", "/policy/validation/extra"})
    void policyRouteDoesNotTurnEncodedDelimitersIntoStructure(String path) {
        ContainerRequestContext ctx = mockCtx("POST", path,
                new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}");
        assertNull(registry.resolveRoute("access-analyzer", ctx));
    }

    /** Route 53's delegation set calls resolve from their vendored routes, an id given with its type's path too. */
    @ParameterizedTest
    @CsvSource({"POST,/2013-04-01/delegationset,CreateReusableDelegationSet",
            "GET,/2013-04-01/delegationset,ListReusableDelegationSets",
            "GET,/2013-04-01/delegationset/N1,GetReusableDelegationSet",
            "GET,/2013-04-01/delegationset/%2Fdelegationset%2FN1,GetReusableDelegationSet",
            "DELETE,/2013-04-01/delegationset/N1,DeleteReusableDelegationSet"})
    void delegationSetRoutesResolveTheirOwnActions(String method, String path, String operation) {
        assertEquals("route53:" + operation, registry.resolveRoute("route53",
                mockCtx(method, path, new MultivaluedHashMap<>(), MediaType.APPLICATION_XML_TYPE, "")));
    }

    @ParameterizedTest
    @CsvSource({"PUT,PutProvisionedConcurrencyConfig", "GET,GetProvisionedConcurrencyConfig",
            "DELETE,DeleteProvisionedConcurrencyConfig"})
    void provisionedConcurrencyRoutesResolveTheirActions(String method, String operation) {
        ContainerRequestContext ctx = mockCtx(method, "/2019-09-30/functions/example/provisioned-concurrency",
                new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}");
        assertEquals("lambda:" + operation, registry.resolveRoute("lambda", ctx));
    }

    @ParameterizedTest
    @CsvSource({"ALL,ListProvisionedConcurrencyConfigs", "all,GetProvisionedConcurrencyConfig",
            "OTHER,GetProvisionedConcurrencyConfig"})
    void provisionedConcurrencyListMarkerSelectsItsOwnAction(String marker, String operation) {
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("List", marker);
        query.add("Qualifier", "live");
        ContainerRequestContext ctx = mockCtx("GET", "/2019-09-30/functions/example/provisioned-concurrency",
                query, null, "");
        assertEquals("lambda:" + operation, registry.resolveRoute("lambda", ctx));
    }

    @ParameterizedTest
    @CsvSource({"groups,CreateGroup", "groups-list,ListGroups", "get-group,GetGroup",
            "get-group-query,GetGroupQuery", "delete-group,DeleteGroup",
            "group-resources,GroupResources", "list-group-resources,ListGroupResources"})
    void resourceGroupsManagementRoutesResolveTheirOwnActions(String path, String operation) {
        // ResourceGroupsRouteFilter moves the requests under /_rg, and IAM matches them on the model's own path.
        ContainerRequestContext ctx = movedToResourceGroups(mockCtx("POST", "/_rg/" + path,
                new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}"));
        assertEquals("resource-groups:" + operation, registry.resolveRoute("resource-groups", ctx));
        assertNull(registry.resolveRoute("resource-groups", movedToResourceGroups(mockCtx("GET", "/_rg/" + path,
                new MultivaluedHashMap<>(), null, ""))));
        assertNull(registry.resolveRoute("resource-groups", movedToResourceGroups(mockCtx("POST",
                "/_rg/" + path + "/extra", new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}"))));
    }

    private static ContainerRequestContext movedToResourceGroups(ContainerRequestContext ctx) {
        when(ctx.getProperty(SignedServiceRoute.INTERNAL_PREFIX_PROPERTY)).thenReturn("/_rg");
        return ctx;
    }

    @ParameterizedTest
    @CsvSource({"POST,/2021-01-01/opensearch/vpcEndpoints,CreateVpcEndpoint",
            "GET,/2021-01-01/opensearch/vpcEndpoints,ListVpcEndpoints",
            "POST,/2021-01-01/opensearch/vpcEndpoints/describe,DescribeVpcEndpoints",
            "POST,/2021-01-01/opensearch/vpcEndpoints/update,UpdateVpcEndpoint",
            "DELETE,/2021-01-01/opensearch/vpcEndpoints/aos-0123456789ab,DeleteVpcEndpoint",
            "GET,/2021-01-01/opensearch/domain/orders/vpcEndpoints,ListVpcEndpointsForDomain"})
    void openSearchVpcEndpointRoutesResolveTheirOwnActions(String method, String path, String operation) {
        ContainerRequestContext ctx = mockCtx(method, path,
                new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}");
        assertEquals("es:" + operation, registry.resolveRoute("es", ctx));
    }

    @Test
    void inspector2DisableRouteResolvesItsAction() {
        ContainerRequestContext ctx = mockCtx("POST", "/disable",
                new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}");

        assertEquals("inspector2:Disable", registry.resolveRoute("inspector2", ctx));
        assertNull(registry.resolveRoute("inspector2", mockCtx("GET", "/disable",
                new MultivaluedHashMap<>(), null, "")));
    }

    @Test
    void cloudWatchGetUsesQueryActionAndOperationPrecedence() {
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("Action", "GetMetricStatistics");
        query.add("Operation", "ListMetrics");
        query.add("Version", "2010-08-01");
        ContainerRequestContext ctx = mockCtx("GET", "/", query, null, "");
        when(ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(new ProtocolClaim(WireProtocol.AWS_QUERY, null, "GetMetricStatistics", null));
        assertEquals("monitoring:GetMetricStatistics", registry.resolve("monitoring", ctx));
        assertEquals("GetMetricStatistics", registry.queryAction(ctx));
        assertEquals("2010-08-01", registry.queryVersion(ctx));
        query.remove("Action");
        assertEquals("monitoring:ListMetrics", registry.resolve("monitoring", ctx));
    }

    @Test
    void getRequiresTheQueryClaimRatherThanQueryParametersAlone() {
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("Action", "ListMetrics");
        ContainerRequestContext ctx = mockCtx("GET", "/", query, null, "");
        assertEquals(false, IamActionRegistry.isQueryRequest(ctx));
        when(ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY)).thenReturn(new ProtocolClaim(WireProtocol.REST, null, null, null));
        assertEquals(false, IamActionRegistry.isQueryRequest(ctx));
    }

    @Test
    void resolvesActionFromFormEncodedBody() {
        // AWS SDKs send Query-protocol calls as POST with
        // application/x-www-form-urlencoded body — Action=ListUsers&Version=...
        ContainerRequestContext ctx = mockCtx(
                "POST", "/",
                new MultivaluedHashMap<>(),
                MediaType.APPLICATION_FORM_URLENCODED_TYPE,
                "Action=ListUsers&Version=2010-05-08&UserName=alice");
        assertEquals("iam:ListUsers", registry.resolve("iam", ctx));
    }

    @Test
    void resolvesOperationFromFormEncodedBody() {
        ContainerRequestContext ctx = mockCtx(
                "POST", "/",
                new MultivaluedHashMap<>(),
                MediaType.APPLICATION_FORM_URLENCODED_TYPE,
                "Operation=CreateUser&Version=2010-05-08&UserName=alice");
        assertEquals("CreateUser", registry.queryAction(ctx));
    }

    @Test
    void actionTakesPrecedenceOverOperation() {
        ContainerRequestContext ctx = mockCtx(
                "POST", "/",
                new MultivaluedHashMap<>(),
                MediaType.APPLICATION_FORM_URLENCODED_TYPE,
                "Action=ListUsers&Operation=CreateUser");
        assertEquals("ListUsers", registry.queryAction(ctx));
    }

    @Test
    void restActionIgnoresOperationFromFormBody() {
        ContainerRequestContext ctx = mockCtx(
                "PUT", "/bucket/key",
                new MultivaluedHashMap<>(),
                MediaType.APPLICATION_FORM_URLENCODED_TYPE,
                "Operation=ListBucket");
        assertEquals("s3:PutObject", registry.resolve("s3", ctx));
    }

    @Test
    void restActionIgnoresActionFromUrl() {
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("Action", "ListBucket");
        ContainerRequestContext ctx = mockCtx(
                "PUT", "/bucket/key", query, null, "");
        assertEquals("s3:PutObject", registry.resolve("s3", ctx));
    }

    @Test
    void restActionIgnoresActionFromFormBody() {
        ContainerRequestContext ctx = mockCtx(
                "PUT", "/bucket/key", new MultivaluedHashMap<>(),
                MediaType.APPLICATION_FORM_URLENCODED_TYPE, "Action=ListBucket");
        assertEquals("s3:PutObject", registry.resolve("s3", ctx));
    }

    @Test
    void resolvesUrlEncodedActionValueFromFormBody() {
        ContainerRequestContext ctx = mockCtx(
                "POST", "/",
                new MultivaluedHashMap<>(),
                MediaType.APPLICATION_FORM_URLENCODED_TYPE,
                "Action=Get%2BCallerIdentity");
        assertEquals("sts:Get+CallerIdentity", registry.resolve("sts", ctx));
    }

    @Test
    void formBodyActionTakesPrecedenceOverUrlQueryAction() {
        // The controller dispatches the form body, even when the URL names another action.
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("Action", "ListUsers");
        ContainerRequestContext ctx = mockCtx(
                "POST", "/",
                query,
                MediaType.APPLICATION_FORM_URLENCODED_TYPE,
                "Action=DeleteUser");
        assertEquals("iam:DeleteUser", registry.resolve("iam", ctx));
    }

    @Test
    void urlQueryActionDoesNotAuthorizeAnAbsentFormAction() {
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("Action", "ListUsers");
        ContainerRequestContext ctx = mockCtx(
                "POST", "/", query, MediaType.APPLICATION_FORM_URLENCODED_TYPE,
                "Version=2010-05-08");
        assertNull(registry.queryAction(ctx));
    }

    @Test
    void formBodyIsRestoredForDownstreamConsumers() throws Exception {
        String body = "Action=ListUsers&Version=2010-05-08";
        AtomicReference<InputStream> streamRef = new AtomicReference<>(
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        ContainerRequestContext ctx = mockCtxWithStream(
                "POST", "/",
                new MultivaluedHashMap<>(),
                MediaType.APPLICATION_FORM_URLENCODED_TYPE,
                streamRef);

        registry.resolve("iam", ctx);

        // Downstream resource method must still see the full form body.
        byte[] remaining = streamRef.get().readAllBytes();
        assertEquals(body, new String(remaining, StandardCharsets.UTF_8));
    }

    @Test
    void resolvesJson11ActionFromXAmzTarget() {
        ContainerRequestContext ctx = Mockito.mock(ContainerRequestContext.class);
        UriInfo uriInfo = Mockito.mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uriInfo.getPath()).thenReturn("/");
        when(ctx.getUriInfo()).thenReturn(uriInfo);
        when(ctx.getMediaType()).thenReturn(MediaType.valueOf("application/x-amz-json-1.0"));
        when(ctx.getMethod()).thenReturn("POST");
        when(ctx.getHeaderString("X-Amz-Target")).thenReturn("DynamoDB_20120810.PutItem");
        assertEquals("dynamodb:PutItem", registry.resolve("dynamodb", ctx));
    }

    @Test
    void resolvesRdsDataRestJsonRoutes() {
        assertEquals("rds-data:ExecuteStatement", registry.resolve("rds-data",
                mockCtx("POST", "/Execute", new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}")));
        assertEquals("rds-data:ExecuteSql", registry.resolve("rds-data",
                mockCtx("POST", "/ExecuteSql", new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}")));
        assertEquals("rds-data:BatchExecuteStatement", registry.resolve("rds-data",
                mockCtx("POST", "/BatchExecute", new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}")));
        assertEquals("rds-data:BeginTransaction", registry.resolve("rds-data",
                mockCtx("POST", "/BeginTransaction", new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}")));
        assertEquals("rds-data:CommitTransaction", registry.resolve("rds-data",
                mockCtx("POST", "/CommitTransaction", new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}")));
        assertEquals("rds-data:RollbackTransaction", registry.resolve("rds-data",
                mockCtx("POST", "/RollbackTransaction", new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}")));
    }

    /**
     * SES v2 is routed by its vendored model, every route checked as its operation's action by the route coverage
     * test: a route names its whole path, not one below it. {@code ListConfigurationSets} is
     * {@code POST /v2/email/list-configuration-sets} there, and the {@code GET /v2/email/configuration-sets} an SDK
     * built before the model moved it sends is its alternative, checked as the same action, as
     * {@code GET /v2/email/identities} is of {@code ListEmailIdentities}.
     */
    @Test
    void sesV2IsRoutedByItsModelsWholePaths() {
        assertEquals("ses:ListConfigurationSets", registry.resolve("ses",
                mockCtx("POST", "/v2/email/list-configuration-sets", new MultivaluedHashMap<>(),
                        MediaType.APPLICATION_JSON_TYPE, "{}")));
        assertEquals("ses:GetConfigurationSetEventDestinations", registry.resolve("ses",
                mockCtx("GET", "/v2/email/configuration-sets/my-set/event-destinations/", new MultivaluedHashMap<>(),
                        MediaType.APPLICATION_JSON_TYPE, "{}")));
        assertNull(registry.resolve("ses",
                mockCtx("GET", "/v2/email/configuration-sets/my-set/unknown", new MultivaluedHashMap<>(),
                        MediaType.APPLICATION_JSON_TYPE, "{}")));
        assertEquals("ses:ListConfigurationSets", registry.resolve("ses",
                mockCtx("GET", "/v2/email/configuration-sets", new MultivaluedHashMap<>(),
                        MediaType.APPLICATION_JSON_TYPE, "{}")));
        assertEquals("ses:ListEmailIdentities", registry.resolve("ses",
                mockCtx("GET", "/v2/email/identities", new MultivaluedHashMap<>(),
                        MediaType.APPLICATION_JSON_TYPE, "{}")));
    }

    @Test
    void aRestRouteIsNotRenamedByATargetHeader() {
        // The route decides a REST request's action; a caller-supplied target must not name another.
        ContainerRequestContext send = mockCtx("POST", "/v2/email/outbound-emails", new MultivaluedHashMap<>(),
                MediaType.APPLICATION_JSON_TYPE, "{}");
        when(send.getHeaderString("X-Amz-Target")).thenReturn("SES.GetAccount");
        assertEquals("ses:SendEmail", registry.resolveRoute("ses", send));

        ContainerRequestContext invoke = mockCtx("POST", "/2015-03-31/functions/f/invocations",
                new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}");
        when(invoke.getHeaderString("X-Amz-Target")).thenReturn("AWSLambda.GetFunction");
        assertEquals("lambda:InvokeFunction", registry.resolveRoute("lambda", invoke));
    }

    @Test
    void aRouteNamingAQueryParameterMatchesOnlyARequestCarryingItWithItsValue() {
        // GET /layers?find=LayerVersion is GetLayerVersionByArn, while GET /layers is ListLayers.
        MultivaluedHashMap<String, String> byArn = new MultivaluedHashMap<>();
        byArn.putSingle("find", "LayerVersion");
        assertEquals("lambda:GetLayerVersion", registry.resolveRoute("lambda",
                mockCtx("GET", "/2018-10-31/layers", byArn, MediaType.APPLICATION_JSON_TYPE, "{}")));
        MultivaluedHashMap<String, String> other = new MultivaluedHashMap<>();
        other.putSingle("find", "Layer");
        assertEquals("lambda:ListLayers", registry.resolveRoute("lambda",
                mockCtx("GET", "/2018-10-31/layers", other, MediaType.APPLICATION_JSON_TYPE, "{}")));
        assertEquals("lambda:ListLayers", lambdaAction("GET", "/2018-10-31/layers"));
    }

    @Test
    void aRestOperationRetainsItsModeledNameWhenItsAuthorizedActionDiffers() {
        MultivaluedHashMap<String, String> query = new MultivaluedHashMap<>();
        query.putSingle("find", "LayerVersion");
        ContainerRequestContext byArn = mockCtx("GET", "/2018-10-31/layers",
                query, MediaType.APPLICATION_JSON_TYPE, "{}");
        String action = registry.resolveRoute("lambda", byArn);
        assertEquals("lambda:GetLayerVersion", action);
        assertEquals("lambda:GetLayerVersionByArn", registry.operationForRoute("lambda", action, byArn));

        ContainerRequestContext named = mockCtx("GET", "/2018-10-31/layers/shared/versions/1",
                new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}");
        assertEquals("lambda:GetLayerVersion",
                registry.operationForRoute("lambda", registry.resolveRoute("lambda", named), named));
        assertEquals("lambda:ListLayers", registry.operationForRoute("lambda", "lambda:ListLayers", byArn));
        // Given no action, the route is the operation its vendored route names all the same.
        assertEquals("lambda:GetLayerVersionByArn", registry.operationForRoute("lambda", null, byArn));
    }

    @Test
    void schedulerPipesAndDsqlTaggingIsCheckedOnTheTagRouteTheirModelsGive() {
        // Each model gives /tags/{resourceArn} alone, from the generated routes; the bare /tags the shared
        // controller refuses for them maps no action.
        for (String scope : List.of("scheduler", "pipes", "dsql")) {
            String path = "/tags/arn:aws:" + scope + ":us-east-1:000000000000:x";
            String prefix = scope + ":";
            for (String[] route : new String[][] {{"GET", "ListTagsForResource"}, {"POST", "TagResource"},
                    {"DELETE", "UntagResource"}}) {
                assertEquals(prefix + route[1], registry.resolveRoute(scope,
                        mockCtx(route[0], path, new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}")), path);
                assertNull(registry.resolveRoute(scope,
                        mockCtx(route[0], "/tags", new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}")));
            }
        }
    }

    @Test
    void durableExecutionRoutesResolveToTheirActions() {
        String arn = "arn%3Aaws%3Alambda%3Aus-east-1%3A000000000000%3Afunction%3Af%3A%24LATEST"
                + "%2Fdurable-execution%2Fname%2Fid";
        String base = "/2025-12-01/durable-executions/" + arn;
        assertEquals("lambda:CheckpointDurableExecution", lambdaAction("POST", base + "/checkpoint"));
        assertEquals("lambda:GetDurableExecutionState", lambdaAction("GET", base + "/state"));
        assertEquals("lambda:GetDurableExecutionHistory", lambdaAction("GET", base + "/history"));
        assertEquals("lambda:StopDurableExecution", lambdaAction("POST", base + "/stop"));
        assertEquals("lambda:GetDurableExecution", lambdaAction("GET", base));
        assertEquals("lambda:ListDurableExecutionsByFunction",
                lambdaAction("GET", "/2025-12-01/functions/f/durable-executions"));
        String callback = "/2025-12-01/durable-execution-callbacks/QUJD%2BREVG%2FR0g%3D";
        assertEquals("lambda:SendDurableExecutionCallbackSuccess", lambdaAction("POST", callback + "/succeed"));
        assertEquals("lambda:SendDurableExecutionCallbackFailure", lambdaAction("POST", callback + "/fail"));
        assertEquals("lambda:SendDurableExecutionCallbackHeartbeat", lambdaAction("POST", callback + "/heartbeat"));
    }

    @Test
    void lambdaWebRoutesResolveToTheirActions() {
        String arn = "arn%3Aaws%3Alambda%3Aus-east-1%3A000000000000%3Aweb-function%2Fapp";
        assertEquals("lambda:CreateWebFunction", lambdaAction("PUT", "/2025-03-07/web-functions"));
        assertEquals("lambda:ListWebFunctions", lambdaAction("POST", "/2025-03-07/web-functions"));
        assertEquals("lambda:GetWebFunction", lambdaAction("GET", "/2025-03-07/web-functions/" + arn));
        assertEquals("lambda:DeleteWebFunction", lambdaAction("DELETE", "/2025-03-07/web-functions/app"));
        assertEquals("lambda:CreateWebFunctionRevision", lambdaAction("POST", "/2025-03-07/web-functions/app/revisions"));
        assertEquals("lambda:ListWebFunctionRevisions", lambdaAction("POST", "/2025-03-07/web-functions/app/list-revisions"));
        assertEquals("lambda:GetWebFunctionRevision", lambdaAction("GET", "/2025-03-07/web-functions/app/revisions/rev-aaaaa"));
        assertEquals("lambda:DeleteWebFunctionRevision",
                lambdaAction("DELETE", "/2025-03-07/web-functions/app/revisions/rev-aaaaa"));
        assertEquals("lambda:CreateWebFunctionEndpoint", lambdaAction("PUT", "/2025-03-07/web-functions/app/endpoints"));
        assertEquals("lambda:ListWebFunctionEndpoints", lambdaAction("POST", "/2025-03-07/web-functions/app/list-endpoints"));
        assertEquals("lambda:GetWebFunctionEndpoint", lambdaAction("GET", "/2025-03-07/web-functions/app/endpoints/dev"));
        assertEquals("lambda:UpdateWebFunctionEndpoint", lambdaAction("PATCH", "/2025-03-07/web-functions/app/endpoints/dev"));
        assertEquals("lambda:DeleteWebFunctionEndpoint", lambdaAction("DELETE", "/2025-03-07/web-functions/app/endpoints/dev"));
        assertEquals("lambda:GetWebAccountSettings", lambdaAction("GET", "/2025-03-07/web-account-settings"));
        assertEquals("lambda:ListTags", lambdaAction("GET", "/2025-03-07/tags/" + arn));
        assertEquals("lambda:TagResource", lambdaAction("POST", "/2025-03-07/tags/" + arn));
        assertEquals("lambda:UntagResource", lambdaAction("DELETE", "/2025-03-07/tags/" + arn));
        assertEquals("lambda:PutResourcePolicy", lambdaAction("PUT", "/2025-03-07/resource-policy/" + arn));
        assertEquals("lambda:GetResourcePolicy", lambdaAction("GET", "/2025-03-07/resource-policy/" + arn));
        assertEquals("lambda:DeleteResourcePolicy", lambdaAction("DELETE", "/2025-03-07/resource-policy/" + arn));
    }

    @Test
    void bedrockResourcePolicyRoutesResolveToTheirActions() {
        String arn = "arn%3Aaws%3Abedrock%3Aus-east-1%3A000000000000%3Aguardrail%2Fabc123def456";
        assertEquals("bedrock:PutResourcePolicy", bedrockAction("POST", "/resource-policy"));
        assertEquals("bedrock:GetResourcePolicy", bedrockAction("GET", "/resource-policy/" + arn));
        assertEquals("bedrock:DeleteResourcePolicy", bedrockAction("DELETE", "/resource-policy/" + arn));
        assertNull(bedrockAction("GET", "/resource-policy"));
        assertNull(bedrockAction("POST", "/resource-policy/" + arn));
    }

    private String bedrockAction(String method, String path) {
        return registry.resolveRoute("bedrock",
                mockCtx(method, path, new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}"));
    }

    private String lambdaAction(String method, String path) {
        return registry.resolveRoute("lambda",
                mockCtx(method, path, new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}"));
    }

    @Test
    void aLabelItsControllerTakesWithItsSlashesIsMatchedOnTheValueTheRouterGaveIt() {
        // A durable execution's ARN, a callback id and a Web Function's ARN hold slashes, which their controllers take
        // as they are sent where the model gives each label one segment: the request is the route whose labels span
        // them to the values the router gave the path parameters.
        String execution = "arn:aws:lambda:us-east-1:000000000000:function:f:$LATEST/durable-execution/name/id";
        String callback = "QUJD+REVG/R0g=";
        String web = "arn:aws:lambda:us-east-1:000000000000:web-function/app";
        String[][] routes = {
            {"GET", "/2025-12-01/durable-executions/" + execution, execution, "lambda:GetDurableExecution"},
            {"GET", "/2025-12-01/durable-executions/" + execution + "/state", execution,
                "lambda:GetDurableExecutionState"},
            {"POST", "/2025-12-01/durable-executions/" + execution + "/checkpoint", execution,
                "lambda:CheckpointDurableExecution"},
            {"POST", "/2025-12-01/durable-execution-callbacks/" + callback + "/succeed", callback,
                "lambda:SendDurableExecutionCallbackSuccess"},
            {"GET", "/2025-03-07/tags/" + web, web, "lambda:ListTags"},
            {"PUT", "/2025-03-07/resource-policy/" + web, web, "lambda:PutResourcePolicy"},
        };
        for (String[] route : routes) {
            ContainerRequestContext ctx = mockCtx(route[0], route[1], new MultivaluedHashMap<>(),
                    MediaType.APPLICATION_JSON_TYPE, "{}");
            assertNull(registry.resolveRoute("lambda", ctx), route[1]);
            MultivaluedMap<String, String> routed = new MultivaluedHashMap<>();
            routed.add("arn", route[2]);
            when(ctx.getUriInfo().getPathParameters()).thenReturn(routed);
            assertEquals(route[3], registry.resolveRoute("lambda", ctx), route[1]);
            // The request resources read the labels of that route.
            assertEquals(List.of(route[2]), List.copyOf(IamActionRegistry.pathLabels("lambda", ctx).values()),
                    route[1]);
            // A value the router gave that no route's labels take leaves the request matching none.
            routed.putSingle("arn", "other");
            assertNull(registry.resolveRoute("lambda", ctx), route[1]);
        }
    }

    @Test
    void anEncodedSlashStaysInsideItsPathParameter() {
        assertEquals("ses:GetSuppressedDestination", registry.resolveRoute("ses",
                mockCtx("GET", "/v2/email/suppression/addresses/a%2Fb@example.com", new MultivaluedHashMap<>(),
                        MediaType.APPLICATION_JSON_TYPE, "{}")));
        assertEquals("ses:DeleteSuppressedDestination", registry.resolveRoute("ses",
                mockCtx("DELETE", "/v2/email/suppression/addresses/a%2Fb@example.com", new MultivaluedHashMap<>(),
                        MediaType.APPLICATION_JSON_TYPE, "{}")));
    }

    @Test
    void aTrailingSlashIsCheckedAsTheRouteWithoutIt() {
        // The router matches /clusters/ as /clusters, so the route ending at its last segment covers it.
        // An S3 key may end in a slash, and one of slashes alone arrives as S3SlashOnlyKeyFilter rewrites it,
        // escaped.
        String[][] routes = {
            {"eks", "POST", "/clusters/", "eks:CreateCluster"},
            {"eks", "GET", "/clusters/c/node-groups/ng/", "eks:DescribeNodegroup"},
            {"scheduler", "GET", "/schedules/", "scheduler:ListSchedules"},
            {"pipes", "GET", "/v1/pipes/p/", "pipes:DescribePipe"},
            {"lambda", "GET", "/2015-03-31/functions/fn/", "lambda:GetFunction"},
            {"s3", "GET", "/bucket/", "s3:ListBucket"},
            {"s3", "GET", "/bucket/folder/", "s3:GetObject"},
            {"s3", "PUT", "/bucket/%2F", "s3:PutObject"},
            {"s3", "GET", "/bucket/%2F", "s3:GetObject"},
            {"s3", "DELETE", "/bucket/%2F", "s3:DeleteObject"},
        };
        for (String[] route : routes) {
            assertEquals(route[3], registry.resolveRoute(route[0], mockCtx(route[1], route[2],
                    new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}")), route[2]);
        }
    }

    @Test
    void anEksAccessEntryRouteTakesThePrincipalAsTheRestOfThePath() {
        // EKS's router reads the principal greedily ({principalArn: .+}), and each request is the route whose labels
        // span to the values it gave them, an entry's access policy routes winning over the entry's own as they do in
        // the router.
        String principal = "arn:aws:iam::000000000000:role/team/worker";
        String runner = "arn:aws:iam::000000000000:role/ci/access-policies/runner";
        // A principal whose IAM path holds the route's own access-entries segment is the router's whole value too.
        String nested = "arn:aws:iam::000000000000:role/team/access-entries/worker";
        String policy = "arn:aws:eks::aws:cluster-access-policy/Admin";
        String entry = "/clusters/c/access-entries/" + principal;
        String[][] routes = {
            {"GET", entry, "eks:DescribeAccessEntry", principal},
            {"DELETE", entry, "eks:DeleteAccessEntry", principal},
            {"GET", entry + "/access-policies", "eks:ListAssociatedAccessPolicies", principal},
            {"DELETE", entry + "/access-policies/" + policy, "eks:DisassociateAccessPolicy", principal, policy},
            {"POST", entry + "/access-policies", "eks:AssociateAccessPolicy", principal},
            {"DELETE", entry + "/access-policies/arn%3Aaws%3Aeks%3A%3Aaws%3Acluster-access-policy%2FAdmin",
                "eks:DisassociateAccessPolicy", principal, policy},
            {"GET", "/clusters/c/access-entries/" + runner, "eks:DescribeAccessEntry", runner},
            {"DELETE", "/clusters/c/access-entries/" + nested, "eks:DeleteAccessEntry", nested},
            {"GET", "/clusters/c/access-entries/" + nested + "/access-policies", "eks:ListAssociatedAccessPolicies",
                nested},
            {"POST", entry, "eks:UpdateAccessEntry", principal},
            {"GET", "/clusters/c/access-entries", "eks:ListAccessEntries"},
        };
        for (String[] route : routes) {
            List<String> values = new ArrayList<>(List.of("name", "c"));
            if (route.length > 3) {
                values.addAll(List.of("principalArn", route[3]));
            }
            if (route.length > 4) {
                values.addAll(List.of("policyArn", route[4]));
            }
            ContainerRequestContext ctx = routed(mockCtx(route[0], route[1], new MultivaluedHashMap<>(),
                    MediaType.APPLICATION_JSON_TYPE, "{}"), values.toArray(String[]::new));
            assertEquals(route[2], registry.resolveRoute("eks", ctx), route[1]);
            assertEquals("c", IamActionRegistry.pathLabels("eks", ctx).get("name"), route[1]);
        }
    }

    @Test
    void aRequestIsTheRouteWhoseLabelsTheRouterGaveTheirValues() {
        // A principal whose IAM path holds an access-policies segment is still an entry: EKS's router takes a DELETE
        // as a disassociate only when a cluster access policy ARN follows, so the route of the operation it
        // dispatched to is DeleteAccessEntry's, whose labels are the values it gave, though DisassociateAccessPolicy's
        // outranks it.
        String principal = "arn:aws:iam::000000000000:role/ci/access-policies/runner";
        ContainerRequestContext ctx = mockCtx("DELETE", "/clusters/c/access-entries/" + principal,
                new MultivaluedHashMap<>(), MediaType.APPLICATION_JSON_TYPE, "{}");
        // Undispatched, the principal's slashes leave it matching no route, each label taking one segment.
        assertNull(registry.resolveRoute("eks", ctx));
        MultivaluedMap<String, String> routed = new MultivaluedHashMap<>();
        routed.add("name", "c");
        routed.add("principalArn", principal);
        when(ctx.getUriInfo().getPathParameters()).thenReturn(routed);
        assertEquals("eks:DeleteAccessEntry", registry.resolveRoute("eks", ctx));
        assertEquals(Map.of("name", "c", "principalArn", principal), IamActionRegistry.pathLabels("eks", ctx));
        // Values no route's labels take leave the request matching none.
        routed.putSingle("principalArn", "arn:aws:iam::000000000000:role/other");
        assertNull(registry.resolveRoute("eks", ctx));
    }

    @Test
    void returnsNullForUnknownRestJsonRoute() {
        ContainerRequestContext ctx = mockCtx(
                "POST", "/some/unknown/path",
                new MultivaluedHashMap<>(),
                MediaType.APPLICATION_JSON_TYPE,
                "");
        assertNull(registry.resolve("kms", ctx));
    }

    @Test
    void s3AclOnTrailingSlashKeyIsObjectLevel() {
        // /bucket/folder/?acl — trailing slash is a valid key character, so this
        // must be s3:GetObjectAcl, not s3:GetBucketAcl.
        MultivaluedMap<String, String> acl = new MultivaluedHashMap<>();
        acl.add("acl", "");
        ContainerRequestContext ctx = mockCtx("GET", "/bucket/folder/", acl, null, "");
        assertEquals("s3:GetObjectAcl", registry.resolve("s3", ctx));
    }

    @Test
    void s3TaggingOnTrailingSlashKeyIsObjectLevel() {
        MultivaluedMap<String, String> tagging = new MultivaluedHashMap<>();
        tagging.add("tagging", "");
        ContainerRequestContext ctx = mockCtx("GET", "/bucket/folder/", tagging, null, "");
        assertEquals("s3:GetObjectTagging", registry.resolve("s3", ctx));
    }

    @Test
    void s3AclOnBucketRootIsStillBucketLevel() {
        MultivaluedMap<String, String> acl = new MultivaluedHashMap<>();
        acl.add("acl", "");
        ContainerRequestContext ctx = mockCtx("GET", "/bucket/", acl, null, "");
        assertEquals("s3:GetBucketAcl", registry.resolve("s3", ctx));
    }

    @Test
    void s3AccelerateResolvesToItsOwnActions() {
        // Without the override, PUT ?accelerate resolves to s3:CreateBucket — a
        // principal allowed only to create buckets could reconfigure acceleration.
        MultivaluedMap<String, String> accelerate = new MultivaluedHashMap<>();
        accelerate.add("accelerate", "");
        assertEquals("s3:PutAccelerateConfiguration",
                registry.resolve("s3", mockCtx("PUT", "/bucket", accelerate, null, "")));
        assertEquals("s3:GetAccelerateConfiguration",
                registry.resolve("s3", mockCtx("GET", "/bucket", accelerate, null, "")));
        // AWS defines no DELETE for the subresource, so it is the bucket's own DELETE route.
        assertEquals("s3:DeleteBucket",
                registry.resolve("s3", mockCtx("DELETE", "/bucket", accelerate, null, "")));
    }

    @Test
    void s3AccelerateOnAnObjectPathKeepsTheObjectActions() {
        // The object routes ignore ?accelerate, so mapping it there would let a
        // principal with only accelerate permissions read or write arbitrary objects.
        MultivaluedMap<String, String> accelerate = new MultivaluedHashMap<>();
        accelerate.add("accelerate", "");
        assertEquals("s3:GetObject",
                registry.resolve("s3", mockCtx("GET", "/bucket/secret.txt", accelerate, null, "")));
        assertEquals("s3:PutObject",
                registry.resolve("s3", mockCtx("PUT", "/bucket/key.txt", accelerate, null, "")));
    }

    @Test
    void s3PostOperationsResolveToTheActionsAwsChecks() {
        assertEquals("s3:PutObject", s3Action("POST", "/bucket/key", "uploads"));
        assertEquals("s3:PutObject", s3Action("POST", "/bucket/key", "uploadId=u1"));
        assertEquals("s3:RestoreObject", s3Action("POST", "/bucket/key", "restore"));
        assertEquals("s3:GetObject", s3Action("POST", "/bucket/key", "select", "select-type=2"));
        // No bucket-level multipart POST is checked: S3VirtualHostFilter moves a virtual-hosted
        // upload's bucket into the path before IAM sees it, so the upload reaches the object routes.
        assertNull(s3Action("POST", "/key", "uploads"));
        assertNull(s3Action("POST", "/key", "uploadId=u1"));
        // DeleteObjects and a browser-form PostObject are checked per key in S3Controller.
        assertNull(s3Action("POST", "/bucket", "delete"));
        assertNull(s3Action("POST", "/bucket"));
    }

    @Test
    void s3MultipartUploadOperationsResolveToTheirOwnActions() {
        assertEquals("s3:ListMultipartUploadParts", s3Action("GET", "/bucket/key", "uploadId=u1"));
        assertEquals("s3:AbortMultipartUpload", s3Action("DELETE", "/bucket/key", "uploadId=u1"));
        assertEquals("s3:PutObject", s3Action("PUT", "/bucket/key", "uploadId=u1", "partNumber=1"));
        assertEquals("s3:ListBucketMultipartUploads", s3Action("GET", "/bucket", "uploads"));
    }

    @Test
    void s3ObjectLockAndAnnotationSubresourcesResolveToTheirOwnActions() {
        assertEquals("s3:GetObjectRetention", s3Action("GET", "/bucket/key", "retention"));
        assertEquals("s3:PutObjectRetention", s3Action("PUT", "/bucket/key", "retention"));
        assertEquals("s3:GetObjectLegalHold", s3Action("GET", "/bucket/key", "legal-hold"));
        assertEquals("s3:PutObjectLegalHold", s3Action("PUT", "/bucket/key", "legal-hold"));
        assertEquals("s3:GetObjectAnnotation", s3Action("GET", "/bucket/key", "annotation", "annotationName=n"));
        assertEquals("s3:ListObjectAnnotations", s3Action("GET", "/bucket/key", "annotation"));
        assertEquals("s3:PutObjectAnnotation", s3Action("PUT", "/bucket/key", "annotation"));
        assertEquals("s3:DeleteObjectAnnotation", s3Action("DELETE", "/bucket/key", "annotation"));
    }

    @Test
    void s3VersionedObjectRequestsResolveToTheVersionActions() {
        assertEquals("s3:GetObjectVersion", s3Action("GET", "/bucket/key", "versionId=v1"));
        assertEquals("s3:DeleteObjectVersion", s3Action("DELETE", "/bucket/key", "versionId=v1"));
        assertEquals("s3:GetObjectVersionAcl", s3Action("GET", "/bucket/key", "acl", "versionId=v1"));
        assertEquals("s3:PutObjectVersionAcl", s3Action("PUT", "/bucket/key", "acl", "versionId=v1"));
        assertEquals("s3:GetObjectVersionTagging", s3Action("GET", "/bucket/key", "tagging", "versionId=v1"));
        assertEquals("s3:PutObjectVersionTagging", s3Action("PUT", "/bucket/key", "tagging", "versionId=v1"));
        assertEquals("s3:DeleteObjectVersionTagging",
                s3Action("DELETE", "/bucket/key", "tagging", "versionId=v1"));
        // "null" names the null version, which is a version as any other.
        assertEquals("s3:GetObjectVersionTagging", s3Action("GET", "/bucket/key", "tagging", "versionId=null"));
        assertEquals("s3:GetObjectVersionAnnotation",
                s3Action("GET", "/bucket/key", "annotation", "annotationName=n", "versionId=v1"));
        assertEquals("s3:ListObjectVersionAnnotations",
                s3Action("GET", "/bucket/key", "annotation", "versionId=v1"));
        assertEquals("s3:PutObjectVersionAnnotation",
                s3Action("PUT", "/bucket/key", "annotation", "annotationName=n", "versionId=v1"));
        assertEquals("s3:DeleteObjectVersionAnnotation",
                s3Action("DELETE", "/bucket/key", "annotation", "annotationName=n", "versionId=v1"));
        // GetObjectAttributes of a version is checked as the read of that version.
        assertEquals("s3:GetObjectVersion", s3Action("GET", "/bucket/key", "attributes", "versionId=v1"));
        // Retention and legal hold have no version action; the upload operations take no version.
        assertEquals("s3:GetObjectRetention", s3Action("GET", "/bucket/key", "retention", "versionId=v1"));
        assertEquals("s3:PutObjectLegalHold", s3Action("PUT", "/bucket/key", "legal-hold", "versionId=v1"));
        assertEquals("s3:RestoreObject", s3Action("POST", "/bucket/key", "restore", "versionId=v1"));
        assertEquals("s3:GetObject", s3Action("GET", "/bucket/key"));
    }

    @Test
    void s3BucketConfigurationsResolveToTheirOwnActions() {
        for (String config : List.of("analytics", "inventory", "intelligent-tiering")) {
            String name = switch (config) {
                case "analytics" -> "Analytics";
                case "inventory" -> "Inventory";
                default -> "IntelligentTiering";
            };
            assertEquals("s3:Get" + name + "Configuration", s3Action("GET", "/bucket", config, "id=c1"));
            assertEquals("s3:Get" + name + "Configuration", s3Action("GET", "/bucket", config));
            assertEquals("s3:Put" + name + "Configuration", s3Action("PUT", "/bucket", config, "id=c1"));
            // AWS checks removing a configuration as the Put action that sets it.
            assertEquals("s3:Put" + name + "Configuration", s3Action("DELETE", "/bucket", config, "id=c1"));
        }
        // s3:DeleteBucketTagging is not an IAM action; AWS checks DeleteBucketTagging as PutBucketTagging.
        assertEquals("s3:PutBucketTagging", s3Action("DELETE", "/bucket", "tagging"));
        assertEquals("s3:PutBucketAbac", s3Action("PUT", "/bucket", "abac"));
        assertEquals("s3:GetBucketAbac", s3Action("GET", "/bucket", "abac"));
    }

    @Test
    void s3ControlRoutesResolveToTheActionsAwsChecks() {
        String bucketArn = "arn:aws:s3:::repro-bucket";
        assertEquals("s3:ListTagsForResource", s3Action("GET", "/v20180820/tags/" + bucketArn));
        assertEquals("s3:TagResource", s3Action("POST", "/v20180820/tags/" + bucketArn));
        assertEquals("s3:UntagResource", s3Action("DELETE", "/v20180820/tags/" + bucketArn, "tagKeys=Env"));
        // The Go SDK v2, and so Terraform's provider, percent-encodes the ARN's colons and slashes.
        String encoded = "arn%3Aaws%3As3%3Aus-east-1%3A000000000000%3Abucket%2Frepro-bucket";
        assertEquals("s3:ListTagsForResource", s3Action("GET", "/v20180820/tags/" + encoded));
        assertEquals("s3:TagResource", s3Action("POST", "/v20180820/tags/" + encoded));
        assertEquals("s3:UntagResource", s3Action("DELETE", "/v20180820/tags/" + encoded, "tagKeys=Env"));
        assertEquals("s3:ListAccessPoints", s3Action("GET", "/v20180820/accesspoint", "bucket=b"));
        // The account-level Block Public Access: the User Guide requires PutAccountPublicAccessBlock
        // or GetAccountPublicAccessBlock, and a delete the same action as the write it undoes.
        assertEquals("s3:PutAccountPublicAccessBlock",
                s3Action("PUT", "/v20180820/configuration/publicAccessBlock"));
        assertEquals("s3:GetAccountPublicAccessBlock",
                s3Action("GET", "/v20180820/configuration/publicAccessBlock"));
        assertEquals("s3:PutAccountPublicAccessBlock",
                s3Action("DELETE", "/v20180820/configuration/publicAccessBlock"));
    }

    @Test
    void s3ControlClaimsOnlyTheRoutesTheControllerServes() {
        // PUT is no S3 Control tagging route, so a bucket actually named v20180820
        // keeps its data-plane actions: the resource stays its own bucket and key.
        assertEquals("s3:PutObject", s3Action("PUT", "/v20180820/tags/key.txt"));
        assertEquals("s3:GetObject", s3Action("GET", "/v20180820/other/key.txt"));
        assertEquals("s3:ListBucket", s3Action("GET", "/v20180820"));
        assertEquals("s3:CreateBucket", s3Action("PUT", "/v20180820"));
    }

    /**
     * A tagging route is matched before the data-plane query overrides: S3ControlController
     * answers it whatever the query string carries, so {@code ?tagging} on the control route
     * must not have the call checked as the object tagging of a bucket named v20180820, which a
     * caller holding only that object action would pass while reading the bucket's tags, and a
     * caller holding only the control action would fail.
     */
    @Test
    void s3ControlRoutesWinOverTheDataPlaneQueryOverrides() {
        String bucketArn = "arn:aws:s3:::repro-bucket";
        assertEquals("s3:ListTagsForResource", s3Action("GET", "/v20180820/tags/" + bucketArn, "tagging"));
        assertEquals("s3:ListTagsForResource",
                s3Action("GET", "/v20180820/tags/" + bucketArn, "tagging", "versionId=1"));
        assertEquals("s3:TagResource", s3Action("POST", "/v20180820/tags/" + bucketArn, "tagging"));
        assertEquals("s3:UntagResource",
                s3Action("DELETE", "/v20180820/tags/" + bucketArn, "tagging", "tagKeys=Env"));
        // The Go SDK v2, and so Terraform's provider, percent-encodes the ARN's colons and slashes.
        String encoded = "arn%3Aaws%3As3%3Aus-east-1%3A000000000000%3Abucket%2Frepro-bucket";
        assertEquals("s3:ListTagsForResource", s3Action("GET", "/v20180820/tags/" + encoded, "tagging"));
        // The data-plane object tagging the query names keeps its own action on its own path.
        assertEquals("s3:GetObjectTagging", s3Action("GET", "/bucket/key.txt", "tagging"));
        assertEquals("s3:GetObjectVersionTagging", s3Action("GET", "/bucket/key.txt", "tagging", "versionId=1"));
    }

    /**
     * The envelope a denial answers in follows the route and not the action: a request the
     * control controller serves is an S3 Control one however its query reads, and a data-plane
     * request is not one, even one travelling under the control prefix, as into a bucket
     * actually named v20180820.
     */
    @Test
    void theControlRoutesDecideWhetherARequestIsAnS3ControlOne() {
        assertTrue(IamActionRegistry.isS3ControlRequest("s3",
                mockCtx("GET", "/v20180820/tags/arn:aws:s3:::repro-bucket",
                        new MultivaluedHashMap<>(), null, "")));
        assertTrue(IamActionRegistry.isS3ControlRequest("s3",
                mockCtx("PUT", "/v20180820/configuration/publicAccessBlock",
                        new MultivaluedHashMap<>(), null, "")));
        assertFalse(IamActionRegistry.isS3ControlRequest("s3",
                mockCtx("GET", "/v20180820/other/key.txt", new MultivaluedHashMap<>(), null, "")));
        assertFalse(IamActionRegistry.isS3ControlRequest("s3",
                mockCtx("GET", "/bucket/key.txt", new MultivaluedHashMap<>(), null, "")));
        assertFalse(IamActionRegistry.isS3ControlRequest("lambda",
                mockCtx("GET", "/2015-03-31/functions", new MultivaluedHashMap<>(), null, "")));
    }

    @Test
    void s3ReplicationResolvesToItsOwnActions() {
        // Without the override, PUT ?replication resolves to s3:CreateBucket — a
        // principal allowed only to create buckets could rewrite the replication
        // configuration.
        MultivaluedMap<String, String> replication = new MultivaluedHashMap<>();
        replication.add("replication", "");
        assertEquals("s3:PutReplicationConfiguration",
                registry.resolve("s3", mockCtx("PUT", "/bucket", replication, null, "")));
        assertEquals("s3:GetReplicationConfiguration",
                registry.resolve("s3", mockCtx("GET", "/bucket", replication, null, "")));
        // AWS authorizes DeleteBucketReplication with the put action.
        assertEquals("s3:PutReplicationConfiguration",
                registry.resolve("s3", mockCtx("DELETE", "/bucket", replication, null, "")));
    }

    @Test
    void s3ReplicationOnAnObjectPathKeepsTheObjectActions() {
        // The object routes ignore ?replication, so mapping it there would let a
        // principal with only replication permissions read or write arbitrary objects.
        MultivaluedMap<String, String> replication = new MultivaluedHashMap<>();
        replication.add("replication", "");
        assertEquals("s3:GetObject",
                registry.resolve("s3", mockCtx("GET", "/bucket/secret.txt", replication, null, "")));
        assertEquals("s3:PutObject",
                registry.resolve("s3", mockCtx("PUT", "/bucket/key.txt", replication, null, "")));
        assertEquals("s3:DeleteObject",
                registry.resolve("s3", mockCtx("DELETE", "/bucket/key.txt", replication, null, "")));
    }

    @Test
    void s3ReplicationAndAcceleratePrecedenceFollowsEachMethodsDispatchOrder() {
        // PUT and GET dispatch accelerate ahead of replication; DELETE routes
        // replication and never routes accelerate to an operation.
        MultivaluedMap<String, String> both = new MultivaluedHashMap<>();
        both.add("accelerate", "");
        both.add("replication", "");
        assertEquals("s3:PutAccelerateConfiguration",
                registry.resolve("s3", mockCtx("PUT", "/bucket", both, null, "")));
        assertEquals("s3:GetAccelerateConfiguration",
                registry.resolve("s3", mockCtx("GET", "/bucket", both, null, "")));
        assertEquals("s3:PutReplicationConfiguration",
                registry.resolve("s3", mockCtx("DELETE", "/bucket", both, null, "")));
    }

    @Test
    void s3BucketSubResourceWritesResolveToTheirOwnActionNotCreateBucket() {
        // The live failure: CDK's BucketNotificationsHandler role grants s3:PutBucketNotification
        // on "*", exactly what real AWS requires, and the deploy died on
        // "not authorized to perform: s3:CreateBucket" because method + path alone decided.
        assertEquals("s3:PutBucketNotification", bucketAction("PUT", "notification"));
        assertEquals("s3:GetBucketNotification", bucketAction("GET", "notification"));

        assertEquals("s3:PutBucketPolicy", bucketAction("PUT", "policy"));
        assertEquals("s3:PutBucketVersioning", bucketAction("PUT", "versioning"));
        assertEquals("s3:PutEncryptionConfiguration", bucketAction("PUT", "encryption"));
        assertEquals("s3:PutLifecycleConfiguration", bucketAction("PUT", "lifecycle"));
        assertEquals("s3:PutBucketCORS", bucketAction("PUT", "cors"));
        assertEquals("s3:PutBucketPublicAccessBlock", bucketAction("PUT", "publicAccessBlock"));
    }

    @Test
    void s3BucketSubResourceReadsResolveToTheirOwnActionNotListBucket() {
        assertEquals("s3:GetBucketLocation", bucketAction("GET", "location"));
        assertEquals("s3:GetBucketVersioning", bucketAction("GET", "versioning"));
        assertEquals("s3:ListBucketVersions", bucketAction("GET", "versions"));
        assertEquals("s3:ListBucketMultipartUploads", bucketAction("GET", "uploads"));
        assertEquals("s3:GetBucketPolicy", bucketAction("GET", "policy"));
        assertEquals("s3:GetBucketPolicyStatus", bucketAction("GET", "policyStatus"));
        assertEquals("s3:GetLifecycleConfiguration", bucketAction("GET", "lifecycle"));
        assertEquals("s3:GetEncryptionConfiguration", bucketAction("GET", "encryption"));
    }

    @Test
    void s3BucketSubResourceDeletesDoNotDemandDeleteBucket() {
        // Removing a CORS rule asked for permission to delete the whole bucket. AWS authorises
        // most sub-resource removals with the same Put* action that sets them; only policy and
        // website have their own Delete action.
        assertEquals("s3:PutBucketCORS", bucketAction("DELETE", "cors"));
        assertEquals("s3:PutLifecycleConfiguration", bucketAction("DELETE", "lifecycle"));
        assertEquals("s3:PutEncryptionConfiguration", bucketAction("DELETE", "encryption"));
        assertEquals("s3:PutReplicationConfiguration", bucketAction("DELETE", "replication"));
        assertEquals("s3:DeleteBucketPolicy", bucketAction("DELETE", "policy"));
        assertEquals("s3:DeleteBucketWebsite", bucketAction("DELETE", "website"));
        // A plain DELETE with no sub-resource still deletes the bucket.
        assertEquals("s3:DeleteBucket",
                registry.resolve("s3", mockCtx("DELETE", "/bucket", new MultivaluedHashMap<>(), null, "")));
    }

    @Test
    void s3BucketSubResourcesFlociDoesNotServeAreCheckedAsTheOperationsTheyName() {
        // S3Controller answers them NotImplemented instead of listing, creating or deleting the bucket, so they are
        // checked as AWS checks the operation the AWS model gives the sub-resource and method.
        assertEquals("s3:GetBucketMetadataTableConfiguration", bucketAction("GET", "metadataConfiguration"));
        assertEquals("s3:DeleteBucketMetadataTableConfiguration", bucketAction("DELETE", "metadataConfiguration"));
        assertEquals("s3:GetBucketMetadataTableConfiguration", bucketAction("GET", "metadataTable"));
        assertEquals("s3:DeleteBucketMetadataTableConfiguration", bucketAction("DELETE", "metadataTable"));
        assertEquals("s3:UpdateBucketMetadataJournalTableConfiguration", bucketAction("PUT", "metadataJournalTable"));
        assertEquals("s3:GetBucketAbac", bucketAction("GET", "abac"));
        assertEquals("s3:PutBucketAbac", bucketAction("PUT", "abac"));
        assertEquals("s3:CreateBucketMetadataTableConfiguration", bucketAction("POST", "metadataTable"));
        // A sub-resource sent with a method AWS defines none for is refused as not allowed, checked as before.
        assertEquals("s3:DeleteBucket", bucketAction("DELETE", "versioning"));
        assertEquals("s3:CreateBucket", bucketAction("PUT", "location"));
        assertNull(bucketAction("POST", "versioning"));
        // DeleteObjects names its keys in its body, which S3Controller checks one by one.
        assertNull(bucketAction("POST", "delete"));
    }

    @Test
    void s3BucketOnlySubResourcesStayInertOnAnObjectPath() {
        // ?notification on an object path is ignored by the object routes, so the request really
        // is a GetObject/PutObject and must resolve as one.
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("notification", "");
        assertEquals("s3:GetObject",
                registry.resolve("s3", mockCtx("GET", "/bucket/key.txt", params, null, "")));
        assertEquals("s3:PutObject",
                registry.resolve("s3", mockCtx("PUT", "/bucket/key.txt", params, null, "")));
    }

    private String bucketAction(String method, String subResource) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add(subResource, "");
        return registry.resolve("s3", mockCtx(method, "/bucket", params, null, ""));
    }

    // -------------------------------------------------------------------------

    /** The action of an S3 request whose query names {@code params}, each {@code name} or {@code name=value}. */
    private String s3Action(String method, String path, String... params) {
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        for (String param : params) {
            int eq = param.indexOf('=');
            query.add(eq < 0 ? param : param.substring(0, eq), eq < 0 ? "" : param.substring(eq + 1));
        }
        return registry.resolve("s3", mockCtx(method, path, query, null, ""));
    }

    private static ContainerRequestContext mockCtx(String method, String path,
                                                   MultivaluedMap<String, String> queryParams,
                                                   MediaType mediaType, String body) {
        AtomicReference<InputStream> streamRef = new AtomicReference<>(
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        return mockCtxWithStream(method, path, queryParams, mediaType, streamRef);
    }

    private static ContainerRequestContext mockCtxWithStream(String method, String path,
                                                             MultivaluedMap<String, String> queryParams,
                                                             MediaType mediaType,
                                                             AtomicReference<InputStream> streamRef) {
        ContainerRequestContext ctx = Mockito.mock(ContainerRequestContext.class);
        UriInfo uriInfo = Mockito.mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(queryParams);
        when(uriInfo.getPath()).thenReturn(path);
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost:4566" + path));
        when(uriInfo.getBaseUri()).thenReturn(URI.create("http://localhost:4566/"));
        when(ctx.getUriInfo()).thenReturn(uriInfo);
        when(ctx.getMediaType()).thenReturn(mediaType);
        when(ctx.getMethod()).thenReturn(method);
        when(ctx.getEntityStream()).thenAnswer(inv -> streamRef.get());
        doAnswer(inv -> {
            streamRef.set(inv.getArgument(0));
            return null;
        }).when(ctx).setEntityStream(any(InputStream.class));
        return ctx;
    }
}
