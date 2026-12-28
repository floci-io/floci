package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.testing.TableKeyFixtures;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RoleResourceAccessAuthorizerTest {

    private static final String ACCOUNT = "111122223333";
    private static final String OTHER_ACCOUNT = "444455556666";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/exec";
    private static final String ROLE_ID = "AROAEXAMPLEEXEC";
    private static final String ACTION = "lambda:InvokeFunction";
    private static final String OWN_FUNCTION = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:sum";
    private static final String OTHER_FUNCTION = "arn:aws:lambda:eu-west-1:" + OTHER_ACCOUNT + ":function:sum";
    private static final String INVOKE_ANYTHING = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*"}]}""";
    private static final String TABLE = TableKeyFixtures.TABLE;
    private static final String TABLE_KEY = TableKeyFixtures.KEY;
    private static final IamAuthorizedActions.HeldUse READ_HELD_USE = TableKeyFixtures.READ_HELD_USE;
    private static final IamAuthorizedActions.Forwarded DECRYPT_THROUGH_S3 = new IamAuthorizedActions.Forwarded(
            "kms:Decrypt", "key", "kms:ViaService", "s3", false, null, null, null, null);

    private ResourcePolicyProvider functionPolicies;
    private IamService iamService;
    private IamConditionContextResolver conditionContext;
    private RoleResourceAccessAuthorizer authorizer;
    private IamRole role;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        iamService = mock(IamService.class);
        functionPolicies = mock(ResourcePolicyProvider.class);
        when(functionPolicies.getResourcePolicies(anyString(), anyString(), anyString())).thenReturn(List.of());
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.of(functionPolicies).iterator());
        Instance<ScpProvider> scps = mock(Instance.class);
        role = new IamRole();
        role.setArn(ROLE);
        role.setRoleId(ROLE_ID);
        when(iamService.findRole(ACCOUNT, "exec")).thenReturn(Optional.of(role));
        when(iamService.resolvePrincipalContext(anyString()))
                .thenReturn(CallerContext.of(List.of(INVOKE_ANYTHING)));
        conditionContext = mock(IamConditionContextResolver.class);
        when(conditionContext.withResourceContext(any(), anyString(), anyString()))
                .thenAnswer(call -> call.getArgument(0));
        when(conditionContext.withEc2EntryContext(anyString(), anyString(), anyString(), anyString(), any()))
                .thenAnswer(call -> call.getArgument(4));
        when(conditionContext.withTaggingApiResourceContext(any(), anyString(), anyString(), anyString(),
                anyString())).thenAnswer(call -> List.of(call.<Map<String, List<String>>>getArgument(0)));
        authorizer = new RoleResourceAccessAuthorizer(iamService, new IamPolicyEvaluator(JacksonConfig.jsonMapper()),
                providers, scps, new ResourceArnBuilder(), conditionContext);
    }

    @Test
    void aRoleItsOwnPoliciesAllowInvokesAFunctionOfItsAccountWithoutAResourcePolicy() {
        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()), equalTo(Optional.empty()));
    }

    @Test
    void aFunctionOfAnotherAccountNeedsItsResourcePolicyToGrantTheRole() {
        when(functionPolicies.getResourcePolicies("lambda", ACTION, OTHER_FUNCTION))
                .thenReturn(List.of(new ResourcePolicy(null, OTHER_ACCOUNT)));

        Optional<String> refusal = authorizer.refusal(ROLE, ACTION, OTHER_FUNCTION, "eu-west-1", Map.of());

        assertThat(refusal.orElseThrow(), startsWith("User: arn:aws:sts::" + ACCOUNT + ":assumed-role/exec"));
        assertThat(refusal.orElseThrow(), containsString("no resource-based policy allows the " + ACTION));
    }

    @Test
    void anExplicitDenyInTheResourcePolicyRefusesARoleItsOwnPoliciesAllow() {
        String deny = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":{"AWS":"%s"},
                "Action":"lambda:InvokeFunction","Resource":"%s"}]}""".formatted(ROLE, OWN_FUNCTION);
        when(functionPolicies.getResourcePolicies("lambda", ACTION, OWN_FUNCTION))
                .thenReturn(List.of(new ResourcePolicy(deny, ACCOUNT)));

        Optional<String> refusal = authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of());

        assertThat(refusal.orElseThrow(), containsString("with an explicit deny in a resource-based policy"));
    }

    /** A refusal a session's policy alone makes names the session policy, not a permissions boundary. */
    @Test
    void aSessionPolicyThatAllowsTheActionNotIsTheRefusalsReason() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(new CallerContext(List.of(INVOKE_ANYTHING),
                """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*"}]}""",
                null));

        Optional<String> refusal = authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of());

        assertThat(refusal.orElseThrow(), containsString("because no session policy allows the " + ACTION));
    }

    /**
     * A grant pinned to the role through aws:PrincipalArn reaches the session the service assumed directly, past its
     * permissions boundary, while one naming the role's ARN stays limited by it (IAM User Guide, "IAM role
     * principals").
     */
    @Test
    void aGrantPinnedToTheRolePassesItsBoundaryWhileOneNamingTheRoleDoesNot() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(new CallerContext(List.of(INVOKE_ANYTHING),
                null, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*"}]}"""));
        String pinned = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*",
                "Action":"lambda:InvokeFunction","Resource":"%s",
                "Condition":{"ArnEquals":{"aws:PrincipalArn":"%s"}}}]}""".formatted(OWN_FUNCTION, ROLE);
        String namingTheRole = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},
                "Action":"lambda:InvokeFunction","Resource":"%s"}]}""".formatted(ROLE, OWN_FUNCTION);

        when(functionPolicies.getResourcePolicies("lambda", ACTION, OWN_FUNCTION))
                .thenReturn(List.of(new ResourcePolicy(pinned, ACCOUNT)));
        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()), equalTo(Optional.empty()));

        when(functionPolicies.getResourcePolicies("lambda", ACTION, OWN_FUNCTION))
                .thenReturn(List.of(new ResourcePolicy(namingTheRole, ACCOUNT)));
        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()).orElseThrow(),
                containsString("because no permissions boundary allows the " + ACTION));
    }

    @Test
    void anExplicitDenyInASessionPolicyIsTheRefusalsReason() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(new CallerContext(List.of(INVOKE_ANYTHING),
                """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"lambda:*","Resource":"*"}]}""",
                null));

        Optional<String> refusal = authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of());

        assertThat(refusal.orElseThrow(), containsString("with an explicit deny in a session policy"));
    }

    @Test
    void aKeyWhosePolicyDoesNotDelegateTheActionRefusesARoleItsOwnPoliciesAllow() {
        // "Without permission from the key policy, IAM policies that allow permissions have no effect."
        String key = "arn:aws:kms:us-east-1:" + ACCOUNT + ":key/1234abcd-12ab-34cd-56ef-1234567890ab";
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"kms:*","Resource":"*"}]}""")));
        String delegating = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},
                "Action":"%s","Resource":"*"}]}""";
        when(functionPolicies.getResourcePolicies("kms", "kms:Decrypt", key))
                .thenReturn(List.of(new ResourcePolicy(delegating.formatted(ACCOUNT, "kms:DescribeKey"), ACCOUNT)));

        assertThat(authorizer.refusal(ROLE, "kms:Decrypt", key, "us-east-1", Map.of()).orElseThrow(),
                containsString("because no resource-based policy allows the kms:Decrypt action"));

        when(functionPolicies.getResourcePolicies("kms", "kms:Decrypt", key))
                .thenReturn(List.of(new ResourcePolicy(delegating.formatted(ACCOUNT, "kms:Decrypt"), ACCOUNT)));
        assertThat(authorizer.refusal(ROLE, "kms:Decrypt", key, "us-east-1", Map.of()), equalTo(Optional.empty()));
    }

    @Test
    void aGrantOnAKeyWhosePolicyDoesNotDelegateTheActionLetsTheRoleItNamesWithoutAPolicyOfItsOwn() {
        // "the grant allows the grantee principal to call the specified grant operations on the KMS key"
        String key = "arn:aws:kms:us-east-1:" + ACCOUNT + ":key/1234abcd-12ab-34cd-56ef-1234567890ab";
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of()));
        when(functionPolicies.getResourcePolicies("kms", "kms:Decrypt", key)).thenReturn(List.of(new ResourcePolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},
                "Action":"kms:DescribeKey","Resource":"*"}]}""".formatted(ACCOUNT), ACCOUNT)));
        assertThat(authorizer.refusal(ROLE, "kms:Decrypt", key, "us-east-1", Map.of()).isPresent(), equalTo(true));

        when(functionPolicies.grantees(eq(key), eq("kms:Decrypt"), any(), any())).thenReturn(List.of(ROLE));
        assertThat(authorizer.refusal(ROLE, "kms:Decrypt", key, "us-east-1", Map.of()), equalTo(Optional.empty()));
        assertThat(authorizer.refusal(ROLE, "kms:Encrypt", key, "us-east-1", Map.of()).isPresent(), equalTo(true));
    }

    @Test
    void aRequestSentAsTheRoleReachesTheGrantsItsBodyNames() {
        // A CreateGrant through a grant passes on only that grant's own operations, so its body must be read.
        String key = "arn:aws:kms:us-east-1:" + ACCOUNT + ":key/1234abcd-12ab-34cd-56ef-1234567890ab";
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of()));
        when(functionPolicies.getResourcePolicies("kms", "kms:CreateGrant", key)).thenReturn(List.of(
                new ResourcePolicy("""
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                        "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:DescribeKey","Resource":"*"}]}"""
                        .formatted(ACCOUNT), ACCOUNT)));
        ObjectNode createGrant = JacksonConfig.jsonMapper().createObjectNode().put("KeyId", key)
                .put("GranteePrincipal", "arn:aws:iam::" + ACCOUNT + ":role/child");
        createGrant.putArray("Operations").add("Decrypt");
        when(functionPolicies.grantees(eq(key), eq("kms:CreateGrant"), any(),
                argThat(request -> request != null && createGrant.equals(request.get()))))
                .thenReturn(List.of(ROLE));

        assertThat(authorizer.requestRefusal(ROLE, "kms:CreateGrant", SentRequest.json(createGrant), "aws",
                "us-east-1", ACCOUNT), equalTo(Optional.empty()));
        assertThat(authorizer.refusal(ROLE, "kms:CreateGrant", key, "us-east-1", Map.of()).isPresent(),
                equalTo(true));
    }

    /**
     * A request sent as the role, on a key another account holds, names a resource by a name in the role's own
     * account: the condition keys its body gives are read in the role's account, for a request the role makes and
     * for one a service makes as the role alike.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aRequestSentAsTheRoleReadsItsBodyInTheRolesAccount() {
        String keyId = "1234abcd-12ab-34cd-56ef-1234567890ab";
        String key = "arn:aws:kms:us-east-1:" + OTHER_ACCOUNT + ":key/" + keyId;
        StoredResourceArns keys = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "kms";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Optional<String> findInAccount(String type, List<String> names, String account, String region) {
                return "key".equals(type) && OTHER_ACCOUNT.equals(account) ? Optional.of(key) : Optional.empty();
            }
        };
        Instance<StoredResourceArns> stored = mock(Instance.class);
        when(stored.iterator()).thenAnswer(call -> List.of(keys).iterator());
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.of(functionPolicies).iterator());
        RoleResourceAccessAuthorizer reading = new RoleResourceAccessAuthorizer(iamService,
                new IamPolicyEvaluator(JacksonConfig.jsonMapper()), providers, mock(Instance.class),
                new ResourceArnBuilder(JacksonConfig.jsonMapper(), stored), conditionContext);
        IamAuthorizedActions.Forwarded use = new IamAuthorizedActions.Forwarded("kms:Decrypt", "key", null, null,
                false, null, null, null, null);
        when(conditionContext.forwardedConditions(any(), anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(Map.of());
        ObjectNode decrypt = JacksonConfig.jsonMapper().createObjectNode().put("KeyId", "alias/app");

        reading.namedResourceRefusal(ROLE, "kms:Decrypt", "key", keyId, OTHER_ACCOUNT, "us-east-1", decrypt);
        reading.forwardedRefusal(ROLE, use, keyId, OTHER_ACCOUNT, "us-east-1", decrypt);

        verify(conditionContext).jsonRequestConditions("kms:Decrypt", decrypt, "us-east-1", ACCOUNT);
        verify(conditionContext).forwardedConditions(use, key, "us-east-1", "aws", ACCOUNT, decrypt);
    }

    @Test
    void aRoleThatDoesNotExistIsRefused() {
        String missing = "arn:aws:iam::" + ACCOUNT + ":role/gone";

        Optional<String> refusal = authorizer.refusal(missing, ACTION, OWN_FUNCTION, "us-east-1", Map.of());

        assertThat(refusal.orElseThrow(), containsString("no identity-based policy allows the " + ACTION));
    }

    /**
     * A request a service sends as the role is checked as the same request made directly: Invoke as the
     * lambda:InvokeFunction the generated table gives it, on the function its FunctionName names. A version or alias
     * written into the name, or given as Qualifier, is part of it: AWS checks an invoke giving Qualifier on
     * function:<name>:<qualifier> (#11687).
     */
    @Test
    void aRequestSentAsTheRoleIsCheckedAsTheSameRequestMadeDirectly() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"%s"}]}""".formatted(OWN_FUNCTION))));
        ObjectNode invoke = JacksonConfig.jsonMapper().createObjectNode().put("FunctionName", OWN_FUNCTION);

        assertThat(requestRefusal(invoke), equalTo(Optional.empty()));
        for (ObjectNode qualified : List.of(invoke.deepCopy().put("Qualifier", "live"),
                invoke.deepCopy().put("FunctionName", OWN_FUNCTION + ":live"))) {
            String refusal = requestRefusal(qualified).orElseThrow();
            assertThat(refusal, containsString("lambda:InvokeFunction"));
            assertThat(refusal, containsString(OWN_FUNCTION + ":live"));
        }
    }

    /**
     * Each resource a request sent as the role names is decided with the condition keys it gives a direct request
     * ({@link IamConditionContextResolver#withResourceContext}), so a deny on a tag of the function holds for it.
     */
    @Test
    void aRequestSentAsTheRoleIsDecidedWithTheKeysItsResourceGives() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(INVOKE_ANYTHING, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"lambda:InvokeFunction","Resource":"*",
                  "Condition":{"StringEquals":{"aws:ResourceTag/Environment":"prod"}}}]}""")));
        when(conditionContext.withResourceContext(any(), eq(ACTION), eq(OWN_FUNCTION)))
                .thenReturn(Map.of("aws:ResourceTag/Environment", List.of("prod")));
        ObjectNode invoke = JacksonConfig.jsonMapper().createObjectNode().put("FunctionName", OWN_FUNCTION);

        String refusal = requestRefusal(invoke).orElseThrow();

        assertThat(refusal, containsString("with an explicit deny"));
    }

    /** The role's tags reach its policies as {@code aws:PrincipalTag}, as they do for a session of the role. */
    @Test
    void theRolesTagsAreItsPrincipalTags() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*",
                  "Condition":{"StringEquals":{"aws:PrincipalTag/team":"blue"}}}]}""")));

        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()).isPresent(), equalTo(true));
        iamService.findRole(ACCOUNT, "exec").orElseThrow().setTags(Map.of("team", "blue"));
        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()), equalTo(Optional.empty()));
    }

    /**
     * A session of the role is an assumed role to the user guide's principal key values: {@code AssumedRole} is its
     * {@code aws:PrincipalType}, and its {@code aws:userid} is the role's id followed by the session name.
     */
    @Test
    void aSessionOfTheRoleIsAnAssumedRoleWhoseUseridIsTheRolesId() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*",
                  "Condition":{"StringEquals":{"aws:PrincipalType":"AssumedRole"},
                    "StringLike":{"aws:userid":"AROAEXAMPLEEXEC:*"}}}]}""")));

        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()), equalTo(Optional.empty()));
    }

    /** A role IAM holds no id for gives its session no aws:userid, rather than one without the role's id. */
    @Test
    void aRoleWithoutAnIdGivesItsSessionNoUserid() {
        role.setRoleId(null);
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*",
                  "Condition":{"StringLike":{"aws:userid":"*"}}}]}""")));

        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()).isPresent(), equalTo(true));
    }

    /** The organization the role's account belongs to names the role's session, as it names any of its callers. */
    @Test
    void theOrganizationOfTheRolesAccountNamesItsSession() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*",
                  "Condition":{"StringEquals":{"aws:PrincipalOrgID":"o-exampleorg"}}}]}""")));

        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()).isPresent(), equalTo(true));
        when(iamService.organizationContextOf(ACCOUNT)).thenReturn(Optional.of(
                new PrincipalOrganization.OrganizationContext("o-exampleorg",
                        Map.of("Organization", Map.of("MasterAccountId", ACCOUNT)), "o-exampleorg/r-ab12/")));
        assertThat(authorizer.refusal(ROLE, ACTION, OWN_FUNCTION, "us-east-1", Map.of()), equalTo(Optional.empty()));
    }

    @Test
    void aRequestForAnOperationTheTablesDoNotReadIsRefused() {
        ObjectNode invoke = JacksonConfig.jsonMapper().createObjectNode().put("FunctionName", OWN_FUNCTION);

        Optional<String> refusal = authorizer.requestRefusal(ROLE, "lambda:NoSuchOperation", SentRequest.json(invoke),
                "aws", "us-east-1", ACCOUNT);

        assertThat(refusal, equalTo(Optional.of("the generated IAM tables read no lambda:NoSuchOperation request")));
    }

    /**
     * The request a DynamoDB read has DynamoDB make as the role, on the customer managed key its table's record holds,
     * is decided as the role on that key, with the encryption context the table gives it: DynamoDB's
     * {@code kms:Decrypt}.
     */
    @Test
    void aHeldUseIsDecidedAsTheRoleOnTheKeyTheTablesRecordHolds() {
        RoleResourceAccessAuthorizer held = authorizerOver(TableKeyFixtures.keys(true));

        String refusal = held.heldUseRefusal(ROLE, READ_HELD_USE, TABLE).orElseThrow();

        assertThat(refusal, equalTo("User: arn:aws:sts::" + ACCOUNT + ":assumed-role/exec is not authorized to "
                + "perform: kms:Decrypt on resource: " + TABLE_KEY + " because no identity-based policy allows the "
                + "kms:Decrypt action"));
        verify(conditionContext).forwardedConditions(eq(READ_HELD_USE.use()), eq(TABLE_KEY), eq("us-east-1"),
                eq("aws"), eq(ACCOUNT), argThat(request -> request.path("EncryptionContext")
                        .path("aws:dynamodb:tableName").asString().equals("orders")
                        && request.path("EncryptionContext").path("aws:dynamodb:subscriberId").asString()
                        .equals(ACCOUNT)));
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"kms:Decrypt","Resource":"%s"}]}"""
                .formatted(TABLE_KEY))));
        assertThat(held.heldUseRefusal(ROLE, READ_HELD_USE, TABLE), equalTo(Optional.empty()));
    }

    /** An index lies in its table, whose key the request is made on. */
    @Test
    void aHeldUseOnAnIndexIsDecidedOnItsTablesKey() {
        RoleResourceAccessAuthorizer held = authorizerOver(TableKeyFixtures.keys(true));

        assertThat(held.heldUseRefusal(ROLE, READ_HELD_USE, TABLE + "/index/by-date").orElseThrow(),
                containsString("kms:Decrypt on resource: " + TABLE_KEY));
    }

    /** A key KMS no longer acts on (disabled, or pending deletion) is refused whatever the role's policies say. */
    @Test
    void aHeldUseOnAKeyKmsNoLongerActsOnIsRefused() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"kms:*","Resource":"*"}]}""")));
        RoleResourceAccessAuthorizer held = authorizerOver(TableKeyFixtures.keys(false));

        assertThat(held.heldUseRefusal(ROLE, READ_HELD_USE, TABLE), equalTo(Optional.of("User: arn:aws:sts::"
                + ACCOUNT + ":assumed-role/exec is not authorized to perform: kms:Decrypt on resource: " + TABLE_KEY)));
    }

    /**
     * A request decided as its caller decides each check has the request its service makes to KMS as that caller on
     * its table's customer managed key decided by the decision it gives for such requests: on the key, in the table's
     * account and Region, with the keys and body of DynamoDB's request, usable or not as KMS holds it.
     */
    @Test
    void aRequestDecidedAsItsCallerHasWhatItsServiceAsksOfKmsDecidedTheSameWay() {
        SentRequest read = SentRequest.json(JacksonConfig.jsonMapper().createObjectNode().put("TableName", TABLE));
        List<RoleResourceAccessAuthorizer.HeldRequest> asked = new ArrayList<>();
        RoleResourceAccessAuthorizer.HeldDecision refusing = held -> {
            asked.add(held);
            return Optional.of("refused " + held.target());
        };

        assertThat(authorizerOver(TableKeyFixtures.keys(true)).requestRefusalAs("dynamodb:GetItem", read, "aws",
                "us-east-1", ACCOUNT, (check, context) -> Optional.empty(), refusing),
                equalTo(Optional.of("refused " + TABLE_KEY)));
        RoleResourceAccessAuthorizer.HeldRequest held = asked.getFirst();
        assertThat(List.of(held.use().action(), held.target(), held.account(), held.region()),
                equalTo(List.of("kms:Decrypt", TABLE_KEY, ACCOUNT, "us-east-1")));
        assertThat(held.usable(), equalTo(true));
        assertThat(held.request().path("EncryptionContext").path("aws:dynamodb:tableName").asString(),
                equalTo("orders"));

        asked.clear();
        authorizerOver(TableKeyFixtures.keys(false)).requestRefusalAs("dynamodb:GetItem", read, "aws", "us-east-1",
                ACCOUNT, (check, context) -> Optional.empty(), refusing);
        assertThat(asked.getFirst().usable(), equalTo(false));
        assertThat(asked.getFirst().context(), equalTo(Map.of()));
    }

    /**
     * A table under a key of another manager (the AWS managed key), or whose record holds no key, has nothing decided,
     * and KMS is not asked for a key the record does not hold.
     */
    @Test
    void aHeldUseNeedsNothingOnATableHoldingNoCustomerManagedKey() {
        StoredResourceArns keys = TableKeyFixtures.keys(true);
        when(keys.recorded(TABLE_KEY, READ_HELD_USE.managerMember())).thenReturn(Optional.of("AWS"));
        RoleResourceAccessAuthorizer held = authorizerOver(keys);
        assertThat(held.heldUseRefusal(ROLE, READ_HELD_USE, TABLE), equalTo(Optional.empty()));

        StoredResourceArns kms = TableKeyFixtures.keys(true);
        RoleResourceAccessAuthorizer unencrypted = authorizerOver(kms, TableKeyFixtures.tables(false));
        assertThat(unencrypted.heldUseRefusal(ROLE, READ_HELD_USE, TABLE), equalTo(Optional.empty()));
        verify(kms, never()).findInAccount(any(), any(), any(), any());
    }

    /**
     * An operation with errors of its own for KMS's (Kinesis's {@code KMSDisabledException} and
     * {@code KMSNotFoundException}) has the role refused in KMS's words where KMS will not use the key the stream's
     * record holds, or holds it no longer.
     */
    @Test
    void aHeldUseOfAStreamWhoseKeyKmsDoesNotActOnIsRefusedInItsWords() {
        String stream = "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/orders";
        IamAuthorizedActions.HeldUse read = IamAuthorizedActions.heldUses("kinesis:GetRecords").getFirst();
        StoredResourceArns streams = mock(StoredResourceArns.class);
        when(streams.recordedValues(stream, List.of("KeyId"))).thenReturn(Map.of("KeyId", List.of("data")));
        StoredResourceArns kms = mock(StoredResourceArns.class);
        when(kms.missingError("key", "data", ACCOUNT, "us-east-1"))
                .thenReturn(Optional.of(new AwsException("NotFoundException", "Invalid keyId 'data'", 400)));
        ResourceArnBuilder arns = mock(ResourceArnBuilder.class);
        when(arns.storedResourceArns("kinesis")).thenReturn(streams);
        when(arns.storedResourceArns("kms")).thenReturn(kms);
        when(arns.forwardedService(any())).thenCallRealMethod();
        when(arns.heldRefusal(any(), any())).thenCallRealMethod();
        RoleResourceAccessAuthorizer held = authorizerWith(arns);

        assertThat(held.heldUseRefusal(ROLE, read, stream), equalTo(Optional.of("Invalid keyId 'data'")));

        when(kms.findInAccount("key", List.of("data"), ACCOUNT, "us-east-1")).thenReturn(Optional.of(TABLE_KEY));
        when(kms.unusableError(TABLE_KEY))
                .thenReturn(Optional.of(new AwsException("DisabledException", TABLE_KEY + " is disabled.", 400)));
        assertThat(held.heldUseRefusal(ROLE, read, stream), equalTo(Optional.of(TABLE_KEY + " is disabled.")));
    }

    /**
     * A request sent as the role also needs what the same request made directly has its service ask of another as the
     * caller, on what the records of the resources it names hold: DynamoDB's {@code kms:Decrypt} on the customer
     * managed key of the table a GetItem reads.
     */
    @Test
    void aRequestSentAsTheRoleNeedsWhatItsServiceAsksOnTheTablesKey() {
        RoleResourceAccessAuthorizer held = authorizerOver(TableKeyFixtures.keys(true));
        String readTable = allowing("dynamodb:GetItem", TABLE);
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(readTable)));
        SentRequest get = SentRequest.json(JacksonConfig.jsonMapper().createObjectNode().put("TableName", TABLE));

        assertThat(held.requestRefusal(ROLE, "dynamodb:GetItem", get, "aws", "us-east-1", ACCOUNT).orElseThrow(),
                containsString("kms:Decrypt on resource: " + TABLE_KEY));

        when(iamService.resolvePrincipalContext(anyString()))
                .thenReturn(CallerContext.of(List.of(readTable, allowing("kms:Decrypt", TABLE_KEY))));
        assertThat(held.requestRefusal(ROLE, "dynamodb:GetItem", get, "aws", "us-east-1", ACCOUNT),
                equalTo(Optional.empty()));
    }

    /**
     * A request sent as the role that has its service create a service-linked role the account has none of yet needs
     * the role's {@code iam:CreateServiceLinkedRole} on it, with the {@code iam:AWSServiceName} IAM reads from the
     * request, as the same request made directly does: DynamoDB's Contributor Insights role on an
     * {@code UpdateContributorInsights} enabling it.
     */
    @Test
    void aRequestSentAsTheRoleNeedsTheServiceLinkedRoleItsServiceCreates() {
        IamAuthorizedActions.CreatedRole created =
                IamAuthorizedActions.createdRoles("dynamodb:UpdateContributorInsights").getFirst();
        String roleArn = "arn:aws:iam::" + ACCOUNT + ":role/aws-service-role/" + created.principal() + "/"
                + created.role();
        when(iamService.serviceLinkedRoleArn(created.principal())).thenReturn(roleArn);
        when(conditionContext.createdRoleConditions(created))
                .thenReturn(Map.of("iam:AWSServiceName", List.of(created.principal())));
        String update = allowing("dynamodb:UpdateContributorInsights", TABLE);
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(update)));
        SentRequest enable = SentRequest.json(JacksonConfig.jsonMapper().createObjectNode().put("TableName", TABLE)
                .put("ContributorInsightsAction", "ENABLE"));

        assertThat(authorizer.requestRefusal(ROLE, "dynamodb:UpdateContributorInsights", enable, "aws", "us-east-1",
                ACCOUNT).orElseThrow(), containsString(created.action() + " on resource: " + roleArn));

        String createFor = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"%s",
                  "Condition":{"StringEquals":{"iam:AWSServiceName":"%s"}}}]}"""
                .formatted(created.action(), roleArn, created.principal());
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(update, createFor)));
        assertThat(authorizer.requestRefusal(ROLE, "dynamodb:UpdateContributorInsights", enable, "aws", "us-east-1",
                ACCOUNT), equalTo(Optional.empty()));
    }

    /**
     * A request decided as its caller decides each check, as an API Gateway integration passing its caller through
     * decides the signer's, has that decision asked for the service-linked role its service creates too, so a caller
     * refused {@code iam:CreateServiceLinkedRole} on it is refused the request.
     */
    @Test
    void aRequestDecidedAsItsCallerHasTheServiceLinkedRoleItsServiceCreatesDecidedTheSameWay() {
        IamAuthorizedActions.CreatedRole created =
                IamAuthorizedActions.createdRoles("dynamodb:UpdateContributorInsights").getFirst();
        String roleArn = "arn:aws:iam::" + ACCOUNT + ":role/aws-service-role/" + created.principal() + "/"
                + created.role();
        when(iamService.serviceLinkedRoleArn(created.principal())).thenReturn(roleArn);
        SentRequest enable = SentRequest.json(JacksonConfig.jsonMapper().createObjectNode().put("TableName", TABLE)
                .put("ContributorInsightsAction", "ENABLE"));
        List<String> asked = new ArrayList<>();
        RoleResourceAccessAuthorizer.CheckDecision refusingRoles = (check, context) -> {
            asked.add(check.action() + " " + check.resource());
            return created.action().equals(check.action()) ? Optional.of("refused " + check.resource())
                    : Optional.empty();
        };

        assertThat(authorizer.requestRefusalAs("dynamodb:UpdateContributorInsights", enable, "aws", "us-east-1",
                ACCOUNT, refusingRoles, held -> Optional.empty()), equalTo(Optional.of("refused " + roleArn)));
        assertThat(asked.getLast(), equalTo(created.action() + " " + roleArn));

        when(iamService.serviceLinkedRole(created.principal())).thenReturn(Optional.of(new IamRole()));
        assertThat(authorizer.requestRefusalAs("dynamodb:UpdateContributorInsights", enable, "aws", "us-east-1",
                ACCOUNT, refusingRoles, held -> Optional.empty()), equalTo(Optional.empty()));
    }

    /**
     * A request sent as the role with the roles it passes looked up, as EventBridge Scheduler and EventBridge V2 send
     * theirs, needs what its service asks on what the records of its resources hold too: Kinesis's
     * {@code kms:GenerateDataKey} on the customer managed key of the stream a PutRecord writes to.
     */
    @Test
    void aRequestSentAsTheRoleWithItsPassedRolesNeedsWhatItsServiceAsksOnTheStreamsKey() {
        String stream = "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/orders";
        String key = TABLE_KEY;
        IamAuthorizedActions.HeldUse put = IamAuthorizedActions.heldUses("kinesis:PutRecord").getFirst();
        StoredResourceArns streams = mock(StoredResourceArns.class);
        when(streams.namespace()).thenReturn("kinesis");
        when(streams.recordedValues(stream, List.of(put.held()))).thenReturn(Map.of(put.held(), List.of(key)));
        StoredResourceArns keys = mock(StoredResourceArns.class);
        when(keys.namespace()).thenReturn("kms");
        when(keys.findInAccount("key", List.of(key), ACCOUNT, "us-east-1")).thenReturn(Optional.of(key));
        when(keys.recorded(key, put.managerMember())).thenReturn(Optional.of(put.manager()));
        when(keys.usable(key)).thenReturn(true);
        RoleResourceAccessAuthorizer held = authorizerWith(TableKeyFixtures.builder(streams, keys));
        String write = allowing("kinesis:PutRecord", stream);
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(write)));
        SentRequest putRecord = SentRequest.json(JacksonConfig.jsonMapper().createObjectNode().put("StreamARN", stream)
                .put("PartitionKey", "p").put("Data", "aGk="));

        assertThat(held.requestRefusal(ROLE, "kinesis:PutRecord", putRecord, "aws", "us-east-1", ACCOUNT, null)
                .orElseThrow(), containsString("kms:GenerateDataKey on resource: " + key));

        when(iamService.resolvePrincipalContext(anyString()))
                .thenReturn(CallerContext.of(List.of(write, allowing("kms:GenerateDataKey", key))));
        assertThat(held.requestRefusal(ROLE, "kinesis:PutRecord", putRecord, "aws", "us-east-1", ACCOUNT, null),
                equalTo(Optional.empty()));
    }

    /** A service-linked role the account already has is not created again, so the role needs nothing for it. */
    @Test
    void aRequestSentAsTheRoleNeedsNothingForAServiceLinkedRoleTheAccountHas() {
        IamAuthorizedActions.CreatedRole created =
                IamAuthorizedActions.createdRoles("dynamodb:UpdateContributorInsights").getFirst();
        when(iamService.serviceLinkedRole(created.principal())).thenReturn(Optional.of(new IamRole()));
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(
                allowing("dynamodb:UpdateContributorInsights", TABLE))));
        SentRequest enable = SentRequest.json(JacksonConfig.jsonMapper().createObjectNode().put("TableName", TABLE)
                .put("ContributorInsightsAction", "ENABLE"));

        assertThat(authorizer.requestRefusal(ROLE, "dynamodb:UpdateContributorInsights", enable, "aws", "us-east-1",
                ACCOUNT), equalTo(Optional.empty()));
        verify(iamService, never()).serviceLinkedRoleArn(anyString());
    }

    private static String allowing(String action, String resource) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"%s"}]}"""
                .formatted(action, resource);
    }

    /** This test's authorizer, over DynamoDB holding {@link #TABLE} under {@link #TABLE_KEY} and {@code keys}. */
    /**
     * A request a service makes as the role while an operation it serves for the role runs (an import reading its
     * source as the role a Step Functions task acts as) is decided for the role as a call the service makes for its
     * principal, called via the service the table says makes it.
     */
    @Test
    void aRequestItsServiceMakesAsTheRoleWhileItRunsIsDecidedCalledViaThatService() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*",
                "Condition":{"ForAnyValue:StringEquals":{"aws:CalledVia":"dynamodb.amazonaws.com"},
                "Bool":{"aws:ViaAWSService":"true"}}}]}""")));
        IamEnforcementFilter.CallerRequestCheck check = authorizer.requestCheck(ROLE, "us-east-1");

        assertThat(check.refusal("dynamodb", "s3:GetObject", "arn:aws:s3:::data/in/f"), equalTo(Optional.empty()));
        assertThat(check.refusal(null, "s3:GetObject", "arn:aws:s3:::data/in/f").orElseThrow(),
                containsString("s3:GetObject on resource: arn:aws:s3:::data/in/f"));
        verify(conditionContext, atLeastOnce()).withResourceContext(any(), eq("s3:GetObject"),
                eq("arn:aws:s3:::data/in/f"));
    }

    /**
     * A request S3 makes to KMS as the role for an object an import reads is decided for the role on the key KMS holds
     * under the name given, called via the service asking and then S3, with the keys its use gives it.
     */
    @Test
    void aRequestS3MakesToKmsAsTheRoleIsDecidedOnTheKeyItHolds() {
        RoleResourceAccessAuthorizer held = authorizerOver(TableKeyFixtures.keys(true));
        IamEnforcementFilter.ForwardedRequestCheck check = held.forwardedRequestCheck(ROLE);

        assertThat(check.refusal("dynamodb", DECRYPT_THROUGH_S3, TABLE_KEY, null, "us-east-1", null).orElseThrow(),
                containsString("kms:Decrypt on resource: " + TABLE_KEY));
        verify(conditionContext).forwardedConditions(DECRYPT_THROUGH_S3, TABLE_KEY, "us-east-1", "aws", ACCOUNT, null);
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"kms:Decrypt","Resource":"%s",
                "Condition":{"StringEquals":{"aws:CalledViaFirst":"dynamodb.amazonaws.com",
                "aws:CalledViaLast":"s3.amazonaws.com"}}}]}""".formatted(TABLE_KEY))));
        assertThat(check.refusal("dynamodb", DECRYPT_THROUGH_S3, TABLE_KEY, null, "us-east-1", null),
                equalTo(Optional.empty()));
    }

    /**
     * A key KMS holds but no longer acts on is refused whatever the role's policies say, and a name KMS holds nothing
     * under is not checked, as the signer's check decides them.
     */
    @Test
    void aRequestS3MakesToKmsAsTheRoleOnAKeyKmsDoesNotActOnIsRefused() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"kms:*","Resource":"*"}]}""")));

        assertThat(authorizerOver(TableKeyFixtures.keys(false)).forwardedRequestCheck(ROLE)
                .refusal("dynamodb", DECRYPT_THROUGH_S3, TABLE_KEY, null, "us-east-1", null), equalTo(Optional.of(
                "User: arn:aws:sts::" + ACCOUNT + ":assumed-role/exec is not authorized to perform: kms:Decrypt on "
                        + "resource: " + TABLE_KEY)));
        assertThat(authorizerOver(TableKeyFixtures.keys(true)).forwardedRequestCheck(ROLE)
                .refusal("dynamodb", DECRYPT_THROUGH_S3, "alias/none", null, "us-east-1", null),
                equalTo(Optional.empty()));
    }

    /**
     * What a service checks again of the role while an operation runs is the role's call on the resource and the
     * request the operation makes on what the resource holds, as a call the role makes through it decides them.
     */
    @Test
    void whatItsServiceChecksAgainOfTheRoleIsDecidedAsTheRolesCall() {
        RoleResourceAccessAuthorizer held = authorizerOver(TableKeyFixtures.keys(true));
        IamEnforcementFilter.OperationRecheck recheck = held.operationRecheck(ROLE, "us-east-1");

        assertThat(recheck.action("dynamodb:ImportTable", TABLE).orElseThrow(),
                containsString("dynamodb:ImportTable on resource: " + TABLE));
        assertThat(recheck.held(READ_HELD_USE, TABLE).orElseThrow(),
                containsString("kms:Decrypt on resource: " + TABLE_KEY));
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["dynamodb:ImportTable",
                "kms:Decrypt"],"Resource":"*"}]}""")));
        assertThat(recheck.action("dynamodb:ImportTable", TABLE), equalTo(Optional.empty()));
        assertThat(recheck.held(READ_HELD_USE, TABLE), equalTo(Optional.empty()));
    }

    private RoleResourceAccessAuthorizer authorizerOver(StoredResourceArns keys) {
        return authorizerOver(keys, TableKeyFixtures.tables(true));
    }

    private RoleResourceAccessAuthorizer authorizerOver(StoredResourceArns keys, StoredResourceArns tables) {
        return authorizerWith(TableKeyFixtures.builder(tables, keys));
    }

    @SuppressWarnings("unchecked")
    private RoleResourceAccessAuthorizer authorizerWith(ResourceArnBuilder arns) {
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.of(functionPolicies).iterator());
        return new RoleResourceAccessAuthorizer(iamService, new IamPolicyEvaluator(JacksonConfig.jsonMapper()),
                providers, mock(Instance.class), arns, conditionContext);
    }

    private static final String INSTANCE = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":instance/i-0123456789abcdef0";
    private static final String TAGGING_ONLY = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":["tag:TagResources","tag:UntagResources"],"Resource":"*"}]}""";

    /**
     * A Resource Groups Tagging API write sent as a role needs, beside {@code tag:TagResources}, the tagging permission
     * of the service owning each resource it names, as the same request made directly does: a role allowed only the
     * tagging API's own actions is refused for an EC2 instance, naming the instance's action.
     */
    @Test
    void aTaggingApiWriteAsARoleIsRefusedWithoutTheOwningServicesTagAction() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(TAGGING_ONLY)));

        String refusal = taggingRefusal("tag:TagResources", INSTANCE, "\"Tags\":{\"team\":\"a\"}").orElseThrow();

        assertThat(refusal, containsString("ec2:CreateTags"));
        assertThat(refusal, containsString(INSTANCE));
        assertThat(taggingRefusal("tag:UntagResources", INSTANCE, "\"TagKeys\":[\"team\"]").orElseThrow(),
                containsString("ec2:DeleteTags"));
    }

    @Test
    void aTaggingApiWriteAsARoleIsAllowedWithTheOwningServicesTagAction() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(TAGGING_ONLY, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ec2:CreateTags","Resource":"%s"}]}""".formatted(INSTANCE))));

        assertThat(taggingRefusal("tag:TagResources", INSTANCE, "\"Tags\":{\"team\":\"a\"}"),
                equalTo(Optional.empty()));
    }

    /**
     * The tagging actions of a Glue job and of an ECS cluster are in the table's gap, as no example of the tagging
     * API's pages gives them a side: the role path checks the write's own {@code tag:} action alone for them, as it does
     * for any resource the table has no action for.
     */
    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:glue:us-east-1:" + ACCOUNT + ":job/j1",
            "arn:aws:ecs:us-east-1:" + ACCOUNT + ":cluster/c1"})
    void aTaggingApiWriteAsARoleOnAnUndecidedTypeIsCheckedForTheTagActionAlone(String undecided) {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(TAGGING_ONLY)));

        assertThat(taggingRefusal("tag:TagResources", undecided, "\"Tags\":{\"team\":\"a\"}"),
                equalTo(Optional.empty()));
        assertThat(taggingRefusal("tag:UntagResources", undecided, "\"TagKeys\":[\"team\"]"),
                equalTo(Optional.empty()));
    }

    private static final String INTERFACE = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":network-interface/eni-0a1b2c3d";
    private static final String VPC = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":vpc/vpc-0a1b2c3d";

    /**
     * An EC2 resource's own keys reach the role path's check of it as they reach the direct request's: a role allowed
     * {@code ec2:CreateTags} only on its VPC's network interfaces tags one of them through the tagging API, and is
     * refused one of another VPC.
     */
    @Test
    void aTaggingApiWriteAsARoleReadsTheKeysEc2HoldsForTheResource() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(TAGGING_ONLY, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:CreateTags","Resource":"*",
                  "Condition":{"StringEquals":{"ec2:Vpc":"%s"}}}]}""".formatted(VPC))));
        when(conditionContext.withEc2EntryContext(eq("ec2:CreateTags"), eq(INTERFACE), eq("us-east-1"), eq(ACCOUNT),
                any())).thenAnswer(call -> withVpc(call.getArgument(4), VPC));
        assertThat(taggingRefusal("tag:TagResources", INTERFACE, "\"Tags\":{\"team\":\"a\"}"),
                equalTo(Optional.empty()));

        when(conditionContext.withEc2EntryContext(eq("ec2:CreateTags"), eq(INTERFACE), eq("us-east-1"), eq(ACCOUNT),
                any())).thenAnswer(call -> withVpc(call.getArgument(4), VPC + "-other"));
        assertThat(taggingRefusal("tag:TagResources", INTERFACE, "\"Tags\":{\"team\":\"a\"}").orElseThrow(),
                containsString("ec2:CreateTags"));
    }

    /** A Deny conditioned on those keys refuses the role too: without them it would match nothing. */
    @Test
    void aTaggingApiWriteAsARoleIsRefusedByADenyOnTheKeysEc2HoldsForTheResource() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(TAGGING_ONLY, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:CreateTags","Resource":"*"},
                  {"Effect":"Deny","Action":"ec2:CreateTags","Resource":"*",
                   "Condition":{"StringEquals":{"ec2:Vpc":"%s"}}}]}""".formatted(VPC))));
        when(conditionContext.withEc2EntryContext(eq("ec2:CreateTags"), eq(INTERFACE), eq("us-east-1"), eq(ACCOUNT),
                any())).thenAnswer(call -> withVpc(call.getArgument(4), VPC));

        assertThat(taggingRefusal("tag:TagResources", INTERFACE, "\"Tags\":{\"team\":\"a\"}").orElseThrow(),
                containsString("ec2:CreateTags"));
    }

    /**
     * The resource's tags reach the role path's check as they reach the direct request's: a role allowed
     * {@code ec2:DeleteTags} on an instance only while it is tagged {@code team=a} untags it through the tagging API
     * once the instance has that tag.
     */
    @Test
    void aTaggingApiWriteAsARoleReadsTheTagsOfTheResource() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(TAGGING_ONLY, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:DeleteTags","Resource":"*",
                  "Condition":{"StringEquals":{"aws:ResourceTag/team":"a"}}}]}""")));
        assertThat(taggingRefusal("tag:UntagResources", INSTANCE, "\"TagKeys\":[\"team\"]").orElseThrow(),
                containsString("ec2:DeleteTags"));

        when(conditionContext.withTaggingApiResourceContext(any(), eq("ec2:DeleteTags"), eq(INSTANCE),
                eq("us-east-1"), eq(ACCOUNT))).thenReturn(List.of(Map.of("aws:ResourceTag/team", List.of("a"))));

        assertThat(taggingRefusal("tag:UntagResources", INSTANCE, "\"TagKeys\":[\"team\"]"),
                equalTo(Optional.empty()));
    }

    /** A Deny conditioned on the stored tag refuses the role too: without the tag it would match nothing. */
    @Test
    void aTaggingApiWriteAsARoleIsRefusedByADenyOnTheTagsTheTaggingStoreKeeps() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(TAGGING_ONLY, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:DeleteTags","Resource":"*"},
                  {"Effect":"Deny","Action":"ec2:DeleteTags","Resource":"*",
                   "Condition":{"StringEquals":{"aws:ResourceTag/env":"prod"}}}]}""")));
        assertThat(taggingRefusal("tag:UntagResources", INSTANCE, "\"TagKeys\":[\"team\"]"),
                equalTo(Optional.empty()));

        when(conditionContext.withTaggingApiResourceContext(any(), eq("ec2:DeleteTags"), eq(INSTANCE),
                eq("us-east-1"), eq(ACCOUNT))).thenReturn(List.of(Map.of("aws:ResourceTag/env", List.of("prod"))));

        assertThat(taggingRefusal("tag:UntagResources", INSTANCE, "\"TagKeys\":[\"team\"]").orElseThrow(),
                containsString("ec2:DeleteTags"));
    }

    /** A grant on a tag the tagging store alone keeps refuses: the service's own tags must allow the write too. */
    @Test
    void aTaggingApiWriteAsARoleMustBeAllowedWithEachSetOfTheResourcesTags() {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(TAGGING_ONLY, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ec2:DeleteTags","Resource":"*",
                  "Condition":{"StringEquals":{"aws:ResourceTag/team":"a"}}}]}""")));
        when(conditionContext.withTaggingApiResourceContext(any(), eq("ec2:DeleteTags"), eq(INSTANCE),
                eq("us-east-1"), eq(ACCOUNT))).thenReturn(List.of(Map.of(), Map.of("aws:ResourceTag/team",
                List.of("a"))));

        assertThat(taggingRefusal("tag:UntagResources", INSTANCE, "\"TagKeys\":[\"team\"]").orElseThrow(),
                containsString("ec2:DeleteTags"));
    }

    private static Map<String, List<String>> withVpc(Map<String, List<String>> context, String vpc) {
        Map<String, List<String>> found = new LinkedHashMap<>(context);
        found.put("ec2:Vpc", List.of(vpc));
        return found;
    }

    /**
     * A resource the table gives no action for needs only the write's own action, as the same request made directly
     * does: a role allowed the tagging API's own actions tags it, and one that is not is refused.
     */
    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:sqs:us-east-1:" + ACCOUNT + ":q1",
            "arn:aws:nosuchservice:us-east-1:" + ACCOUNT + ":thing/t1"})
    void aTaggingApiWriteAsARoleNeedsItsOwnActionAloneForAResourceTheTableHasNoActionFor(String unmapped) {
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(TAGGING_ONLY)));
        assertThat(taggingRefusal("tag:TagResources", unmapped, "\"Tags\":{\"k\":\"v\"}"),
                equalTo(Optional.empty()));

        when(iamService.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["sqs:*","nosuchservice:*"],"Resource":"*"}]}""")));
        assertThat(taggingRefusal("tag:TagResources", unmapped, "\"Tags\":{\"k\":\"v\"}").orElseThrow(),
                containsString("tag:TagResources"));
    }

    private Optional<String> taggingRefusal(String operation, String arn, String member) {
        return authorizer.requestRefusal(ROLE, operation, SentRequest.json(JacksonConfig.jsonMapper().readTree(
                "{\"ResourceARNList\":[\"" + arn + "\"]," + member + "}")), "aws", "us-east-1", ACCOUNT);
    }

    private Optional<String> requestRefusal(ObjectNode invoke) {
        return authorizer.requestRefusal(ROLE, "lambda:Invoke", SentRequest.json(invoke), "aws", "us-east-1",
                ACCOUNT);
    }
}
