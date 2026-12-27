package io.floci.aws.services.servicequotas;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.organizations.model.Organization;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ServiceQuotaTemplatesTest {

    private static final String MANAGEMENT = "000000000000";
    private static final String MEMBER = "111122223333";
    private static final String REGION = "us-east-1";
    private static final String BUILDS = "L-2DC20C30";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final OrganizationsService organizations = mock(OrganizationsService.class);
    private final Organization organization = new Organization();
    private ServiceQuotasService quotas;
    private ServiceQuotaTemplates templates;

    @BeforeEach
    void setUp() {
        organization.setId("o-exampleorgid");
        organization.setMasterAccountId(MANAGEMENT);
        organization.setFeatureSet("ALL");
        organization.setEnabledServicePrincipals(new HashMap<>(Map.of("servicequotas.amazonaws.com", Instant.EPOCH)));
        when(organizations.findOrganization(MANAGEMENT)).thenReturn(Optional.of(organization));
        when(organizations.findOrganization(MEMBER)).thenReturn(Optional.of(organization));
        InMemoryStorageFactory storage = new InMemoryStorageFactory(MANAGEMENT);
        quotas = new ServiceQuotasService(storage, mapper, ServiceQuotasServiceTest.defaultConfig());
        templates = new ServiceQuotaTemplates(storage, organizations, quotas, mapper);
    }

    private JsonNode request(String region, String service, String quota, double value) {
        return mapper.createObjectNode().put("AwsRegion", region).put("ServiceCode", service)
                .put("QuotaCode", quota).put("DesiredValue", value);
    }

    private JsonNode history(String region, String account) {
        return quotas.listRequestedServiceQuotaChangeHistory(mapper.createObjectNode(), region, account)
                .path("RequestedQuotas");
    }

    private static void assertRefused(String code, Executable call) {
        assertEquals(code, assertThrows(AwsException.class, call).getErrorCode());
    }

    @Test
    void anAssociatedTemplateIsRequestedForACreatedAccountOnly() {
        templates.put(REGION, MANAGEMENT, request("eu-west-1", "codebuild", BUILDS, 6000));
        templates.accountCreated(MANAGEMENT, MEMBER);
        assertTrue(history("eu-west-1", MEMBER).isEmpty());

        templates.associate(REGION, MANAGEMENT);
        assertEquals("ASSOCIATED", templates.association(REGION, MANAGEMENT)
                .path("ServiceQuotaTemplateAssociationStatus").asString());
        templates.accountPlacementChanged(MANAGEMENT, MEMBER);
        assertTrue(history("eu-west-1", MEMBER).isEmpty());

        templates.accountCreated(MANAGEMENT, MEMBER);
        JsonNode requested = history("eu-west-1", MEMBER);
        assertEquals(1, requested.size());
        assertEquals(BUILDS, requested.get(0).path("QuotaCode").asString());
        assertEquals(6000, requested.get(0).path("DesiredValue").asDouble());
        assertEquals("arn:aws:servicequotas:eu-west-1:" + MEMBER + ":codebuild/" + BUILDS,
                requested.get(0).path("QuotaArn").asString());
        assertTrue(history("eu-west-1", MANAGEMENT).isEmpty());

        templates.disassociate(REGION, MANAGEMENT);
        assertEquals("DISASSOCIATED", templates.association(REGION, MANAGEMENT)
                .path("ServiceQuotaTemplateAssociationStatus").asString());
        assertEquals(1, templates.list(REGION, MANAGEMENT, mapper.createObjectNode())
                .path("ServiceQuotaIncreaseRequestInTemplateList").size());
        assertRefused("ServiceQuotaTemplateNotInUseException", () -> templates.disassociate(REGION, MANAGEMENT));
    }

    @Test
    void aTemplateIsNotAppliedToAnOrganizationCreatedAfterItsOwn() {
        templates.put(REGION, MANAGEMENT, request("eu-west-1", "codebuild", BUILDS, 6000));
        templates.associate(REGION, MANAGEMENT);
        organization.setId("o-replacement1");

        templates.accountCreated(MANAGEMENT, MEMBER);

        assertTrue(history("eu-west-1", MEMBER).isEmpty());
        assertEquals("DISASSOCIATED", templates.association(REGION, MANAGEMENT)
                .path("ServiceQuotaTemplateAssociationStatus").asString());
    }

    @Test
    void aRequestTheAccountAlreadyMadeDoesNotStopTheOthers() {
        templates.put(REGION, MANAGEMENT, request("eu-west-1", "codebuild", BUILDS, 6000));
        templates.put(REGION, MANAGEMENT, request("eu-west-1", "vpc", "L-FE5A380F", 10));
        templates.associate(REGION, MANAGEMENT);
        quotas.requestServiceQuotaIncrease("codebuild", BUILDS, 5500.0, null, "eu-west-1", MEMBER);

        templates.accountCreated(MANAGEMENT, MEMBER);

        assertEquals(2, history("eu-west-1", MEMBER).size());
    }

    @Test
    void aPageGoesOnAfterTheLastRequestReturnedWhenThatIsDeleted() {
        templates.put(REGION, MANAGEMENT, request("eu-west-1", "codebuild", BUILDS, 6000));
        templates.put(REGION, MANAGEMENT, request("eu-west-1", "vpc", "L-FE5A380F", 10));
        String token = templates.list(REGION, MANAGEMENT, mapper.createObjectNode().put("MaxResults", 1))
                .path("NextToken").asString();
        templates.delete(REGION, MANAGEMENT, request("eu-west-1", "codebuild", BUILDS, 0));

        JsonNode page = templates.list(REGION, MANAGEMENT, mapper.createObjectNode().put("NextToken", token))
                .path("ServiceQuotaIncreaseRequestInTemplateList");
        assertEquals(1, page.size());
        assertEquals("vpc", page.get(0).path("ServiceCode").asString());
    }

    @Test
    void requestsAreReplacedReadFilteredAndDeleted() {
        templates.put(REGION, MANAGEMENT, request("eu-west-1", "codebuild", BUILDS, 6000));
        templates.put(REGION, MANAGEMENT, request("eu-west-1", "codebuild", BUILDS, 7000));
        templates.put(REGION, MANAGEMENT, request("us-east-1", "vpc", "L-FE5A380F", 10));
        JsonNode stored = templates.get(REGION, MANAGEMENT, request("eu-west-1", "codebuild", BUILDS, 0))
                .path("ServiceQuotaIncreaseRequestInTemplate");
        assertEquals(7000, stored.path("DesiredValue").asDouble());
        assertEquals("Concurrently running builds", stored.path("QuotaName").asString());
        assertEquals("AWS CodeBuild", stored.path("ServiceName").asString());

        String list = "ServiceQuotaIncreaseRequestInTemplateList";
        assertEquals(1, templates.list(REGION, MANAGEMENT, mapper.createObjectNode().put("AwsRegion", "eu-west-1"))
                .path(list).size());
        JsonNode page = templates.list(REGION, MANAGEMENT, mapper.createObjectNode().put("MaxResults", 1));
        assertEquals("codebuild", page.path(list).get(0).path("ServiceCode").asString());
        String token = page.path("NextToken").asString();
        assertRefused("InvalidPaginationTokenException", () -> templates.list(REGION, MANAGEMENT,
                mapper.createObjectNode().put("NextToken", token).put("AwsRegion", "eu-west-1")));
        page = templates.list(REGION, MANAGEMENT, mapper.createObjectNode().put("MaxResults", 1)
                .put("NextToken", token));
        assertEquals("vpc", page.path(list).get(0).path("ServiceCode").asString());
        assertTrue(page.path("NextToken").isMissingNode());

        templates.delete(REGION, MANAGEMENT, request("eu-west-1", "codebuild", BUILDS, 0));
        assertRefused("NoSuchResourceException",
                () -> templates.delete(REGION, MANAGEMENT, request("eu-west-1", "codebuild", BUILDS, 0)));
        assertRefused("NoSuchResourceException",
                () -> templates.get(REGION, MANAGEMENT, request("eu-west-1", "codebuild", BUILDS, 0)));
    }

    @Test
    void aTemplateHoldsTenRequests() {
        String[] regions = {"us-east-1", "us-east-2", "us-west-1", "us-west-2", "eu-west-1", "eu-west-2",
                "eu-west-3", "eu-central-1", "eu-north-1", "sa-east-1"};
        for (String region : regions) {
            templates.put(REGION, MANAGEMENT, request(region, "codebuild", BUILDS, 6000));
        }
        assertRefused("QuotaExceededException",
                () -> templates.put(REGION, MANAGEMENT, request("ca-central-1", "codebuild", BUILDS, 6000)));
        templates.put(REGION, MANAGEMENT, request("us-east-1", "codebuild", BUILDS, 7000));
    }

    @Test
    void invalidRequestsAreRefused() {
        assertRefused("NoSuchResourceException",
                () -> templates.put(REGION, MANAGEMENT, request("eu-west-1", "codebuild", "L-00000000", 1)));
        assertRefused("IllegalArgumentException",
                () -> templates.put(REGION, MANAGEMENT, request("nowhere-1", "codebuild", BUILDS, 1)));
        assertRefused("IllegalArgumentException",
                () -> templates.put(REGION, MANAGEMENT, request("eu-west-1", "codebuild", BUILDS, -1)));
    }

    @Test
    void onlyAManagementAccountWithTrustedAccessUsesTemplates() {
        assertRefused("TemplatesNotAvailableInRegionException", () -> templates.association("eu-west-1", MANAGEMENT));
        assertRefused("AccessDeniedException", () -> templates.association(REGION, MEMBER));
        when(organizations.findOrganization("444455556666")).thenReturn(Optional.empty());
        assertRefused("NoAvailableOrganizationException", () -> templates.association(REGION, "444455556666"));
        organization.setFeatureSet("CONSOLIDATED_BILLING");
        assertRefused("OrganizationNotInAllFeaturesModeException", () -> templates.associate(REGION, MANAGEMENT));
        organization.getEnabledServicePrincipals().clear();
        assertRefused("AWSServiceAccessNotEnabledException", () -> templates.associate(REGION, MANAGEMENT));
    }
}
