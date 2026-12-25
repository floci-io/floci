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
 * that owns the resource or in the tagging API's own store; a tag only the store has allows none. Decided for a role by
 * the policies themselves, with the condition keys the real resolver gives.
 */
class TaggingApiResourceTagsTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/tagger";
    private static final String INSTANCE = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":instance/i-0123456789abcdef0";
    private static final String OTHER_ACCOUNTS = "arn:aws:ec2:" + REGION + ":999999999999:instance/i-0123456789abcdef0";
    private static final String OTHER_REGIONS = "arn:aws:ec2:eu-west-1:" + ACCOUNT + ":instance/i-0123456789abcdef0";
    private static final String ALLOW_ALL = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"}]}""";
    /** What another account's resource needs beside the role's own policies. */
    private static final String LETS_THE_ROLE_IN = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"*",
              "Resource":"*"}]}""".formatted(ROLE);

    private final Map<String, Map<String, String>> store = new HashMap<>();

    @Test
    void aResourceIsRefusedByADenyOnATagOfEitherStore() {
        save(ACCOUNT, REGION, INSTANCE, Map.of("env", "prod"));
        StoredResourceArns held = ec2(Map.of("team", "red"));

        assertDenied(INSTANCE, "env", "prod", held);
        assertDenied(INSTANCE, "team", "red", held);
        assertTrue(grantOn(INSTANCE, "team", "red", held));
        assertFalse(grantOn(INSTANCE, "env", "prod", held));
    }

    /** The owning service's value of a tag is the tag's: an old copy neither refuses nor hides it. */
    @Test
    void theValueOfTheOwningServiceIsTheTags() {
        save(ACCOUNT, REGION, INSTANCE, Map.of("team", "stale"));
        StoredResourceArns held = ec2(Map.of("team", "red"));

        assertDenied(INSTANCE, "team", "red", held);
        assertTrue(grantOn(INSTANCE, "team", "red", held));
        assertFalse(grantOn(INSTANCE, "team", "stale", held));
    }

    static List<List<StoredResourceArns>> readersWithoutATag() {
        return List.of(List.of(ec2(Map.of())), List.of());
    }

    /** A finder with no tag of the resource, and a service without a finder. */
    @ParameterizedTest
    @MethodSource("readersWithoutATag")
    void aTagTheStoreAloneHasRefusesAndDoesNotAllow(List<StoredResourceArns> readers) {
        save(ACCOUNT, REGION, INSTANCE, Map.of("env", "prod"));
        StoredResourceArns[] ec2 = readers.toArray(StoredResourceArns[]::new);

        assertDenied(INSTANCE, "env", "prod", ec2);
        assertFalse(grantOn(INSTANCE, "env", "prod", ec2));
        assertEquals(2, contexts(INSTANCE, ec2).size());
    }

    /** The store's tags under the ARN's own account and Region count beside those under the caller's. */
    @ParameterizedTest
    @ValueSource(strings = {OTHER_ACCOUNTS, OTHER_REGIONS})
    void anArnOfAnotherAccountOrRegionIsRefusedByADenyOnATagOfAnyStore(String arn) {
        AwsArnUtils.Arn named = AwsArnUtils.parse(arn);
        save(ACCOUNT, REGION, arn, Map.of("saved", "here"));
        save(named.accountId(), named.region(), arn, Map.of("saved", "there"));
        StoredResourceArns ec2 = ec2(Map.of("team", "red"));

        assertDenied(arn, "saved", "here", ec2);
        assertDenied(arn, "saved", "there", ec2);
        assertDenied(arn, "team", "red", ec2);
        assertTrue(grantOn(arn, "team", "red", ec2));
        assertFalse(grantOn(arn, "saved", "here", ec2));
        assertFalse(grantOn(arn, "saved", "there", ec2));
        assertEquals(3, contexts(arn, ec2).size());
    }

    /** One copy alone, so that nothing but the service's own set of tags, without it, keeps the grant from allowing. */
    @ParameterizedTest
    @ValueSource(strings = {OTHER_ACCOUNTS, OTHER_REGIONS})
    void aTagOfTheStoreGrantsNothingOnAnArnOfAnotherAccountOrRegion(String arn) {
        save(ACCOUNT, REGION, arn, Map.of("env", "prod"));
        StoredResourceArns ec2 = ec2(Map.of());

        assertDenied(arn, "env", "prod", ec2);
        assertFalse(grantOn(arn, "env", "prod", ec2));
    }

    /** Both values refuse on a resource the service does not answer for: neither is known to be the tag's. */
    @Test
    void bothValuesOfATagRefuseOnAnArnOfAnotherAccount() {
        save(ACCOUNT, REGION, OTHER_ACCOUNTS, Map.of("team", "blue"));
        StoredResourceArns ec2 = ec2(Map.of("team", "red"));

        assertDenied(OTHER_ACCOUNTS, "team", "blue", ec2);
        assertDenied(OTHER_ACCOUNTS, "team", "red", ec2);
    }

    @Test
    void withoutACopyInTheStoreTheServicesTagsAloneAreChecked() {
        StoredResourceArns held = ec2(Map.of("team", "red"));

        assertDenied(INSTANCE, "team", "red", held);
        assertTrue(grantOn(INSTANCE, "team", "red", held));
        assertEquals(1, contexts(INSTANCE, held).size());
    }

    /** A service that keeps its tags in the tagging store gives the same keys as the store: one check. */
    @Test
    void aServiceKeepingItsTagsInTheStoreIsCheckedOnce() {
        save(ACCOUNT, REGION, INSTANCE, Map.of("team", "red"));

        assertEquals(1, contexts(INSTANCE, ec2(Map.of("team", "red"))).size());
    }

    private void save(String account, String region, String arn, Map<String, String> tags) {
        store.put(account + "/" + region + "/" + arn, tags);
    }

    /** EC2's finder, which finds {@code tags} on every ARN. */
    private static StoredResourceArns ec2(Map<String, String> tags) {
        StoredResourceArns ec2 = mock(StoredResourceArns.class);
        when(ec2.namespace()).thenReturn("ec2");
        when(ec2.storedTags(anyString())).thenReturn(tags);
        return ec2;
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
        return resolver(readers).withTaggingApiResourceContext(Map.of(), "ec2:DeleteTags", arn, REGION, ACCOUNT);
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
