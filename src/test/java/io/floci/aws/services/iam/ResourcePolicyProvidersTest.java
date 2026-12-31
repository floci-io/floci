package io.floci.aws.services.iam;

import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class ResourcePolicyProvidersTest {

    private static final String ACCOUNT = "111122223333";
    private static final String KEY = "arn:aws:kms:us-east-1:" + ACCOUNT + ":key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/App";
    private static final RequestPrincipal SESSION =
            RequestPrincipal.roleSession("arn:aws:sts::" + ACCOUNT + ":assumed-role/App/s", ROLE);
    private static final String POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

    private final IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
    private ResourcePolicyProvider kms;
    private Instance<ResourcePolicyProvider> providers;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        kms = mock(ResourcePolicyProvider.class);
        providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.of(kms).iterator());
    }

    @Test
    void aGrantNamingTheCallersRoleAllowsTheRequestAndOneNamingItsAccountDelegatesToItsPolicies() {
        when(kms.grantees(KEY, "kms:Decrypt", Map.of(), null)).thenReturn(List.of(ROLE));
        assertEquals(ResourcePolicyDecision.GRANT, granted(ResourcePolicyDecision.MISSING_REQUIRED_ALLOW, KEY));

        when(kms.grantees(KEY, "kms:Decrypt", Map.of(), null)).thenReturn(List.of("arn:aws:iam::" + ACCOUNT + ":root"));
        assertEquals(ResourcePolicyDecision.ALLOW_ACCOUNT, granted(ResourcePolicyDecision.MISSING_REQUIRED_ALLOW, KEY));
        // A key policy naming the caller already grants more than its account.
        assertEquals(ResourcePolicyDecision.ALLOW, granted(ResourcePolicyDecision.ALLOW, KEY));

        when(kms.grantees(KEY, "kms:Decrypt", Map.of(), null))
                .thenReturn(List.of("arn:aws:iam::" + ACCOUNT + ":role/Other"));
        assertEquals(ResourcePolicyDecision.MISSING_REQUIRED_ALLOW,
                granted(ResourcePolicyDecision.MISSING_REQUIRED_ALLOW, KEY));
    }

    @Test
    void aKeyPolicyNamingAnIamUserOfTheKeysAccountKeepsItsBoundaryExemptionBesideAGrant() {
        String alice = "arn:aws:iam::" + ACCOUNT + ":user/alice";
        String otherKey = "arn:aws:kms:us-east-1:444455556666:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        when(kms.grantees(anyString(), anyString(), any(), any())).thenReturn(List.of(alice));

        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT, ResourcePolicyProviders.withGrants(providers,
                evaluator, ResourcePolicyDecision.ALLOW_DIRECT, RequestPrincipal.iam(alice), "kms:Decrypt",
                KEY, Map.of(), null));
        // Across accounts the key policy needs the caller's own policies too, and a grant does not.
        assertEquals(ResourcePolicyDecision.GRANT, ResourcePolicyProviders.withGrants(providers, evaluator,
                ResourcePolicyDecision.ALLOW_DIRECT, RequestPrincipal.iam(alice), "kms:Decrypt", otherKey,
                Map.of(), null));
    }

    @Test
    void noGrantOverridesAnExplicitDenyOrDecidesAResourceWhoseGrantsAllowNothing() {
        when(kms.grantees(anyString(), anyString(), any(), any())).thenReturn(List.of(ROLE));

        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, granted(ResourcePolicyDecision.EXPLICIT_DENY, KEY));
        assertEquals(ResourcePolicyDecision.NEUTRAL,
                granted(ResourcePolicyDecision.NEUTRAL, "arn:aws:sqs:us-east-1:" + ACCOUNT + ":queue"));
        assertEquals(ResourcePolicyDecision.NEUTRAL,
                granted(ResourcePolicyDecision.NEUTRAL, "arn:aws:kms:us-east-1:" + ACCOUNT + ":alias/app"));
        verify(kms, never()).grantees(anyString(), anyString(), any(), any());
    }

    @Test
    void aSettingRefusingTheCallersAccountIsAnExplicitDenyNoGrantOrPolicyAllowOverrides() {
        String other = "444455556666";
        String queue = "arn:aws:sqs:us-east-1:" + ACCOUNT + ":queue";
        when(kms.grantees(anyString(), anyString(), any(), any())).thenReturn(List.of(ROLE));
        when(kms.refuses(KEY, "kms:Decrypt", other)).thenReturn(true);

        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, ResourcePolicyProviders.withGrants(providers, evaluator,
                ResourcePolicyDecision.ALLOW, SESSION, "kms:Decrypt", KEY, callerIn(other), null));
        assertEquals(ResourcePolicyDecision.NEUTRAL, ResourcePolicyProviders.withGrants(providers, evaluator,
                ResourcePolicyDecision.NEUTRAL, SESSION, "kms:Decrypt", queue, callerIn(ACCOUNT), null));
        // A request whose context names no caller account is never asked about.
        granted(ResourcePolicyDecision.ALLOW, KEY);
        verify(kms, never()).refuses(anyString(), anyString(), isNull());
    }

    @Test
    void aRequestNamingNoResourceIsDecidedByTheGrantItNamesInANamespaceWithGrantsOnly() {
        when(kms.grantees("*", "kms:RetireGrant", Map.of(), null)).thenReturn(List.of(ROLE));

        assertEquals(ResourcePolicyDecision.GRANT, ResourcePolicyProviders.withGrants(providers, evaluator,
                ResourcePolicyDecision.NEUTRAL, SESSION, "kms:RetireGrant", "*", Map.of(), null));
        assertEquals(ResourcePolicyDecision.NEUTRAL, ResourcePolicyProviders.withGrants(providers, evaluator,
                ResourcePolicyDecision.NEUTRAL, SESSION, "sqs:ListQueues", "*", Map.of(), null));
        verify(kms, never()).grantees("*", "sqs:ListQueues", Map.of(), null);
    }

    @Test
    void aPermissionTheKeyPolicyDoesNotGiveIsDecidedWithoutItTheAccountStillTheKeys() {
        // "The kms:RetireGrant permission is not effective in a key policy or resource control policy."
        when(kms.getResourcePolicies("kms", "kms:RetireGrant", KEY)).thenReturn(List.of(new ResourcePolicy(POLICY,
                ACCOUNT)));
        when(kms.getResourcePolicies("kms", "kms:RevokeGrant", KEY)).thenReturn(List.of(new ResourcePolicy(POLICY,
                ACCOUNT)));

        ResourcePolicy retiring = ResourcePolicyProviders.policiesFor(providers, "kms", "kms:RetireGrant", KEY)
                .getFirst();
        assertNull(retiring.policyDocument());
        assertEquals(ACCOUNT, retiring.ownerAccountId());
        assertEquals(POLICY, ResourcePolicyProviders.policiesFor(providers, "kms", "kms:RevokeGrant", KEY).getFirst()
                .policyDocument());
    }

    @Test
    void aResourceIsInTheRegionItsArnNamesElseInTheOneAProviderKeepsForIt() {
        String key = "arn:aws:kms:us-west-2:" + ACCOUNT + ":key/k";
        when(kms.resourceRegion("s3", "arn:aws:s3:::bucket/key")).thenReturn("eu-west-1");

        assertEquals("us-west-2", ResourcePolicyProviders.resourceRegion(providers, "kms", key));
        assertEquals("eu-west-1", ResourcePolicyProviders.resourceRegion(providers, "s3", "arn:aws:s3:::bucket/key"));
        assertNull(ResourcePolicyProviders.resourceRegion(providers, "s3", "*"));
        verify(kms, never()).resourceRegion("kms", key);
    }

    @Test
    void eachGrantCheckLooksUpProvidersOnceAndChecksEveryRefusalBeforeReadingGrants() {
        ResourcePolicyProvider second = mock(ResourcePolicyProvider.class);
        when(providers.iterator()).thenAnswer(call -> List.of(kms, second).iterator());
        Map<String, List<String>> context = callerIn(ACCOUNT);
        when(kms.grantees(KEY, "kms:Decrypt", context, null)).thenReturn(List.of(ROLE));
        when(second.refuses(KEY, "kms:Decrypt", ACCOUNT)).thenReturn(false, true);

        assertEquals(ResourcePolicyDecision.GRANT, ResourcePolicyProviders.withGrants(providers, evaluator,
                ResourcePolicyDecision.NEUTRAL, SESSION, "kms:Decrypt", KEY, context, null));
        verify(providers).iterator();

        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, ResourcePolicyProviders.withGrants(providers, evaluator,
                ResourcePolicyDecision.NEUTRAL, SESSION, "kms:Decrypt", KEY, context, null));
        verify(providers, times(2)).iterator();

        InOrder order = inOrder(kms, second);
        order.verify(kms).refuses(KEY, "kms:Decrypt", ACCOUNT);
        order.verify(second).refuses(KEY, "kms:Decrypt", ACCOUNT);
        order.verify(kms).grantees(KEY, "kms:Decrypt", context, null);
        order.verify(second).grantees(KEY, "kms:Decrypt", context, null);
        order.verify(kms).decidedByGrants(KEY, "kms:Decrypt", ACCOUNT);
        order.verify(second).decidedByGrants(KEY, "kms:Decrypt", ACCOUNT);
        order.verify(kms).refuses(KEY, "kms:Decrypt", ACCOUNT);
        order.verify(second).refuses(KEY, "kms:Decrypt", ACCOUNT);
        verifyNoMoreInteractions(kms, second);
    }

    @Test
    void theProvidersAreToldARequestRestsOnTheGrantsOnlyWhereThePolicyAloneDidNotAllowIt() {
        when(kms.grantees(anyString(), anyString(), any(), any())).thenReturn(List.of(ROLE));

        ResourcePolicyProviders.withGrants(providers, evaluator, ResourcePolicyDecision.ALLOW, SESSION, "kms:Decrypt",
                KEY, callerIn(ACCOUNT), null);
        ResourcePolicyProviders.withGrants(providers, evaluator, ResourcePolicyDecision.ALLOW_ACCOUNT, SESSION,
                "kms:Decrypt", KEY, callerIn(ACCOUNT), null);
        verify(kms, never()).decidedByGrants(anyString(), anyString(), any());

        assertEquals(ResourcePolicyDecision.GRANT, ResourcePolicyProviders.withGrants(providers, evaluator,
                ResourcePolicyDecision.MISSING_REQUIRED_ALLOW, SESSION, "kms:Decrypt", KEY, callerIn(ACCOUNT), null));
        verify(kms).decidedByGrants(KEY, "kms:Decrypt", ACCOUNT);
    }

    private static Map<String, List<String>> callerIn(String account) {
        return Map.of(IamGlobalConditionKeys.key(IamGlobalConditionKeys.ValueSource.PRINCIPAL_ACCOUNT),
                List.of(account));
    }

    private ResourcePolicyDecision granted(ResourcePolicyDecision decision, String resource) {
        return ResourcePolicyProviders.withGrants(providers, evaluator, decision, SESSION, "kms:Decrypt", resource,
                Map.of(), null);
    }
}
