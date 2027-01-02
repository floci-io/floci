package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.apigateway.ApiGatewayIntegrationAuthorizer.ServiceCallRefusal;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.testing.PartitionMatrix;
import io.floci.aws.testing.TableKeyFixtures;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ApiGatewayIntegrationAuthorizerTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/integration";
    private static final String PASSTHROUGH = "arn:aws:iam::*:user/*";
    private static final String CALLER = PartitionMatrix.sigV4Auth("us-east-1", "execute-api");
    private static final String SOURCE = "arn:aws:execute-api:us-east-1:000000000000:api/test/POST/send";
    private static final String INVOKE_URI = "arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/"
            + "arn:aws:lambda:us-east-1:000000000000:function:orders/invocations";
    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:orders";
    private static final JsonNode PUBLISH = JacksonConfig.jsonMapper().createObjectNode()
            .put("TopicArn", TOPIC).put("Message", "hi");

    private ServiceRoleAuthorizer serviceRoles;
    private RoleResourceAccessAuthorizer roleAccess;
    private ServiceCallAuthorizer serviceCalls;
    private IamEnforcementFilter iamEnforcement;
    private EmulatorConfig config;
    private ResolvedServiceCatalog catalog;
    private RegionResolver regionResolver;
    private ApiGatewayIntegrationAuthorizer authorizer;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        serviceCalls = mock(ServiceCallAuthorizer.class);
        serviceRoles = mock(ServiceRoleAuthorizer.class);
        roleAccess = mock(RoleResourceAccessAuthorizer.class);
        iamEnforcement = mock(IamEnforcementFilter.class);
        catalog = mock(ResolvedServiceCatalog.class);
        when(catalog.canonicalCredentialScope("sns")).thenReturn("sns");
        when(catalog.canonicalCredentialScope("sqs")).thenReturn("sqs");
        regionResolver = mock(RegionResolver.class);
        when(regionResolver.partitionForRegion("us-east-1")).thenReturn("aws");
        authorizer = new ApiGatewayIntegrationAuthorizer(config, serviceCalls, serviceRoles, roleAccess, catalog,
                regionResolver, iamEnforcement);
    }

    @Test
    void aRoleApiGatewayCannotAssumeRefusesBeforeTheCallIsMade() {
        when(serviceRoles.refusal(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.of("not trusted"));

        assertEquals(Optional.of(new ServiceCallRefusal(true, "not trusted")), refusal(ROLE, CALLER));
        verify(roleAccess, never()).requestRefusal(any(), any(), any(), any(), any(), any());
        verifyNoInteractions(iamEnforcement);
    }

    @Test
    void aRoleThatMayNotMakeTheCallIsRefusedTheCall() {
        when(serviceRoles.refusal(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.empty());
        when(roleAccess.requestRefusal(ROLE, "sns:Publish", SentRequest.json(PUBLISH), "aws", "us-east-1",
                "000000000000"))
                .thenReturn(Optional.of("no identity-based policy allows the sns:Publish action"));

        assertEquals(Optional.of(new ServiceCallRefusal(false,
                "no identity-based policy allows the sns:Publish action")), refusal(ROLE, null));
    }

    @Test
    void callerPassthroughOnAnAuthenticatedRequestIsAskedAsTheCaller() {
        assertEquals(Optional.empty(), tables().serviceCallRefusal(PASSTHROUGH, "sns", "Publish",
                SentRequest.json(PUBLISH), "us-east-1", SOURCE, "000000000000", CALLER));

        verify(iamEnforcement).authorizeForwardedResource(eq(CALLER), eq("sns:Publish"), eq(TOPIC),
                eq("us-east-1"), anyMap());
        verifyNoInteractions(serviceRoles, serviceCalls);
    }

    @Test
    void callerPassthroughRefusedByTheCallersPoliciesIsRefusedTheCall() {
        doThrow(new AwsException("AccessDenied", "User: caller is not authorized to perform: sns:Publish", 403))
                .when(iamEnforcement).authorizeForwardedResource(eq(CALLER), eq("sns:Publish"), eq(TOPIC),
                        eq("us-east-1"), anyMap());

        assertEquals(Optional.of(new ServiceCallRefusal(false,
                "User: caller is not authorized to perform: sns:Publish")),
                tables().serviceCallRefusal(PASSTHROUGH, "sns", "Publish", SentRequest.json(PUBLISH), "us-east-1",
                        SOURCE, "000000000000", CALLER));
        verifyNoInteractions(serviceRoles, serviceCalls);
    }

    /** The operations that act on a topic by its ARN: each with the member naming the topic and the action it needs. */
    private static Stream<Arguments> topicOperations() {
        return Stream.of(
                Arguments.of("AddPermission", "TopicArn", "sns:AddPermission"),
                Arguments.of("DeleteTopic", "TopicArn", "sns:DeleteTopic"),
                Arguments.of("GetTopicAttributes", "TopicArn", "sns:GetTopicAttributes"),
                Arguments.of("ListSubscriptionsByTopic", "TopicArn", "sns:ListSubscriptionsByTopic"),
                Arguments.of("ListTagsForResource", "ResourceArn", "sns:ListTagsForResource"),
                Arguments.of("Publish", "TopicArn", "sns:Publish"),
                Arguments.of("PublishBatch", "TopicArn", "sns:Publish"),
                Arguments.of("RemovePermission", "TopicArn", "sns:RemovePermission"),
                Arguments.of("SetTopicAttributes", "TopicArn", "sns:SetTopicAttributes"),
                Arguments.of("Subscribe", "TopicArn", "sns:Subscribe"));
    }

    /**
     * An operation on a topic of another account is asked of the caller on the topic the ARN names: the caller's
     * policies and the topic's own decide together, so a caller both allow reaches it.
     */
    @ParameterizedTest
    @MethodSource("topicOperations")
    void callerPassthroughAsksTheCallerOnTheTopicTheRequestNamesInAnotherAccount(String operation, String member,
                                                                                  String action) {
        String topic = "arn:aws:sns:us-east-1:000000000002:orders";

        assertEquals(Optional.empty(), topicCall(operation, member, topic));

        verify(iamEnforcement).authorizeForwardedResource(eq(CALLER), eq(action), eq(topic), eq("us-east-1"), anyMap());
    }

    @ParameterizedTest
    @MethodSource("topicOperations")
    void callerPassthroughRefusedOnTheTopicOfAnotherAccountIsRefusedTheCall(String operation, String member,
                                                                            String action) {
        String topic = "arn:aws:sns:us-east-1:000000000002:orders";
        doThrow(new AwsException("AccessDenied", "not authorized to perform: " + action, 403))
                .when(iamEnforcement).authorizeForwardedResource(eq(CALLER), eq(action), eq(topic),
                        eq("us-east-1"), anyMap());

        Optional<ServiceCallRefusal> refused = topicCall(operation, member, topic);

        assertTrue(refused.isPresent(), operation);
        assertFalse(refused.get().roleNotAssumable());
        assertEquals("not authorized to perform: " + action, refused.get().reason());
    }

    @Test
    void callerPassthroughAsksTheCallerForAListOnAnyResource() {
        MultivaluedMap<String, String> form = new MultivaluedHashMap<>();
        form.putSingle("Action", "ListTopics");

        assertEquals(Optional.empty(), tables().serviceCallRefusal(PASSTHROUGH, "sns", "ListTopics",
                SentRequest.form(form), "us-east-1", SOURCE, "000000000000", CALLER));

        verify(iamEnforcement).authorizeForwardedResource(eq(CALLER), eq("sns:ListTopics"), eq("*"),
                eq("us-east-1"), anyMap());
    }

    @Test
    void callerPassthroughAsksTheCallerForAnotherServicesCallToo() {
        ObjectNode send = JacksonConfig.jsonMapper().createObjectNode()
                .put("QueueUrl", "https://sqs.us-east-1.amazonaws.com/000000000002/orders").put("MessageBody", "hi");

        assertEquals(Optional.empty(), tables().serviceCallRefusal(PASSTHROUGH, "sqs", "SendMessage",
                SentRequest.json(send), "us-east-1", SOURCE, "000000000000", CALLER));

        verify(iamEnforcement).authorizeForwardedResource(eq(CALLER), eq("sqs:SendMessage"), anyString(),
                eq("us-east-1"), anyMap());
    }

    @Test
    void callerPassthroughForARequestTheTablesDoNotReadIsRefusedWithoutAskingTheCaller() {
        MultivaluedMap<String, String> form = new MultivaluedHashMap<>();
        form.putSingle("Action", "NoSuchOperation");

        Optional<ServiceCallRefusal> refused = tables().serviceCallRefusal(PASSTHROUGH, "sns", "NoSuchOperation",
                SentRequest.form(form), "us-east-1", SOURCE, "000000000000", CALLER);

        assertEquals(Optional.of(new ServiceCallRefusal(false,
                "the generated IAM tables read no sns:NoSuchOperation request")), refused);
        verifyNoInteractions(iamEnforcement);
    }

    @Test
    void callerPassthroughWithoutACallerIsDecidedByTheResourcePolicy() {
        when(roleAccess.requestRefusalAs(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Optional.of("no resource policy allows sns:Publish"));

        assertEquals(Optional.of(new ServiceCallRefusal(false, "no resource policy allows sns:Publish")),
                refusal(PASSTHROUGH, null));
        verifyNoInteractions(serviceRoles, iamEnforcement);
    }

    @Test
    void anIntegrationWithoutCredentialsOnASignedRequestIsDecidedByTheResourcePolicy() {
        when(roleAccess.requestRefusalAs(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Optional.of("no resource policy allows sns:Publish"));

        assertEquals(Optional.of(new ServiceCallRefusal(false, "no resource policy allows sns:Publish")),
                refusal(null, CALLER));
        verifyNoInteractions(serviceRoles, iamEnforcement);
    }

    /** What the policy of the function, version or alias named by its own ARN gives API Gateway decides. */
    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:lambda:us-east-1:000000000000:function:orders",
            "arn:aws:lambda:us-east-1:000000000000:function:orders:live",
            "arn:aws:lambda:us-east-1:000000000000:function:orders:7",
            "arn:aws:lambda:us-east-1:000000000002:function:orders"})
    void aFunctionInvokedWithNoCallerIdentityIsDecidedByItsPolicy(String function) {
        when(catalog.canonicalCredentialScope("lambda")).thenReturn("lambda");
        when(serviceCalls.authorize(eq("apigateway"), eq("lambda:InvokeFunction"), eq(function), eq(SOURCE),
                eq("000000000000"), anyMap())).thenReturn(Decision.ALLOW, Decision.DENY);

        assertTrue(tables().mayInvokeFunction(PASSTHROUGH, INVOKE_URI, function, "us-east-1", SOURCE, "000000000000",
                null));
        assertFalse(tables().mayInvokeFunction(null, INVOKE_URI, function, "us-east-1", SOURCE, "000000000000",
                null));
        verifyNoInteractions(serviceRoles, iamEnforcement);
    }

    @Test
    void aFunctionInvokedAsAVerifiedCallerIsAskedOfThatCaller() {
        String function = "arn:aws:lambda:us-east-1:000000000002:function:orders";
        when(catalog.canonicalCredentialScope("lambda")).thenReturn("lambda");

        assertTrue(tables().mayInvokeFunction(PASSTHROUGH, INVOKE_URI, function, "us-east-1", SOURCE, "000000000000",
                CALLER));

        verify(iamEnforcement).authorizeForwardedResource(eq(CALLER), eq("lambda:InvokeFunction"), eq(function),
                eq("us-east-1"), anyMap());
        verifyNoInteractions(serviceRoles, serviceCalls);
    }

    @Test
    void aFunctionIsInvokedAsTheIntegrationsRole() {
        String function = "arn:aws:lambda:us-east-1:000000000000:function:orders:live";
        when(catalog.canonicalCredentialScope("lambda")).thenReturn("lambda");
        when(serviceRoles.refusal(ROLE, "000000000000", "apigateway.amazonaws.com", SOURCE, List.of()))
                .thenReturn(Optional.empty());
        when(roleAccess.requestRefusal(ROLE, "lambda:Invoke", SentRequest.json(JacksonConfig.jsonMapper()
                .createObjectNode().put("FunctionName", function)), "aws", "us-east-1", "000000000000"))
                .thenReturn(Optional.empty(), Optional.of("no identity-based policy allows it"));

        assertTrue(authorizer.mayInvokeFunction(ROLE, INVOKE_URI, function, "us-east-1", SOURCE, "000000000000",
                null));
        assertFalse(authorizer.mayInvokeFunction(ROLE, INVOKE_URI, function, "us-east-1", SOURCE, "000000000000",
                null));
        verifyNoInteractions(serviceCalls, iamEnforcement);
    }

    /**
     * The request a URI invokes a function by is the one the generated route table routes the URI's path to, with the
     * function in the route's label: a streaming URI's is InvokeWithResponseStream, and one naming the function alone
     * is the Invoke the URI the API Gateway guide gives for invoking it routes to.
     */
    @Test
    void theRequestAUriInvokesAFunctionByIsTheOneItsPathRoutesTo() {
        String function = "arn:aws:lambda:us-east-1:000000000000:function:orders";
        String streaming = "arn:aws:apigateway:us-east-1:lambda:path/2021-11-15/functions/" + function
                + "/response-streaming-invocations";
        when(catalog.canonicalCredentialScope("lambda")).thenReturn("lambda");
        when(serviceRoles.refusal(ROLE, "000000000000", "apigateway.amazonaws.com", SOURCE, List.of()))
                .thenReturn(Optional.empty());
        when(roleAccess.requestRefusal(eq(ROLE), anyString(), any(), eq("aws"), eq("us-east-1"), eq("000000000000")))
                .thenReturn(Optional.empty());

        assertTrue(authorizer.mayInvokeFunction(ROLE, streaming, function, "us-east-1", SOURCE, "000000000000", null));
        assertTrue(authorizer.mayInvokeFunction(ROLE, function, function, "us-east-1", SOURCE, "000000000000", null));

        SentRequest invoke = SentRequest.json(JacksonConfig.jsonMapper().createObjectNode().put("FunctionName",
                function));
        verify(roleAccess).requestRefusal(ROLE, "lambda:InvokeWithResponseStream", invoke, "aws", "us-east-1",
                "000000000000");
        verify(roleAccess).requestRefusal(ROLE, "lambda:Invoke", invoke, "aws", "us-east-1", "000000000000");
    }

    /** A URI naming an action, another service, or a path no route of the function's service takes invokes nothing. */
    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:apigateway:us-east-1:lambda:action/Invoke",
            "arn:aws:apigateway:us-east-1:sqs:path/000000000000/orders",
            "arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/orders/nowhere"})
    void aUriRoutingToNoRequestOfTheFunctionIsRefused(String uri) {
        when(catalog.canonicalCredentialScope("lambda")).thenReturn("lambda");

        assertFalse(authorizer.mayInvokeFunction(ROLE, uri, "arn:aws:lambda:us-east-1:000000000000:function:orders",
                "us-east-1", SOURCE, "000000000000", null));
        verifyNoInteractions(serviceRoles, roleAccess, serviceCalls, iamEnforcement);
    }

    /**
     * A read of a table under a customer managed key, passing an authenticated caller through, has DynamoDB use the key
     * as that caller: the caller is asked for {@code kms:Decrypt} on it, in the table's Region, and refused the call
     * where its policies refuse that.
     */
    @Test
    void callerPassthroughOnATableUnderACustomerManagedKeyAsksTheCallerForTheKey() {
        ApiGatewayIntegrationAuthorizer keyed = keyedTables(true);
        assertEquals(Optional.empty(), keyedRead(keyed, PASSTHROUGH, CALLER));
        verify(iamEnforcement).authorizeForwardedResource(eq(CALLER), eq("dynamodb:GetItem"),
                eq(TableKeyFixtures.TABLE), eq("us-east-1"), anyMap());
        verify(iamEnforcement).authorizeForwardedResource(eq(CALLER), eq("kms:Decrypt"), eq(TableKeyFixtures.KEY),
                eq("us-east-1"), anyMap());

        doThrow(new AwsException("AccessDenied", "User: caller is not authorized to perform: kms:Decrypt", 403))
                .when(iamEnforcement).authorizeForwardedResource(eq(CALLER), eq("kms:Decrypt"),
                        eq(TableKeyFixtures.KEY), eq("us-east-1"), anyMap());
        assertEquals(Optional.of(new ServiceCallRefusal(false,
                "User: caller is not authorized to perform: kms:Decrypt")), keyedRead(keyed, PASSTHROUGH, CALLER));
    }

    /** A key KMS no longer acts on (disabled, or pending deletion) refuses the call whatever the caller may do. */
    @Test
    void callerPassthroughOnATableUnderAKeyKmsNoLongerActsOnIsRefusedTheCall() {
        assertEquals(Optional.of(new ServiceCallRefusal(false, "User is not authorized to perform: kms:Decrypt")),
                keyedRead(keyedTables(false), PASSTHROUGH, CALLER));
        verify(iamEnforcement, never()).authorizeForwardedResource(any(), eq("kms:Decrypt"), any(), any(), anyMap());
    }

    /**
     * An integration without credentials has the key's policy decide DynamoDB's use of it, as the table's own policy
     * decides the read.
     */
    @Test
    void anIntegrationWithoutCredentialsHasTheKeysPolicyDecideTheKey() {
        when(serviceCalls.authorize(any(), any(), any(), any(), any(), any())).thenReturn(Decision.ALLOW);
        ApiGatewayIntegrationAuthorizer keyed = keyedTables(true);
        assertEquals(Optional.empty(), keyedRead(keyed, null, null));

        when(serviceCalls.authorize(eq("apigateway"), eq("kms:Decrypt"), eq(TableKeyFixtures.KEY), eq(SOURCE),
                eq(TableKeyFixtures.ACCOUNT), anyMap())).thenReturn(Decision.DENY);
        assertEquals(Optional.of(new ServiceCallRefusal(false,
                "no resource policy allows kms:Decrypt on " + TableKeyFixtures.KEY)), keyedRead(keyed, null, null));
    }

    /** The authorizer over the generated tables, with the table {@link TableKeyFixtures} records under its key. */
    private ApiGatewayIntegrationAuthorizer keyedTables(boolean usable) {
        when(catalog.canonicalCredentialScope("dynamodb")).thenReturn("dynamodb");
        return tables(TableKeyFixtures.builder(TableKeyFixtures.tables(true), TableKeyFixtures.keys(usable)));
    }

    private Optional<ServiceCallRefusal> keyedRead(ApiGatewayIntegrationAuthorizer keyed, String credentials,
                                                   String callerAuthorization) {
        ObjectNode read = JacksonConfig.jsonMapper().createObjectNode().put("TableName", TableKeyFixtures.TABLE);
        read.putObject("Key").putObject("id").put("S", "7");
        return keyed.serviceCallRefusal(credentials, "dynamodb", "GetItem", SentRequest.json(read), "us-east-1",
                SOURCE, TableKeyFixtures.ACCOUNT, callerAuthorization);
    }

    /** A Query request of {@code operation} on {@code topic}, from an identified caller passed through. */
    private Optional<ServiceCallRefusal> topicCall(String operation, String member, String topic) {
        MultivaluedMap<String, String> form = new MultivaluedHashMap<>();
        form.putSingle("Action", operation);
        form.putSingle(member, topic);
        return tables().serviceCallRefusal(PASSTHROUGH, "sns", operation, SentRequest.form(form), "us-east-1", SOURCE,
                "000000000000", CALLER);
    }

    /** The authorizer over the generated IAM tables, which name the resource of each operation. */
    private ApiGatewayIntegrationAuthorizer tables() {
        return tables(new ResourceArnBuilder());
    }

    /** {@link #tables()}, finding the resources the service records with {@code arns}. */
    @SuppressWarnings("unchecked")
    private ApiGatewayIntegrationAuthorizer tables(ResourceArnBuilder arns) {
        IamConditionContextResolver conditionContext = mock(IamConditionContextResolver.class);
        when(conditionContext.withResourceContext(any(), anyString(), anyString()))
                .thenAnswer(call -> call.getArgument(0));
        RoleResourceAccessAuthorizer generated = new RoleResourceAccessAuthorizer(mock(IamService.class),
                new IamPolicyEvaluator(JacksonConfig.jsonMapper()), mock(Instance.class), mock(Instance.class),
                arns, conditionContext);
        return new ApiGatewayIntegrationAuthorizer(config, serviceCalls, serviceRoles, generated, catalog,
                regionResolver, iamEnforcement);
    }

    private Optional<ServiceCallRefusal> refusal(String credentials, String callerAuthorization) {
        return authorizer.serviceCallRefusal(credentials, "sns", "Publish", SentRequest.json(PUBLISH), "us-east-1",
                SOURCE, "000000000000", callerAuthorization);
    }
}
