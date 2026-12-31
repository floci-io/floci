package io.floci.aws.services.imagebuilder;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImageBuilderServiceTest {

    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ImageBuilderService service;

    @BeforeEach
    void setUp() {
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        Clock clock = Clock.fixed(Instant.parse("2026-12-27T12:00:00Z"), ZoneOffset.UTC);
        service = new ImageBuilderService(
                AccountAwareStorageBackend.inMemory("000000000000"),
                AccountAwareStorageBackend.inMemory("000000000000"),
                regionResolver,
                clock);
    }

    @Test
    void createGetUpdateDeleteLifecycle() {
        ObjectNode createBody = MAPPER.createObjectNode()
                .put("name", "MyInfra_Config Test")
                .put("instanceProfileName", "EC2InstanceProfileForImageBuilder")
                .put("description", "Initial description")
                .put("clientToken", "tok-create-1")
                .put("subnetId", "subnet-12345")
                .put("terminateInstanceOnFailure", true)
                .put("terminateInstanceOnCompletion", false)
                .put("parentInstance", "i-0123456789abcdef0");
        createBody.putArray("instanceTypes").add("t3.medium").add("m5.large");
        createBody.putObject("placement").put("availabilityZone", "us-east-1a");
        createBody.putObject("tags").put("env", "dev");
        createBody.putObject("resourceTags").put("owner", "platform");

        ObjectNode created = service.createInfrastructureConfiguration(createBody, REGION);
        String arn = created.get("infrastructureConfigurationArn").stringValue();
        assertTrue(arn.endsWith(":imagebuilder:us-east-1:000000000000:infrastructure-configuration/myinfra-config-test"));
        assertEquals("tok-create-1", created.get("clientToken").stringValue());
        assertNotNull(created.get("requestId").stringValue());

        ObjectNode fetched = service.getInfrastructureConfiguration(arn, REGION)
                .withObject("infrastructureConfiguration");
        assertEquals("MyInfra_Config Test", fetched.get("name").stringValue());
        assertEquals("Initial description", fetched.get("description").stringValue());
        assertEquals("EC2InstanceProfileForImageBuilder", fetched.get("instanceProfileName").stringValue());
        assertEquals("dev", fetched.path("tags").get("env").stringValue());
        assertEquals("platform", fetched.path("resourceTags").get("owner").stringValue());
        assertTrue(fetched.get("terminateInstanceOnFailure").booleanValue());
        assertEquals(false, fetched.get("terminateInstanceOnCompletion").booleanValue());
        assertEquals("i-0123456789abcdef0", fetched.get("parentInstance").stringValue());
        assertEquals("us-east-1a", fetched.path("placement").get("availabilityZone").stringValue());

        ObjectNode updateBody = MAPPER.createObjectNode()
                .put("infrastructureConfigurationArn", arn)
                .put("instanceProfileName", "UpdatedProfile")
                .put("description", "Updated description")
                .put("clientToken", "tok-update-1")
                .put("terminateInstanceOnCompletion", true)
                .put("parentInstance", "i-fedcba9876543210");
        ObjectNode updated = service.updateInfrastructureConfiguration(updateBody, REGION);
        assertEquals(arn, updated.get("infrastructureConfigurationArn").stringValue());

        ObjectNode afterUpdate = service.getInfrastructureConfiguration(arn, REGION)
                .withObject("infrastructureConfiguration");
        assertEquals("UpdatedProfile", afterUpdate.get("instanceProfileName").stringValue());
        assertEquals("Updated description", afterUpdate.get("description").stringValue());
        assertEquals(true, afterUpdate.get("terminateInstanceOnCompletion").booleanValue());
        assertEquals("i-fedcba9876543210", afterUpdate.get("parentInstance").stringValue());
        assertEquals("dev", afterUpdate.path("tags").get("env").stringValue());

        ObjectNode deleted = service.deleteInfrastructureConfiguration(arn, REGION);
        assertEquals(arn, deleted.get("infrastructureConfigurationArn").stringValue());

        AwsException notFound = assertThrows(AwsException.class,
                () -> service.getInfrastructureConfiguration(arn, REGION));
        assertEquals("ResourceNotFoundException", notFound.getErrorCode());
        assertEquals(404, notFound.getHttpStatus());

        AwsException reuseAfterDelete = assertThrows(AwsException.class,
                () -> service.createInfrastructureConfiguration(createBody, REGION));
        assertEquals("IdempotentParameterMismatchException", reuseAfterDelete.getErrorCode());
        assertEquals(400, reuseAfterDelete.getHttpStatus());
    }

    @Test
    void createIdempotencyAndMismatch() {
        ObjectNode body = MAPPER.createObjectNode()
                .put("name", "Idempotent-Infra")
                .put("instanceProfileName", "profile-a")
                .put("clientToken", "same-token");
        ObjectNode first = service.createInfrastructureConfiguration(body, REGION);
        ObjectNode retry = service.createInfrastructureConfiguration(body, REGION);
        assertEquals(first.get("infrastructureConfigurationArn"), retry.get("infrastructureConfigurationArn"));

        ObjectNode different = MAPPER.createObjectNode()
                .put("name", "Idempotent-Infra")
                .put("instanceProfileName", "profile-b")
                .put("clientToken", "same-token");
        AwsException mismatch = assertThrows(AwsException.class,
                () -> service.createInfrastructureConfiguration(different, REGION));
        assertEquals("IdempotentParameterMismatchException", mismatch.getErrorCode());
        assertEquals(400, mismatch.getHttpStatus());
    }

    @Test
    void dryRunValidatesFirstThenRefusesWithoutPersisting() {
        ObjectNode badDryRun = MAPPER.createObjectNode()
                .put("name", "bad/name")
                .put("instanceProfileName", "profile-a")
                .put("clientToken", "tok-dry-bad")
                .put("dryRun", true);
        AwsException badValue = assertThrows(AwsException.class,
                () -> service.createInfrastructureConfiguration(badDryRun, REGION));
        assertEquals("InvalidParameterValueException", badValue.getErrorCode());
        assertEquals(400, badValue.getHttpStatus());

        ObjectNode dryRun = MAPPER.createObjectNode()
                .put("name", "dry-run-infra")
                .put("instanceProfileName", "profile-a")
                .put("clientToken", "tok-dry")
                .put("dryRun", true);
        AwsException dry = assertThrows(AwsException.class,
                () -> service.createInfrastructureConfiguration(dryRun, REGION));
        assertEquals("DryRunOperationException", dry.getErrorCode());
        assertEquals(412, dry.getHttpStatus());

        ObjectNode list = service.listInfrastructureConfigurations(MAPPER.createObjectNode(), REGION);
        assertEquals(0, list.path("infrastructureConfigurationSummaryList").size());
    }

    @Test
    void duplicateNameNormalizingCaseSpaceAndUnderscoreFails() {
        ObjectNode first = MAPPER.createObjectNode()
                .put("name", "Dup Config")
                .put("instanceProfileName", "profile-a")
                .put("clientToken", "tok-1");
        service.createInfrastructureConfiguration(first, REGION);

        ObjectNode second = MAPPER.createObjectNode()
                .put("name", "dup_config")
                .put("instanceProfileName", "profile-a")
                .put("clientToken", "tok-2");
        AwsException ex = assertThrows(AwsException.class,
                () -> service.createInfrastructureConfiguration(second, REGION));
        assertEquals("ResourceAlreadyExistsException", ex.getErrorCode());
    }

    @Test
    void listSupportsCaseSensitiveWildcardFilterPlacementAndMax100() {
        for (int i = 1; i <= 3; i++) {
            ObjectNode body = MAPPER.createObjectNode()
                    .put("name", "Infra-" + i)
                    .put("instanceProfileName", "profile-" + i)
                    .put("clientToken", "tok-" + i);
            body.putObject("placement").put("availabilityZone", "us-east-1a");
            service.createInfrastructureConfiguration(body, REGION);
        }

        ObjectNode page1Req = MAPPER.createObjectNode().put("maxResults", 2);
        ObjectNode page1 = service.listInfrastructureConfigurations(page1Req, REGION);
        assertEquals(2, page1.path("infrastructureConfigurationSummaryList").size());
        assertEquals("us-east-1a",
                page1.path("infrastructureConfigurationSummaryList").get(0)
                        .path("placement").get("availabilityZone").stringValue());
        assertNotNull(page1.get("nextToken"));

        ObjectNode max100 = MAPPER.createObjectNode().put("maxResults", 100);
        assertEquals(3, service.listInfrastructureConfigurations(max100, REGION)
                .path("infrastructureConfigurationSummaryList").size());

        ObjectNode max101 = MAPPER.createObjectNode().put("maxResults", 101);
        assertEquals("InvalidParameterValueException",
                assertThrows(AwsException.class,
                        () -> service.listInfrastructureConfigurations(max101, REGION)).getErrorCode());

        ObjectNode unknownFilterReq = MAPPER.createObjectNode();
        unknownFilterReq.putArray("filters").addObject().put("name", "unknown")
                .putArray("values").add("foo");
        assertEquals("InvalidParameterValueException",
                assertThrows(AwsException.class,
                        () -> service.listInfrastructureConfigurations(unknownFilterReq, REGION)).getErrorCode());

        ObjectNode filterReq = MAPPER.createObjectNode();
        ArrayNode filters = filterReq.putArray("filters");
        filters.addObject().put("name", "name").putArray("values").add("Infra-*");
        assertEquals(3, service.listInfrastructureConfigurations(filterReq, REGION)
                .path("infrastructureConfigurationSummaryList").size());

        ObjectNode wrongCase = MAPPER.createObjectNode();
        wrongCase.putArray("filters").addObject().put("name", "name").putArray("values").add("infra-2");
        assertEquals(0, service.listInfrastructureConfigurations(wrongCase, REGION)
                .path("infrastructureConfigurationSummaryList").size());

        ObjectNode containsFilter = MAPPER.createObjectNode();
        containsFilter.putArray("filters").addObject().put("name", "name").putArray("values").add("*fra-2*");
        assertEquals(1, service.listInfrastructureConfigurations(containsFilter, REGION)
                .path("infrastructureConfigurationSummaryList").size());
    }

    @Test
    void tagsCrudAndUnsupportedOperations() {
        ObjectNode body = MAPPER.createObjectNode()
                .put("name", "tagged-infra")
                .put("instanceProfileName", "profile-a")
                .put("clientToken", "tok-tag");
        String arn = service.createInfrastructureConfiguration(body, REGION)
                .get("infrastructureConfigurationArn").stringValue();

        service.tagResource(REGION, arn, Map.of("k1", "v1", "k2", "v2"));
        assertEquals(Map.of("k1", "v1", "k2", "v2"), service.listTags(REGION, arn));

        service.untagResource(REGION, arn, List.of("k1"));
        assertEquals(Map.of("k2", "v2"), service.listTags(REGION, arn));

        AwsException unsupported = assertThrows(AwsException.class,
                () -> service.unsupportedBuildOperation("CreateImage"));
        assertEquals("UnsupportedOperation", unsupported.getErrorCode());
    }

    @Test
    void missingRequiredAndBadValuesReturnAwsErrorCodes() {
        ObjectNode missingName = MAPPER.createObjectNode()
                .put("instanceProfileName", "profile-a")
                .put("clientToken", "tok");
        AwsException exName = assertThrows(AwsException.class,
                () -> service.createInfrastructureConfiguration(missingName, REGION));
        assertEquals("InvalidRequestException", exName.getErrorCode());
        assertTrue(exName.getMessage().contains("['name']"));

        ObjectNode missingProfile = MAPPER.createObjectNode()
                .put("name", "no-profile")
                .put("clientToken", "tok");
        assertEquals("InvalidRequestException",
                assertThrows(AwsException.class,
                        () -> service.createInfrastructureConfiguration(missingProfile, REGION)).getErrorCode());

        ObjectNode missingToken = MAPPER.createObjectNode()
                .put("name", "no-token")
                .put("instanceProfileName", "profile-a");
        assertEquals("InvalidRequestException",
                assertThrows(AwsException.class,
                        () -> service.createInfrastructureConfiguration(missingToken, REGION)).getErrorCode());

        ObjectNode emptyDesc = MAPPER.createObjectNode()
                .put("name", "valid-name")
                .put("instanceProfileName", "profile-a")
                .put("clientToken", "tok-desc")
                .put("description", "");
        assertEquals("InvalidParameterValueException",
                assertThrows(AwsException.class,
                        () -> service.createInfrastructureConfiguration(emptyDesc, REGION)).getErrorCode());
    }
}
