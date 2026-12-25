package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A Deny on a tag of a resource refuses a Resource Groups Tagging API write wherever the tag is kept, in the service
 * that owns the resource or in the tagging API's own store, and whatever the service can say of the resource
 * ({@link StoredResourceArns#holds}); a tag only the store has allows a write only where the service holds no such
 * resource. Decided for a role by the policies themselves, with the condition keys the real resolver gives.
 */
class TaggingApiResourceTagsTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/tagger";
    private static final String CLUSTER = "arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":cluster/web";
    private static final String OTHER_ACCOUNTS = "arn:aws:ecs:" + REGION + ":999999999999:cluster/web";
    private static final String OTHER_REGIONS = "arn:aws:ecs:eu-west-1:" + ACCOUNT + ":cluster/web";
    private static final String ALLOW_ALL = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"}]}""";
    /** What another account's resource needs beside the role's own policies. */
    private static final String LETS_THE_ROLE_IN = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"*",
              "Resource":"*"}]}""".formatted(ROLE);

    private final Map<String, Map<String, String>> store = new HashMap<>();

    @Test
    void aResourceItsServiceDoesNotHoldHasTheTagsOfTheStore() {
        save(ACCOUNT, REGION, CLUSTER, Map.of("env", "prod"));

        assertDenied(CLUSTER, "env", "prod", ecs(Held.NO, Map.of()));
        assertTrue(grantOn(CLUSTER, "env", "prod", ecs(Held.NO, Map.of())));
        assertEquals(1, contexts(CLUSTER, ecs(Held.NO, Map.of())).size());
    }

    @Test
    void aResourceItsServiceHoldsIsRefusedByADenyOnATagOfEitherStore() {
        save(ACCOUNT, REGION, CLUSTER, Map.of("env", "prod"));
        StoredResourceArns held = ecs(Held.YES, Map.of("team", "red"));

        assertDenied(CLUSTER, "env", "prod", held);
        assertDenied(CLUSTER, "team", "red", held);
        assertTrue(grantOn(CLUSTER, "team", "red", held));
        assertFalse(grantOn(CLUSTER, "env", "prod", held));
    }

    /** The value of the service that holds the resource is its tag's: an old copy neither refuses nor hides it. */
    @Test
    void theValueOfTheServiceThatHoldsTheResourceIsTheTags() {
        save(ACCOUNT, REGION, CLUSTER, Map.of("team", "stale"));
        StoredResourceArns held = ecs(Held.YES, Map.of("team", "red"));

        assertDenied(CLUSTER, "team", "red", held);
        assertTrue(grantOn(CLUSTER, "team", "red", held));
        assertFalse(grantOn(CLUSTER, "team", "stale", held));
    }

    static List<List<StoredResourceArns>> readersThatCannotTell() {
        return List.of(List.of(ecs(Held.UNKNOWN, Map.of())), List.of());
    }

    /** A finder that says so cannot tell, nor can a service without one. */
    @ParameterizedTest
    @MethodSource("readersThatCannotTell")
    void whereTheServiceCannotTellATagOfTheStoreRefusesAndDoesNotAllow(List<StoredResourceArns> readers) {
        save(ACCOUNT, REGION, CLUSTER, Map.of("env", "prod"));
        StoredResourceArns[] ecs = readers.toArray(StoredResourceArns[]::new);

        assertDenied(CLUSTER, "env", "prod", ecs);
        assertFalse(grantOn(CLUSTER, "env", "prod", ecs));
        assertEquals(2, contexts(CLUSTER, ecs).size());
    }

    /** An exact "no" about a resource of another account or Region is not taken for one. */
    @ParameterizedTest
    @ValueSource(strings = {OTHER_ACCOUNTS, OTHER_REGIONS})
    void anArnOfAnotherAccountOrRegionIsRefusedByADenyOnATagOfAnyStore(String arn) {
        AwsArnUtils.Arn named = AwsArnUtils.parse(arn);
        save(ACCOUNT, REGION, arn, Map.of("saved", "here"));
        save(named.accountId(), named.region(), arn, Map.of("saved", "there"));
        StoredResourceArns ecs = ecs(Held.NO, Map.of("team", "red"));

        assertDenied(arn, "saved", "here", ecs);
        assertDenied(arn, "saved", "there", ecs);
        assertDenied(arn, "team", "red", ecs);
        assertTrue(grantOn(arn, "team", "red", ecs));
        assertFalse(grantOn(arn, "saved", "here", ecs));
        assertFalse(grantOn(arn, "saved", "there", ecs));
        assertEquals(3, contexts(arn, ecs).size());
    }

    /** One copy alone, so that nothing but the service's own set of tags, without it, keeps the grant from allowing. */
    @ParameterizedTest
    @ValueSource(strings = {OTHER_ACCOUNTS, OTHER_REGIONS})
    void aTagOfTheStoreGrantsNothingOnAnArnOfAnotherAccountOrRegion(String arn) {
        save(ACCOUNT, REGION, arn, Map.of("env", "prod"));
        StoredResourceArns ecs = ecs(Held.NO, Map.of());

        assertDenied(arn, "env", "prod", ecs);
        assertFalse(grantOn(arn, "env", "prod", ecs));
    }

    /** Both values refuse where the answer about the resource is unknown: neither is known to be the tag's. */
    @Test
    void bothValuesOfATagRefuseOnAnArnOfAnotherAccount() {
        save(ACCOUNT, REGION, OTHER_ACCOUNTS, Map.of("team", "blue"));
        StoredResourceArns ecs = ecs(Held.YES, Map.of("team", "red"));

        assertDenied(OTHER_ACCOUNTS, "team", "blue", ecs);
        assertDenied(OTHER_ACCOUNTS, "team", "red", ecs);
    }

    @Test
    void withoutACopyInTheStoreTheServicesTagsAloneAreChecked() {
        StoredResourceArns held = ecs(Held.YES, Map.of("team", "red"));

        assertDenied(CLUSTER, "team", "red", held);
        assertTrue(grantOn(CLUSTER, "team", "red", held));
        assertEquals(1, contexts(CLUSTER, held).size());
    }

    /** A service that keeps its tags in the tagging store gives the same keys as the store: one check. */
    @Test
    void aServiceKeepingItsTagsInTheStoreIsCheckedOnce() {
        save(ACCOUNT, REGION, CLUSTER, Map.of("team", "red"));

        assertEquals(1, contexts(CLUSTER, ecs(Held.YES, Map.of("team", "red"))).size());
    }

    private void save(String account, String region, String arn, Map<String, String> tags) {
        store.put(account + "/" + region + "/" + arn, tags);
    }

    /** What a service answers about whether it holds a resource. */
    private enum Held { YES, NO, UNKNOWN }

    /** ECS's finder, which answers {@code held} for every ARN and finds {@code tags} on each. */
    private static StoredResourceArns ecs(Held held, Map<String, String> tags) {
        return new StoredResourceArns() {
            @Override
            public String namespace() {
                return "ecs";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Map<String, String> storedTags(String arn) {
                return tags;
            }

            @Override
            public Optional<Boolean> holds(String arn) {
                return switch (held) {
                    case YES -> Optional.of(true);
                    case NO -> Optional.of(false);
                    case UNKNOWN -> Optional.empty();
                };
            }
        };
    }

    private void assertDenied(String arn, String tag, String value, StoredResourceArns... readers) {
        String deny = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"*","Resource":"*",
                  "Condition":{"StringEquals":{"aws:ResourceTag/%s":"%s"}}}]}""".formatted(tag, value);
        String refusal = refusal(arn, readers, ALLOW_ALL, deny).orElse("allowed");

        assertTrue(refusal.contains("explicit deny"), tag + "=" + value + " on " + arn + ": " + refusal);
    }

    /** Whether a role allowed to untag only what has the tag may untag {@code arn}. */
    private boolean grantOn(String arn, String tag, String value, StoredResourceArns... readers) {
        return refusal(arn, readers, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"tag:UntagResources","Resource":"*"},
                  {"Effect":"Allow","Action":"*","Resource":"*",
                   "Condition":{"StringEquals":{"aws:ResourceTag/%s":"%s"}}}]}""".formatted(tag, value)).isEmpty();
    }

    @SuppressWarnings("unchecked")
    private Optional<String> refusal(String arn, StoredResourceArns[] readers, String... policies) {
        IamRole role = new IamRole();
        role.setArn(ROLE);
        role.setRoleId("AROATAGGER");
        IamService iam = mock(IamService.class);
        when(iam.findRole(ACCOUNT, "tagger")).thenReturn(Optional.of(role));
        when(iam.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of(policies)));
        ResourcePolicyProvider policy = mock(ResourcePolicyProvider.class);
        when(policy.getResourcePolicies(anyString(), anyString(), anyString())).thenReturn(List.of());
        when(policy.getResourcePolicies(anyString(), anyString(), eq(OTHER_ACCOUNTS))).thenReturn(List.of(
                new ResourcePolicyProvider.ResourcePolicy(LETS_THE_ROLE_IN, "999999999999")));
        Instance<ResourcePolicyProvider> resourcePolicies = mock(Instance.class);
        when(resourcePolicies.iterator()).thenAnswer(call -> List.of(policy).iterator());
        Instance<ScpProvider> noScps = mock(Instance.class);
        return new RoleResourceAccessAuthorizer(iam, new IamPolicyEvaluator(JacksonConfig.jsonMapper()),
                resourcePolicies, noScps, new ResourceArnBuilder(), resolver(readers))
                .requestRefusal(ROLE, "tag:UntagResources", SentRequest.json(JacksonConfig.jsonMapper().readTree(
                        "{\"ResourceARNList\":[\"" + arn + "\"],\"TagKeys\":[\"owner\"]}")), "aws", REGION, ACCOUNT);
    }

    private List<Map<String, List<String>>> contexts(String arn, StoredResourceArns... readers) {
        return resolver(readers).withTaggingApiResourceContext(Map.of(), "ecs:UntagResource", arn, REGION, ACCOUNT);
    }

    @SuppressWarnings("unchecked")
    private IamConditionContextResolver resolver(StoredResourceArns... readers) {
        RequestContext requestContext = new RequestContext();
        requestContext.setAccountId(ACCOUNT);
        requestContext.setRegion(REGION);
        Instance<StoredResourceArns> stored = mock(Instance.class);
        when(stored.iterator()).thenAnswer(call -> List.of(readers).iterator());
        Instance<RequestConditionSpelling> spellings = mock(Instance.class);
        when(spellings.isUnsatisfied()).thenReturn(true);
        Instance<Ec2Service> ec2 = mock(Instance.class);
        Instance<TaggingStoreTags> tagging = mock(Instance.class);
        when(tagging.isResolvable()).thenReturn(true);
        when(tagging.get()).thenReturn((account, region, arn) ->
                store.getOrDefault(account + "/" + region + "/" + arn, Map.of()));
        return new IamConditionContextResolver(null, ec2, null, null, null, spellings, stored, tagging, requestContext,
                new RegionResolver(REGION, ACCOUNT), mock(EmulatorConfig.class), null,
                mock(ResolvedServiceCatalog.class));
    }
}
