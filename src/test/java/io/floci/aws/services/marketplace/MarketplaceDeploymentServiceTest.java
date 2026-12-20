package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MarketplaceDeploymentServiceTest {
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private AccountAwareStorageBackend<JsonNode> parameters;
    private MarketplaceDeploymentService service;

    @BeforeEach
    void setUp() {
        parameters = AccountAwareStorageBackend.inMemory("000000000000");
        service = new MarketplaceDeploymentService(
                mapper, parameters, AccountAwareStorageBackend.inMemory("000000000000"));
    }

    /**
     * IAM reads the tags of the deployment parameter an ARN names, in place in the ARN's account; nothing for another
     * account, another parameter or another service.
     */
    @Test
    void iamReadsTheTagsOfTheDeploymentParameterAnArnNames() throws Exception {
        JsonNode put = service.putDeploymentParameter("AWSMarketplace", "prod-1", mapper.readTree(
                "{\"agreementId\":\"agr-1\",\"deploymentParameter\":{\"name\":\"ApiKey\",\"secretString\":\"one\"},"
                        + "\"tags\":{\"team\":\"data\"}}"), "us-east-1", "000000000000");
        String arn = JsonNodes.asText(put.path("resourceArn"));

        assertEquals(Map.of("team", "data"), service.storedTags(arn));
        assertEquals(Map.of(), service.storedTags(arn.replace("000000000000", "111111111111")));
        assertEquals(Map.of(), service.storedTags(arn.substring(0, arn.lastIndexOf('/') + 1) + "dp-absent"));
        assertEquals(Map.of(), service.storedTags(arn.replace(":aws-marketplace:", ":sqs:")));
    }

    @Test
    void clientTokenRejectsChangedPayload() throws Exception {
        String token = "12345678901234567890123456789012";
        JsonNode first = mapper.readTree("{\"agreementId\":\"agr-1\",\"clientToken\":\"" + token
                + "\",\"deploymentParameter\":{\"name\":\"ApiKey\",\"secretString\":\"one\"}}");
        JsonNode changed = mapper.readTree("{\"agreementId\":\"agr-1\",\"clientToken\":\"" + token
                + "\",\"deploymentParameter\":{\"name\":\"ApiKey\",\"secretString\":\"two\"}}");
        service.putDeploymentParameter("AWSMarketplace", "prod-1", first, "us-east-1", "000000000000");
        assertThrows(AwsException.class, () -> service.putDeploymentParameter(
                "AWSMarketplace", "prod-1", changed, "us-east-1", "000000000000"));
    }

    @Test
    void expiredParameterGetsNewIdentity() throws Exception {
        JsonNode expired = mapper.readTree("{\"agreementId\":\"agr-1\",\"expirationDate\":"
                + (Instant.now().minusSeconds(60).toEpochMilli() / 1000.0)
                + ",\"deploymentParameter\":{\"name\":\"ApiKey\",\"secretString\":\"one\"}}");
        String oldId = service.putDeploymentParameter("AWSMarketplace", "prod-1", expired,
                "us-east-1", "000000000000").path("deploymentParameterId").asString();
        JsonNode fresh = mapper.readTree("{\"agreementId\":\"agr-1\",\"deploymentParameter\":{\"name\":\"ApiKey\",\"secretString\":\"two\"}}");
        String newId = service.putDeploymentParameter("AWSMarketplace", "prod-1", fresh,
                "us-east-1", "000000000000").path("deploymentParameterId").asString();
        assertNotEquals(oldId, newId);
    }

    @Test
    void expiredParameterInvalidatesCachedClientTokenReplay() throws Exception {
        String token = "12345678901234567890123456789012";
        JsonNode request = mapper.readTree("{\"agreementId\":\"agr-1\",\"clientToken\":\"" + token
                + "\",\"deploymentParameter\":{\"name\":\"ApiKey\",\"secretString\":\"one\"}}");
        String oldId = service.putDeploymentParameter("AWSMarketplace", "prod-1", request,
                "us-east-1", "000000000000").path("deploymentParameterId").asString();

        String key = "AWSMarketplace/prod-1/agr-1/ApiKey";
        ObjectNode stored = (ObjectNode) parameters.get(key).orElseThrow().deepCopy();
        stored.put("expirationDate", Instant.now().minusSeconds(60).toString());
        parameters.put(key, stored);

        String newId = service.putDeploymentParameter("AWSMarketplace", "prod-1", request,
                "us-east-1", "000000000000").path("deploymentParameterId").asString();

        assertNotEquals(oldId, newId);
    }

    @Test
    void tagOperationsRejectWrongRegion() throws Exception {
        JsonNode request = mapper.readTree("{\"agreementId\":\"agr-1\",\"deploymentParameter\":{\"name\":\"ApiKey\",\"secretString\":\"one\"}}");
        String arn = service.putDeploymentParameter("AWSMarketplace", "prod-1", request,
                "us-east-1", "000000000000").path("resourceArn").asString();
        AwsException error = assertThrows(AwsException.class,
                () -> service.listTagsForResource(arn, "us-west-2"));
        assertEquals("ValidationException", error.getErrorCode());
    }
}
