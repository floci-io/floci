package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.organizations.model.OrganizationAccount;
import io.floci.aws.services.organizations.model.OrganizationalUnit;
import io.floci.aws.services.organizations.model.Root;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService.TaggedResource;
import io.floci.aws.services.resourcegroupstagging.model.ComplianceSummary;
import io.floci.aws.services.resourcegroupstagging.model.RequiredTag;
import io.floci.aws.services.resourcegroupstagging.model.TagCompliance;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TagPolicyServiceTest {

    private static final String ACCOUNT = "111122223333";
    private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");

    private static final String REGION = "us-east-1";
    private static final String MEMBER = "444455556666";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final OrganizationsService organizations = mock(OrganizationsService.class);
    private final ResourceGroupsTaggingService tagging = mock(ResourceGroupsTaggingService.class);
    private final ManualClock clock = new ManualClock(NOW);
    private TagPolicyService service;

    @BeforeEach
    void setUp() {
        service = new TagPolicyService(organizations, tagging, new RegionResolver(REGION, ACCOUNT), mapper, clock);
        when(organizations.isManagementAccount(ACCOUNT)).thenReturn(true);
        when(organizations.listAWSServiceAccessForOrganization(ACCOUNT)).thenReturn(List.of(
                new OrganizationsService.EnabledServicePrincipal("tagpolicies.tag.amazonaws.com", NOW)));
        when(organizations.listAccounts(ACCOUNT)).thenReturn(List.of(account(ACCOUNT), account(MEMBER)));
    }

    @Test
    void eachResourceTypeHasItsCloudFormationTypesAndEveryKeyRequiredOnIt() {
        policy("""
                {"tags": {
                  "costcenter": {"tag_key": "CostCenter", "report_required_tag_for": ["s3:bucket", "ec2:instance"]},
                  "Owner": {"report_required_tag_for": ["s3:bucket"]},
                  "Project": {"tag_key": "Project", "tag_value": ["A"]}
                }}
                """);
        assertEquals(List.of(
                new RequiredTag("ec2:instance", List.of("AWS::EC2::Instance"), List.of("CostCenter")),
                new RequiredTag("s3:bucket", List.of("AWS::S3::Bucket"), List.of("CostCenter", "owner"))),
                required(null, null).items());
    }

    @Test
    void aWildcardStandsForTheTypesOfItsServiceTagsCanBeRequiredFor() {
        policy("{\"tags\": {\"Owner\": {\"report_required_tag_for\": [\"s3:ALL_SUPPORTED\"]}}}");
        List<String> types = types(required(null, null));
        assertTrue(types.contains("s3:bucket"));
        assertTrue(types.stream().allMatch(type -> type.startsWith("s3:")), types.toString());
        assertFalse(types.contains("s3:ALL_SUPPORTED"));
        // The guide's table has no reporting of required tags for these.
        assertFalse(types.contains("s3:job"));
    }

    @Test
    void aTypeTagsCannotBeRequiredForIsLeftOut() {
        policy("{\"tags\": {\"Owner\": {\"report_required_tag_for\": [\"s3:job\", \"none:such\"]}}}");
        assertTrue(required(null, null).items().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWSOrganizationsNotInUseException", "EffectivePolicyNotFoundException"})
    void anAccountWithoutATagPolicyHasNoRequiredTags(String code) {
        when(organizations.describeEffectivePolicy(ACCOUNT, "TAG_POLICY", ACCOUNT))
                .thenThrow(new AwsException(code, "none", 400));
        assertTrue(required(null, null).items().isEmpty());
    }

    @Test
    void pagesFollowTheirTokensForFifteenMinutes() {
        policy("{\"tags\": {\"Owner\": {\"report_required_tag_for\": "
                + "[\"s3:bucket\", \"ec2:instance\", \"lambda:function\"]}}}");
        PaginatedResult<RequiredTag> first = required(2, null);
        List<String> found = new ArrayList<>(types(first));
        clock.advance(Duration.ofMinutes(14));
        found.addAll(types(required(2, first.nextToken())));
        assertEquals(List.of("ec2:instance", "lambda:function", "s3:bucket"), found);

        clock.advance(Duration.ofMinutes(2));
        assertCode("PaginationTokenExpiredException", () -> required(2, first.nextToken()));
        assertEquals("Invalid pagination token",
                assertCode("InvalidParameterException", () -> required(2, "made-up")).getMessage());
        assertEquals("1 validation error detected: Value '1000' at 'maxResults' failed to satisfy constraint: "
                        + "Member must have value less than or equal to 200",
                assertCode("ValidationException", () -> required(1000, null)).getMessage());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 201})
    void aPageSizeOutsideOneToTwoHundredIsRefused(int maxResults) {
        assertCode("ValidationException", () -> required(maxResults, null));
    }

    @Test
    void aTagsKeyAndValueHaveToBeThePolicys() {
        TagPolicy policy = tagPolicy("""
                {"tags": {
                  "costcenter": {"tag_key": "CostCenter", "tag_value": ["100", "300*"]},
                  "Color": {"tag_key": "Color", "tag_value": []},
                  "Owner": {}
                }}
                """);
        assertEquals(new TagCompliance(List.of(), List.of(), List.of()),
                check(policy, Map.of("CostCenter", "3001", "other", "x", "owner", "me")));
        assertEquals(new TagCompliance(List.of(), List.of("CostCenter"), List.of()),
                check(policy, Map.of("CostCenter", "200")));
        assertEquals(new TagCompliance(List.of("costCenter"), List.of("CostCenter"), List.of()),
                check(policy, Map.of("costCenter", "100")));
        assertEquals(new TagCompliance(List.of(), List.of("Color"), List.of()), check(policy, Map.of("Color", "red")));
        // The lowercase key is the default one.
        assertEquals(new TagCompliance(List.of("Owner"), List.of("owner"), List.of()),
                check(policy, Map.of("Owner", "me")));
    }

    @Test
    void aRequiredKeyIsMissingFromItsTypesOnly() {
        TagPolicy policy = tagPolicy("""
                {"tags": {
                  "Owner": {"tag_key": "Owner", "report_required_tag_for": ["ec2:ALL_SUPPORTED"]},
                  "Team": {"report_required_tag_for": ["ec2:instance"]}
                }}
                """);
        assertEquals(List.of("Owner", "team"), check(policy, Map.of("a", "b")).missingTagKeys());
        // Any capitalization will do for a required key the policy gives none.
        assertEquals(new TagCompliance(List.of("owner"), List.of("Owner"), List.of("Owner")),
                check(policy, Map.of("owner", "me", "TEAM", "web")));
        assertTrue(policy.check(List.of("sqs:queue"), Map.of("a", "b")).compliant());
        // An untagged resource does not appear as noncompliant.
        assertTrue(check(policy, Map.of()).compliant());
    }

    @Test
    void theSummaryCountsNoncompliantResourcesByTheGroupsAskedFor() {
        ownerPolicies();
        assertEquals(List.of(
                summary(ACCOUNT, REGION, "ec2:instance", 1), summary(ACCOUNT, REGION, "s3:bucket", 0),
                summary(MEMBER, "eu-west-1", "ec2:instance", 2)),
                summaries("{\"GroupBy\": [\"TARGET_ID\", \"REGION\", \"RESOURCE_TYPE\"]}"));
        assertEquals(List.of(new ComplianceSummary(null, null, null, null, 3, NOW.toString())), summaries("{}"));
        assertEquals(List.of(new ComplianceSummary(null, null, "eu-west-1", null, 2, NOW.toString())),
                summaries("{\"GroupBy\": [\"REGION\"], \"RegionFilters\": [\"eu-west-1\"]}"));
        assertEquals(List.of(new ComplianceSummary(null, null, null, null, 0, NOW.toString())),
                summaries("{\"TagKeyFilters\": [\"Owner\"]}"));
    }

    @Test
    void aSummaryOfAUnitCountsTheAccountsBelowIt() {
        ownerPolicies();
        Root root = new Root();
        root.setId("r-abcd");
        OrganizationalUnit unit = new OrganizationalUnit();
        unit.setId("ou-abcd-11111111");
        when(organizations.listRoots(ACCOUNT)).thenReturn(List.of(root));
        when(organizations.listAccountsForParent(ACCOUNT, "r-abcd")).thenReturn(List.of(account(ACCOUNT)));
        when(organizations.listOrganizationalUnitsForParent(ACCOUNT, "r-abcd")).thenReturn(List.of(unit));
        when(organizations.listAccountsForParent(ACCOUNT, unit.getId())).thenReturn(List.of(account(MEMBER)));

        assertEquals(List.of(new ComplianceSummary(unit.getId(), "OU", null, null, 2, NOW.toString()),
                new ComplianceSummary("r-abcd", "ROOT", null, null, 3, NOW.toString())),
                summaries("{\"GroupBy\": [\"TARGET_ID\"], \"TargetIdFilters\": [\"r-abcd\", \"ou-abcd-11111111\"]}"));
        // Without the target in the groups, the unit's account is counted once, not under the root as well.
        assertEquals(List.of(new ComplianceSummary(null, null, "eu-west-1", null, 2, NOW.toString()),
                new ComplianceSummary(null, null, REGION, null, 1, NOW.toString())),
                summaries("{\"GroupBy\": [\"REGION\"], \"TargetIdFilters\": [\"r-abcd\", \"ou-abcd-11111111\"]}"));
        assertCode("InvalidParameterException", () -> summaries("{\"TargetIdFilters\": [\"999999999999\"]}"));
    }

    @Test
    void summaryPagesContinueTheirOwnQuery() {
        ownerPolicies();
        ObjectNode request = (ObjectNode) mapper.readTree(
                "{\"GroupBy\": [\"TARGET_ID\", \"RESOURCE_TYPE\"], \"MaxResults\": 2}");
        PaginatedResult<ComplianceSummary> first = service.getComplianceSummary(request, REGION);
        assertEquals(2, first.items().size());
        request.put("PaginationToken", first.nextToken());
        assertEquals(MEMBER, service.getComplianceSummary(request, REGION).items().getFirst().targetId());
        request.putArray("GroupBy").add("REGION");
        assertCode("InvalidParameterException", () -> service.getComplianceSummary(request, REGION));
        assertCode("InvalidParameterException", () -> required(2, first.nextToken()));
    }

    @Test
    void theSummaryNeedsTheManagementAccountTrustedAccessAndAPolicy() {
        when(organizations.describeEffectivePolicy(any(), any(), any()))
                .thenThrow(new AwsException("EffectivePolicyNotFoundException", "none", 400));
        assertCode("ConstraintViolationException", () -> summaries("{}"));
        ownerPolicies();
        assertEquals("Requested API is not available in this region.", assertCode("InvalidParameterException",
                () -> service.getComplianceSummary(mapper.createObjectNode(), "eu-west-1")).getMessage());
        assertCode("ValidationException", () -> summaries("{\"GroupBy\": [\"ACCOUNT\"]}"));
        when(organizations.listAWSServiceAccessForOrganization(ACCOUNT)).thenReturn(List.of());
        assertCode("ConstraintViolationException", () -> summaries("{}"));
        when(organizations.isManagementAccount(ACCOUNT)).thenReturn(false);
        assertCode("ConstraintViolationException", () -> summaries("{}"));
    }

    /** Both accounts have the policy; the tagging service answers for one account, then for the other. */
    private void ownerPolicies() {
        String owner = "{\"tags\": {\"Owner\": {\"tag_key\": \"Owner\"}}}";
        for (String account : List.of(ACCOUNT, MEMBER)) {
            doReturn(new OrganizationsService.EffectivePolicy(owner, "TAG_POLICY", account, NOW))
                    .when(organizations).describeEffectivePolicy(ACCOUNT, "TAG_POLICY", account);
        }
        List<TaggedResource> own = List.of(
                resource(REGION, "ec2:instance", "owner"), resource(REGION, "s3:bucket", "Owner"));
        List<TaggedResource> members = List.of(resource("eu-west-1", "ec2:instance", "OWNER"),
                resource("eu-west-1", "ec2:instance", "owner"));
        AtomicInteger calls = new AtomicInteger();
        when(tagging.taggedResources(any())).thenAnswer(call -> calls.getAndIncrement() % 2 == 0 ? own : members);
    }

    private static TaggedResource resource(String region, String type, String key) {
        return new TaggedResource("arn", type.split(":")[0], region, Set.of(type), Map.of(key, "me"));
    }

    private static ComplianceSummary summary(String account, String region, String type, long count) {
        return new ComplianceSummary(account, "ACCOUNT", region, type, count, NOW.toString());
    }

    private List<ComplianceSummary> summaries(String request) {
        return service.getComplianceSummary(mapper.readTree(request), REGION).items();
    }

    private TagPolicy tagPolicy(String content) {
        return new TagPolicy(mapper.readTree(content));
    }

    private static TagCompliance check(TagPolicy policy, Map<String, String> tags) {
        return policy.check(List.of("ec2:instance"), tags);
    }

    private static OrganizationAccount account(String id) {
        OrganizationAccount account = new OrganizationAccount();
        account.setId(id);
        return account;
    }

    private PaginatedResult<RequiredTag> required(Integer maxResults, String nextToken) {
        return service.listRequiredTags(
                mapper.createObjectNode().put("MaxResults", maxResults).put("NextToken", nextToken));
    }

    private void policy(String content) {
        when(organizations.describeEffectivePolicy(ACCOUNT, "TAG_POLICY", ACCOUNT)).thenReturn(
                new OrganizationsService.EffectivePolicy(content, "TAG_POLICY", ACCOUNT, NOW));
    }

    private static List<String> types(PaginatedResult<RequiredTag> page) {
        return page.items().stream().map(RequiredTag::resourceType).toList();
    }

    private static AwsException assertCode(String code, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals(code, refused.getErrorCode());
        return refused;
    }
}
