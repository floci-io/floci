package io.floci.aws.services.servicequotas;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ServiceQuotasServiceTest {

    private static final String ACCOUNT_ID = "000000000000";

    private final ServiceQuotasService service =
            new ServiceQuotasService(new InMemoryStorageFactory(ACCOUNT_ID), JacksonConfig.jsonMapper(), defaultConfig());

    static EmulatorConfig defaultConfig() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().servicequotas().standardOnDemandVcpus()).thenReturn(5);
        when(config.services().servicequotas().rulesPerSecurityGroup()).thenReturn(60);
        return config;
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, Integer.MIN_VALUE})
    void rejectsNegativeVcpuSettingsBeforeOpeningStorage(int value) {
        EmulatorConfig config = defaultConfig();
        when(config.services().servicequotas().standardOnDemandVcpus()).thenReturn(value);
        StorageFactory storageFactory = mock(StorageFactory.class);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new ServiceQuotasService(storageFactory, JacksonConfig.jsonMapper(), config));
        assertTrue(error.getMessage().contains("floci.services.servicequotas.standard-on-demand-vcpus"));
        verifyNoInteractions(storageFactory);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, Integer.MAX_VALUE})
    void nonnegativeBoundarySettingsApplyWithoutChangingAwsDefaults(int value) {
        EmulatorConfig config = defaultConfig();
        when(config.services().servicequotas().standardOnDemandVcpus()).thenReturn(value);
        ServiceQuotasService configured = new ServiceQuotasService(
                new InMemoryStorageFactory(ACCOUNT_ID), JacksonConfig.jsonMapper(), config);
        String code = "L-1216C47A";
        assertEquals((double) value, configured.getServiceQuota("ec2", code, "us-east-1", ACCOUNT_ID)
                .path("Quota").path("Value").asDouble());
        assertEquals((double) value, configured.listServiceQuotas("ec2", code, null, null, null, "us-east-1", ACCOUNT_ID)
                .path("Quotas").get(0).path("Value").asDouble());
        assertEquals(5.0, configured.getAwsDefaultServiceQuota("ec2", code, "us-east-1", ACCOUNT_ID)
                .path("Quota").path("Value").asDouble());
        assertEquals(5.0, configured.listAwsDefaultServiceQuotas("ec2", code, null, null, "us-east-1", ACCOUNT_ID)
                .path("Quotas").get(0).path("Value").asDouble());
    }

    @Test
    void syntheticQuotaCodesAreStableAndWellFormed() {
        String code = ServiceQuotasService.syntheticQuotaCode("widgetfactory", "Resources per Region");
        assertEquals(code, ServiceQuotasService.syntheticQuotaCode("widgetfactory", "Resources per Region"));
        assertTrue(code.matches("L-[0-9A-F]{8}"), code);
    }

    @Test
    void everyListedQuotaResolvesThroughGetServiceQuota() {
        for (String serviceCode : List.of("codebuild", "lambda", "widgetfactory")) {
            for (ServiceQuotasService.QuotaDefinition quota : service.quotasFor(serviceCode)) {
                ObjectNode response = service.getServiceQuota(
                        serviceCode, quota.quotaCode(), "us-east-1", "000000000000");
                assertEquals(quota.quotaCode(), response.path("Quota").path("QuotaCode").asString());
                assertTrue(response.path("Quota").path("Value").asDouble() >= 60.0);
            }
        }
    }

    @Test
    void ec2StandardQuotaRetainsCanonicalMetadataWhenListingAndReading() {
        String code = "L-1216C47A";
        String name = "Running On-Demand Standard (A, C, D, H, I, M, R, T, Z) instances";
        JsonNode quota = assertDoesNotThrow(() ->
                service.getServiceQuota("ec2", code, "us-east-1", ACCOUNT_ID)).path("Quota");
        assertEquals(code, quota.path("QuotaCode").asString());
        assertEquals(name, quota.path("QuotaName").asString());
        assertEquals(5.0, quota.path("Value").asDouble());
        assertTrue(quota.path("Adjustable").asBoolean());
        assertTrue(quota.path("GlobalQuota").isBoolean());
        assertFalse(quota.path("GlobalQuota").asBoolean());
        assertEquals("ACCOUNT", quota.path("QuotaAppliedAtLevel").asString());
        assertEquals("arn:aws:servicequotas:us-east-1:" + ACCOUNT_ID + ":ec2/" + code,
                quota.path("QuotaArn").asString());
        JsonNode listed = service.listServiceQuotas("ec2", null, null, null, 100, "us-east-1", ACCOUNT_ID).path("Quotas");
        assertEquals(4, listed.size());
        int matching = 0;
        for (JsonNode entry : listed) {
            if (code.equals(entry.path("QuotaCode").asString())) {
                assertEquals(quota, entry);
                matching++;
            }
        }
        assertEquals(1, matching);
    }

    @Test
    void codebuildIncludesConcurrentlyRunningBuilds() {
        List<String> codes = service.quotasFor("codebuild").stream()
                .map(ServiceQuotasService.QuotaDefinition::quotaCode)
                .toList();
        assertTrue(codes.contains("L-2DC20C30"), codes.toString());
    }

    @Test
    void vpcResolvesRealQuotaCodesWithNamesThroughGetAndList() {
        Map<String, String> want = Map.of(
                "L-FE5A380F", "NAT gateways per Availability Zone",
                "L-2AEEBF1A", "Rules per network ACL",
                "L-0EA8095F", "Inbound or outbound rules per security group");
        Map<String, Double> defaults = Map.of("L-FE5A380F", 5.0, "L-2AEEBF1A", 20.0,
                "L-0EA8095F", 60.0);
        for (Map.Entry<String, String> e : want.entrySet()) {
            JsonNode quota = service.getServiceQuota("vpc", e.getKey(), "us-east-1", "000000000000").path("Quota");
            assertEquals(e.getKey(), quota.path("QuotaCode").asString());
            assertEquals(e.getValue(), quota.path("QuotaName").asString());
            assertEquals(defaults.get(e.getKey()), quota.path("Value").asDouble());
            assertEquals("Amazon Virtual Private Cloud (Amazon VPC)", quota.path("ServiceName").asString());
        }
        Map<String, String> listed = new HashMap<>();
        service.listServiceQuotas("vpc", null, null, null, 100, "us-east-1", "000000000000").withArray("Quotas")
                .forEach(q -> listed.put(q.path("QuotaCode").asString(), q.path("QuotaName").asString()));
        want.forEach((code, name) -> assertEquals(name, listed.get(code), listed.toString()));
        assertEquals(want.size() + 3, listed.size(), "synthetic quotas still appended: " + listed);
    }

    @Test
    void configuredSecurityGroupRuleQuotaChangesAppliedValueButNotAwsDefault() {
        EmulatorConfig config = defaultConfig();
        when(config.services().servicequotas().rulesPerSecurityGroup()).thenReturn(80);
        ServiceQuotasService configured = new ServiceQuotasService(
                new InMemoryStorageFactory(ACCOUNT_ID), JacksonConfig.jsonMapper(), config);
        String code = "L-0EA8095F";
        assertEquals(80.0, configured.getServiceQuota("vpc", code, "us-east-1", ACCOUNT_ID)
                .path("Quota").path("Value").asDouble());
        assertEquals(80.0, configured.listServiceQuotas("vpc", code, null, null, null, "us-east-1", ACCOUNT_ID)
                .path("Quotas").get(0).path("Value").asDouble());
        assertEquals(60.0, configured.getAwsDefaultServiceQuota("vpc", code, "us-east-1", ACCOUNT_ID)
                .path("Quota").path("Value").asDouble());
    }

    @Test
    void vpcUnknownQuotaCodeStillThrowsNoSuchResource() {
        AwsException e = assertThrows(AwsException.class,
                () -> service.getServiceQuota("vpc", "L-DOESNOTEX", "us-east-1", "000000000000"));
        assertEquals("NoSuchResourceException", e.getErrorCode());
    }

    @Test
    void getServiceQuota_unknownCode_throwsNoSuchResource() {
        AwsException e = assertThrows(AwsException.class,
                () -> service.getServiceQuota("codebuild", "L-DOESNOTEX", "us-east-1", "000000000000"));
        assertEquals("NoSuchResourceException", e.getErrorCode());
    }

    /**
     * Unknown-but-well-formed service codes deliberately generate a quota catalog, so a code that
     * cannot name a service at all has to be rejected up front — otherwise "!!!" comes back with
     * three invented quotas instead of an error. The model constrains ServiceCode to at most 63
     * characters matching {@code [a-zA-Z][a-zA-Z0-9-]{1,63}}.
     */
    @Test
    void malformedServiceCodeIsRejected() {
        for (String bad : List.of("!!!", "1codebuild", "-codebuild", "code build", "c", "a".repeat(64))) {
            AwsException listing = assertThrows(AwsException.class,
                    () -> service.listServiceQuotas(bad, null, null, null, null, "us-east-1", "000000000000"),
                    "expected ListServiceQuotas to reject " + bad);
            assertEquals("IllegalArgumentException", listing.getErrorCode(), bad);
            assertEquals(400, listing.getHttpStatus(), bad);

            AwsException get = assertThrows(AwsException.class,
                    () -> service.getServiceQuota(bad, "L-2DC20C30", "us-east-1", "000000000000"),
                    "expected GetServiceQuota to reject " + bad);
            assertEquals("IllegalArgumentException", get.getErrorCode(), bad);
        }
    }

    @Test
    void wellFormedServiceCodesAreStillAccepted() {
        // Including an unknown-but-valid code: generating a catalog for those is deliberate.
        for (String good : List.of("codebuild", "widgetfactory", "elasticloadbalancing", "AWS-Thing", "ec")) {
            assertTrue(service.listServiceQuotas(good, null, null, null, null, "us-east-1", ACCOUNT_ID)
                    .withArray("Quotas").size() > 0, good);
        }
    }

    @Test
    void requestedIncreaseIsReadableBackById() {
        ObjectNode created = service.requestServiceQuotaIncrease(
                "codebuild", "L-2DC20C30", 9000.0, null, "us-east-1", ACCOUNT_ID)
                .withObject("RequestedQuota");
        String id = created.path("Id").asString();

        ObjectNode read = service.getRequestedServiceQuotaChange(id, "us-east-1", ACCOUNT_ID).withObject("RequestedQuota");
        assertEquals(id, read.path("Id").asString());
        assertEquals("codebuild", read.path("ServiceCode").asString());
        assertEquals("L-2DC20C30", read.path("QuotaCode").asString());
        assertEquals("Concurrently running builds", read.path("QuotaName").asString());
        assertEquals(9000.0, read.path("DesiredValue").asDouble());
        assertEquals("PENDING", read.path("Status").asString());
    }

    @Test
    void repeatedRequestsForTheSameQuotaReturnResourceAlreadyExists() {
        service.requestServiceQuotaIncrease(
                "codebuild", "L-2DC20C30", 9000.0, null, "us-east-1", ACCOUNT_ID);
        AwsException e = assertThrows(AwsException.class, () -> service.requestServiceQuotaIncrease(
                "codebuild", "L-2DC20C30", 9500.0, null, "us-east-1", ACCOUNT_ID));
        assertEquals("ResourceAlreadyExistsException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
    }

    @Test
    void requestStoredInOneRegionIsNotVisibleInAnother() {
        String id = service.requestServiceQuotaIncrease(
                "codebuild", "L-2DC20C30", 9000.0, null, "us-east-1", ACCOUNT_ID)
                .path("RequestedQuota").path("Id").asString();

        AwsException e = assertThrows(AwsException.class,
                () -> service.getRequestedServiceQuotaChange(id, "eu-west-1", ACCOUNT_ID));
        assertEquals("NoSuchResourceException", e.getErrorCode());
    }

    @Test
    void historyListsOnlyTheRequestedQuota() {
        service.requestServiceQuotaIncrease(
                "codebuild", "L-2DC20C30", 9000.0, null, "us-east-1", ACCOUNT_ID);
        service.requestServiceQuotaIncrease(
                "lambda", "L-B99A9384", 8000.0, null, "us-east-1", ACCOUNT_ID);

        JsonNode codebuild = service.listRequestedServiceQuotaChangeHistoryByQuota(
                "codebuild", "L-2DC20C30", null, null, "us-east-1", ACCOUNT_ID);
        assertEquals(1, codebuild.path("RequestedQuotas").size());
        assertEquals("codebuild", codebuild.path("RequestedQuotas").get(0).path("ServiceCode").asString());

        JsonNode lambda = service.listRequestedServiceQuotaChangeHistoryByQuota(
                "lambda", "L-B99A9384", null, null, "us-east-1", ACCOUNT_ID);
        assertEquals(1, lambda.path("RequestedQuotas").size());
        assertEquals("lambda", lambda.path("RequestedQuotas").get(0).path("ServiceCode").asString());
    }

    @Test
    void missingRequestIdThrowsIllegalArgument() {
        AwsException empty = assertThrows(AwsException.class,
                () -> service.getRequestedServiceQuotaChange("", "us-east-1", ACCOUNT_ID));
        assertEquals("IllegalArgumentException", empty.getErrorCode());
        assertEquals(400, empty.getHttpStatus());
        AwsException nullId = assertThrows(AwsException.class,
                () -> service.getRequestedServiceQuotaChange(null, "us-east-1", ACCOUNT_ID));
        assertEquals("IllegalArgumentException", nullId.getErrorCode());
    }

    @Test
    void unknownRequestIdThrowsNoSuchResource() {
        AwsException e = assertThrows(AwsException.class,
                () -> service.getRequestedServiceQuotaChange("DEADBEEF", "us-east-1", ACCOUNT_ID));
        assertEquals("NoSuchResourceException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
    }

    private static ObjectNode json() {
        return JacksonConfig.jsonMapper().createObjectNode();
    }

    @Test
    void aSupportCaseIsOpenedOnceAndKeepsTheRequestOpen() {
        String id = service.requestServiceQuotaIncrease("codebuild", "L-2DC20C30", 6000.0, null,
                "us-east-1", ACCOUNT_ID).path("RequestedQuota").path("Id").asString();
        service.createSupportCase(json().put("RequestId", id), "us-east-1", ACCOUNT_ID);
        JsonNode requested = service.getRequestedServiceQuotaChange(id, "us-east-1", ACCOUNT_ID).path("RequestedQuota");
        assertEquals("CASE_OPENED", requested.path("Status").asString());
        assertTrue(requested.path("CaseId").asString().startsWith("case-" + ACCOUNT_ID + "-"));
        assertEquals("ResourceAlreadyExistsException", assertThrows(AwsException.class,
                () -> service.createSupportCase(json().put("RequestId", id), "us-east-1", ACCOUNT_ID)).getErrorCode());
        assertEquals("ResourceAlreadyExistsException", assertThrows(AwsException.class,
                () -> service.requestServiceQuotaIncrease("codebuild", "L-2DC20C30", 7000.0, null,
                        "us-east-1", ACCOUNT_ID)).getErrorCode());
        assertEquals("NoSuchResourceException", assertThrows(AwsException.class,
                () -> service.createSupportCase(json().put("RequestId", "absent"), "us-east-1", ACCOUNT_ID))
                .getErrorCode());
    }

    @Test
    void historyOfEveryQuotaIsFiltered() {
        service.requestServiceQuotaIncrease("codebuild", "L-2DC20C30", 6000.0, null, "us-east-1", ACCOUNT_ID);
        service.requestServiceQuotaIncrease("vpc", "L-FE5A380F", 10.0, null, "us-east-1", ACCOUNT_ID);
        service.requestServiceQuotaIncrease("vpc", "L-FE5A380F", 10.0, null, "eu-west-1", ACCOUNT_ID);
        assertEquals(2, historySize(json()));
        assertEquals(1, historySize(json().put("ServiceCode", "vpc")));
        assertEquals(2, historySize(json().put("Status", "PENDING").put("QuotaRequestedAtLevel", "ALL")));
        assertEquals(0, historySize(json().put("Status", "APPROVED")));
        assertEquals(0, historySize(json().put("QuotaRequestedAtLevel", "RESOURCE")));
        assertEquals(1, historySize(json().put("MaxResults", 1)));
        String token = service.listRequestedServiceQuotaChangeHistory(json().put("MaxResults", 1), "us-east-1",
                ACCOUNT_ID).path("NextToken").asString();
        assertEquals(1, historySize(json().put("NextToken", token)));
        assertEquals("InvalidPaginationTokenException", assertThrows(AwsException.class,
                () -> historySize(json().put("NextToken", token).put("ServiceCode", "vpc"))).getErrorCode());
        assertEquals("InvalidPaginationTokenException", assertThrows(AwsException.class,
                () -> service.listServices(token, null)).getErrorCode());
        assertEquals("IllegalArgumentException", assertThrows(AwsException.class,
                () -> historySize(json().put("Status", "OTHER"))).getErrorCode());
    }

    @Test
    void aRequestForAResourceIsInTheHistoryOfItsLevel() {
        service.requestServiceQuotaIncrease("codebuild", "L-2DC20C30", 6000.0, "*", "us-east-1", ACCOUNT_ID);
        assertEquals(1, historySize(json().put("QuotaRequestedAtLevel", "RESOURCE")));
        assertEquals(1, historySize(json().put("QuotaRequestedAtLevel", "ALL")));
        assertEquals(0, historySize(json()));
    }

    private int historySize(JsonNode request) {
        return service.listRequestedServiceQuotaChangeHistory(request, "us-east-1", ACCOUNT_ID)
                .path("RequestedQuotas").size();
    }

    @Test
    void quotasAreTaggedByTheirArn() {
        String arn = service.getServiceQuota("codebuild", "L-2DC20C30", "us-east-1", ACCOUNT_ID)
                .path("Quota").path("QuotaArn").asString();
        ObjectNode tag = json().put("ResourceARN", arn);
        tag.putArray("Tags").addObject().put("Key", "env").put("Value", "dev");
        tag.withArray("Tags").addObject().put("Key", "team").put("Value", "");
        service.tagResource(tag, "us-east-1", ACCOUNT_ID);
        ObjectNode untag = json().put("ResourceARN", arn);
        untag.putArray("TagKeys").add("team");
        service.untagResource(untag, "us-east-1", ACCOUNT_ID);
        assertEquals("[{\"Key\":\"env\",\"Value\":\"dev\"}]", service.listTagsForResource(
                json().put("ResourceARN", arn), "us-east-1", ACCOUNT_ID).path("Tags").toString());

        ObjectNode fifty = json().put("ResourceARN", arn);
        fifty.putArray("Tags");
        for (int i = 0; i < 50; i++) {
            fifty.withArray("Tags").addObject().put("Key", "key" + i).put("Value", "");
        }
        assertEquals("TooManyTagsException", assertThrows(AwsException.class,
                () -> service.tagResource(fifty, "us-east-1", ACCOUNT_ID)).getErrorCode());
        ObjectNode reserved = json().put("ResourceARN", arn);
        reserved.putArray("Tags").addObject().put("Key", "aws:env").put("Value", "dev");
        assertEquals("IllegalArgumentException", assertThrows(AwsException.class,
                () -> service.tagResource(reserved, "us-east-1", ACCOUNT_ID)).getErrorCode());
        for (String other : List.of(arn.replace("L-2DC20C30", "L-00000000"), arn.replace("us-east-1", "eu-west-1"),
                arn.replace(ACCOUNT_ID, "111122223333"))) {
            assertEquals("NoSuchResourceException", assertThrows(AwsException.class, () -> service.listTagsForResource(
                    json().put("ResourceARN", other), "us-east-1", ACCOUNT_ID)).getErrorCode());
        }
    }
}
