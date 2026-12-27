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
        when(roleAccess.requestRefusalAs(any(), any(), any(), any(), any(), any()))
                .thenReturn(Optional.of("no resource policy allows sns:Publish"));

        assertEquals(Optional.of(new ServiceCallRefusal(false, "no resource policy allows sns:Publish")),
                refusal(PASSTHROUGH, null));
        verifyNoInteractions(serviceRoles, iamEnforcement);
    }

    @Test
    void anIntegrationWithoutCredentialsOnASignedRequestIsDecidedByTheResourcePolicy() {
        when(roleAccess.requestRefusalAs(any(), any(), any(), any(), any(), any()))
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

        assertTrue(tables().mayInvokeFunction(PASSTHROUGH, function, "us-east-1", SOURCE, "000000000000", null));
        assertFalse(tables().mayInvokeFunction(null, function, "us-east-1", SOURCE, "000000000000", null));
        verifyNoInteractions(serviceRoles, iamEnforcement);
    }

    @Test
    void aFunctionInvokedAsAVerifiedCallerIsAskedOfThatCaller() {
        String function = "arn:aws:lambda:us-east-1:000000000002:function:orders";
        when(catalog.canonicalCredentialScope("lambda")).thenReturn("lambda");

        assertTrue(tables().mayInvokeFunction(PASSTHROUGH, function, "us-east-1", SOURCE, "000000000000", CALLER));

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

        assertTrue(authorizer.mayInvokeFunction(ROLE, function, "us-east-1", SOURCE, "000000000000", null));
        assertFalse(authorizer.mayInvokeFunction(ROLE, function, "us-east-1", SOURCE, "000000000000", null));
        verifyNoInteractions(serviceCalls, iamEnforcement);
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
    @SuppressWarnings("unchecked")
    private ApiGatewayIntegrationAuthorizer tables() {
        IamConditionContextResolver conditionContext = mock(IamConditionContextResolver.class);
        when(conditionContext.withResourceContext(any(), anyString(), anyString()))
                .thenAnswer(call -> call.getArgument(0));
        RoleResourceAccessAuthorizer generated = new RoleResourceAccessAuthorizer(mock(IamService.class),
                new IamPolicyEvaluator(JacksonConfig.jsonMapper()), mock(Instance.class), mock(Instance.class),
                new ResourceArnBuilder(), conditionContext);
        return new ApiGatewayIntegrationAuthorizer(config, serviceCalls, serviceRoles, generated, catalog,
                regionResolver, iamEnforcement);
    }

    private Optional<ServiceCallRefusal> refusal(String credentials, String callerAuthorization) {
        return authorizer.serviceCallRefusal(credentials, "sns", "Publish", SentRequest.json(PUBLISH), "us-east-1",
                SOURCE, "000000000000", callerAuthorization);
    }
}
