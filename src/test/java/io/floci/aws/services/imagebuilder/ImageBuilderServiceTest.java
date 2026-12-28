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
                null,
                regionResolver,
                clock);
    }

    @Test
    void createGetUpdateDeleteLifecycle() {
        ObjectNode createBody = MAPPER.createObjectNode()
                .put("name", "MyInfra-Config")
                .put("instanceProfileName", "EC2InstanceProfileForImageBuilder")
                .put("description", "Initial description")
                .put("clientToken", "tok-create-1")
                .put("subnetId", "subnet-12345")
                .put("terminateInstanceOnFailure", true);
        createBody.putArray("instanceTypes").add("t3.medium").add("m5.large");
        createBody.putObject("tags").put("env", "dev");
        createBody.putObject("resourceTags").put("owner", "platform");

        ObjectNode created = service.createInfrastructureConfiguration(createBody, REGION);
        String arn = created.get("infrastructureConfigurationArn").stringValue();
        assertTrue(arn.endsWith(":imagebuilder:us-east-1:000000000000:infrastructure-configuration/myinfra-config"));
        assertEquals("tok-create-1", created.get("clientToken").stringValue());
        assertNotNull(created.get("requestId").stringValue());

        ObjectNode fetched = service.getInfrastructureConfiguration(arn, REGION)
                .withObject("infrastructureConfiguration");
        assertEquals("MyInfra-Config", fetched.get("name").stringValue());
        assertEquals("Initial description", fetched.get("description").stringValue());
        assertEquals("EC2InstanceProfileForImageBuilder", fetched.get("instanceProfileName").stringValue());
        assertEquals("dev", fetched.path("tags").get("env").stringValue());
        assertEquals("platform", fetched.path("resourceTags").get("owner").stringValue());
        assertTrue(fetched.get("terminateInstanceOnFailure").booleanValue());

        ObjectNode updateBody = MAPPER.createObjectNode()
                .put("infrastructureConfigurationArn", arn)
                .put("instanceProfileName", "UpdatedProfile")
                .put("description", "Updated description")
                .put("clientToken", "tok-update-1");
        ObjectNode updated = service.updateInfrastructureConfiguration(updateBody, REGION);
        assertEquals(arn, updated.get("infrastructureConfigurationArn").stringValue());

        ObjectNode afterUpdate = service.getInfrastructureConfiguration(arn, REGION)
                .withObject("infrastructureConfiguration");
        assertEquals("UpdatedProfile", afterUpdate.get("instanceProfileName").stringValue());
        assertEquals("Updated description", afterUpdate.get("description").stringValue());
        assertEquals("dev", afterUpdate.path("tags").get("env").stringValue());

        ObjectNode deleted = service.deleteInfrastructureConfiguration(arn, REGION);
        assertEquals(arn, deleted.get("infrastructureConfigurationArn").stringValue());

        AwsException notFound = assertThrows(AwsException.class,
                () -> service.getInfrastructureConfiguration(arn, REGION));
        assertEquals("ResourceNotFoundException", notFound.getErrorCode());
        assertEquals(404, notFound.getHttpStatus());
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
    void duplicateNameWithDifferentTokenFails() {
        ObjectNode first = MAPPER.createObjectNode()
                .put("name", "DupConfig")
                .put("instanceProfileName", "profile-a")
                .put("clientToken", "tok-1");
        service.createInfrastructureConfiguration(first, REGION);

        ObjectNode second = MAPPER.createObjectNode()
                .put("name", "dupconfig")
                .put("instanceProfileName", "profile-a")
                .put("clientToken", "tok-2");
        AwsException ex = assertThrows(AwsException.class,
                () -> service.createInfrastructureConfiguration(second, REGION));
        assertEquals("ResourceAlreadyExistsException", ex.getErrorCode());
    }

    @Test
    void listSupportsNameFilterAndPagination() {
        for (int i = 1; i <= 3; i++) {
            ObjectNode body = MAPPER.createObjectNode()
                    .put("name", "infra-" + i)
                    .put("instanceProfileName", "profile-" + i)
                    .put("clientToken", "tok-" + i);
            service.createInfrastructureConfiguration(body, REGION);
        }

        ObjectNode page1Req = MAPPER.createObjectNode().put("maxResults", 2);
        ObjectNode page1 = service.listInfrastructureConfigurations(page1Req, REGION);
        assertEquals(2, page1.path("infrastructureConfigurationSummaryList").size());
        assertNotNull(page1.get("nextToken"));

        ObjectNode page2Req = MAPPER.createObjectNode()
                .put("maxResults", 2)
                .put("nextToken", page1.get("nextToken").stringValue());
        ObjectNode page2 = service.listInfrastructureConfigurations(page2Req, REGION);
        assertEquals(1, page2.path("infrastructureConfigurationSummaryList").size());

        ObjectNode filterReq = MAPPER.createObjectNode();
        ArrayNode filters = filterReq.putArray("filters");
        ObjectNode nameFilter = filters.addObject().put("name", "name");
        nameFilter.putArray("values").add("infra-2");
        ObjectNode filtered = service.listInfrastructureConfigurations(filterReq, REGION);
        assertEquals(1, filtered.path("infrastructureConfigurationSummaryList").size());
        assertEquals("infra-2",
                filtered.path("infrastructureConfigurationSummaryList").get(0).get("name").stringValue());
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
    void missingRequiredParametersRejected() {
        ObjectNode missingName = MAPPER.createObjectNode()
                .put("instanceProfileName", "profile-a")
                .put("clientToken", "tok");
        assertEquals("InvalidParameterException",
                assertThrows(AwsException.class,
                        () -> service.createInfrastructureConfiguration(missingName, REGION)).getErrorCode());

        ObjectNode missingProfile = MAPPER.createObjectNode()
                .put("name", "no-profile")
                .put("clientToken", "tok");
        assertEquals("InvalidParameterException",
                assertThrows(AwsException.class,
                        () -> service.createInfrastructureConfiguration(missingProfile, REGION)).getErrorCode());

        ObjectNode missingToken = MAPPER.createObjectNode()
                .put("name", "no-token")
                .put("instanceProfileName", "profile-a");
        assertEquals("InvalidParameterException",
                assertThrows(AwsException.class,
                        () -> service.createInfrastructureConfiguration(missingToken, REGION)).getErrorCode());
    }
}
