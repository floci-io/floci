package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.kms.model.KmsKeySpec;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MarketplaceDataSubscriptionServiceTest {

    private static final String ACCOUNT = "123456789012";
    private static final String KEY = "arn:aws:kms:us-east-1:" + ACCOUNT + ":key/1234abcd";
    private static final String USAGE = "Usage_V1/Dataset/Usage_V1";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final S3Service s3 = mock(S3Service.class);
    private final KmsService kms = mock(KmsService.class);
    private final KmsKey key = new KmsKey();
    private final MutableClock clock = new MutableClock();
    private MarketplaceDataSubscriptionService service;

    @BeforeEach
    void setUp() {
        when(s3.getBucketOwnerAccountId(anyString())).thenReturn(ACCOUNT);
        when(s3.findBucketRegion(anyString())).thenReturn(Optional.of("us-east-1"));
        when(kms.describeKey(KEY, "us-east-1")).thenReturn(key);
        service = new MarketplaceDataSubscriptionService(mapper, AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), s3, kms, clock);
    }

    @Test
    void creatingWritesTheAccessCheckWithTheSubscriptionsKey() {
        String arn = create(request(USAGE, "reports"));

        assertTrue(arn.matches("arn:aws:aws-marketplace::" + ACCOUNT
                + ":AWSMarketplace/ReportingData/Usage_V1/DataSubscription/ds-[0-9a-z]{15}"), arn);
        ArgumentCaptor<PutObjectOptions> options = ArgumentCaptor.forClass(PutObjectOptions.class);
        verify(s3).putObject(eq("reports"), eq("AWSDataSubscriptions/access-check.json"), eq(new byte[0]),
                anyString(), any(), options.capture());
        assertEquals(KEY, options.getValue().getSseKmsKeyId());
        JsonNode details = service.get(byIdentifier(arn));
        assertEquals("Created", details.path("deliveryStatus").asString());
        assertTrue(details.path("createTimestamp").isNumber());
        assertFalse(details.has("deliveryCompleteness"));
        assertFalse(details.has("tags"));
    }

    @Test
    void aClientTokenIsGoodFor24Hours() {
        ObjectNode request = request(USAGE, "reports").put("clientToken", "token-1");
        String first = create(request);

        assertEquals(first, create(request));
        assertCode("IdempotentParameterMismatchException",
                request(USAGE, "other").put("clientToken", "token-1"));
        service.delete(byIdentifier(first));
        clock.advance(Duration.ofHours(24));
        assertNotEquals(first, create(request));
    }

    @Test
    void anActiveSubscriptionHoldsItsDatasetAndBucket() {
        String first = create(request(USAGE, "reports"));

        assertCode("ConflictException", request(USAGE, "reports"));
        create(request("TaxItem_V1/Dataset/Tax_V1", "reports"));
        create(request(USAGE, "other"));
        service.delete(byIdentifier(first));
        create(request(USAGE, "reports"));
    }

    @Test
    void aDatasetHasUpTo100ActiveSubscriptions() {
        String first = create(request(USAGE, "reports-0"));
        for (int i = 1; i < 100; i++) {
            create(request(USAGE, "reports-" + i));
        }

        assertCode("ServiceQuotaExceededException", request(USAGE, "reports-100"));
        service.delete(byIdentifier(first));
        create(request(USAGE, "reports-100"));
    }

    @Test
    void aDestinationAwsCannotWriteToCreatesNothing() {
        when(s3.getBucketOwnerAccountId("absent")).thenThrow(new AwsException("NoSuchBucket", "No such bucket", 404));
        when(s3.getBucketOwnerAccountId("foreign")).thenReturn("111111111111");
        when(s3.findBucketRegion("elsewhere")).thenReturn(Optional.of("eu-west-1"));

        assertCode("S3AccessException", request(USAGE, "absent"));
        assertCode("S3AccessException", request(USAGE, "foreign"));
        assertCode("KmsKeyAccessException", request(USAGE, "elsewhere"));
        assertCode("KmsKeyAccessException",
                request(USAGE, "reports").put("kmsKeyArn", KEY.replace(ACCOUNT, "111111111111")));
        key.setKeyManager("AWS");
        assertCode("KmsKeyAccessException", request(USAGE, "reports"));
        key.setKeyManager("CUSTOMER");
        key.setKeySpec(KmsKeySpec.RSA_2048);
        assertCode("KmsKeyAccessException", request(USAGE, "reports"));
        key.setKeySpec(KmsKeySpec.SYMMETRIC_DEFAULT);
        when(kms.unusableError(KEY)).thenReturn(Optional.of(
                new AwsException("KMSInvalidStateException", KEY + " is pending deletion.", 400)));
        assertCode("KmsKeyAccessException", request(USAGE, "reports"));

        verify(s3, never()).putObject(anyString(), anyString(), any(), anyString(), any(), any(PutObjectOptions.class));
        assertEquals(0, service.list(mapper.createObjectNode(), ACCOUNT).path("dataSubscriptions").size());
    }

    @Test
    void aRequestTheModelOrTheAccountRefusesIsABadRequest() {
        assertCode("BadRequestException", request("Usage_V1/Dataset/Tax_V1", "reports"));
        assertCode("BadRequestException", request(USAGE, "reports").put("deliveryMethod", "SFTP"));
        ObjectNode foreign = request(USAGE, "reports");
        foreign.put("datasetIdentifier", foreign.path("datasetIdentifier").asString().replace(ACCOUNT, "111111111111"));
        assertCode("BadRequestException", foreign);
        ObjectNode reserved = request(USAGE, "reports");
        reserved.putObject("tags").put("aws:team", "data");
        assertCode("BadRequestException", reserved);
    }

    @Test
    void aDeletedSubscriptionLeavesTheListAndCanStillBeRead() {
        String first = create(request(USAGE, "one"));
        clock.advance(Duration.ofSeconds(1));
        String second = create(request(USAGE, "two"));
        clock.advance(Duration.ofSeconds(1));
        String third = create(request(USAGE, "three"));

        JsonNode page = service.list(mapper.createObjectNode().put("maxResults", 2), ACCOUNT);
        assertEquals(List.of(first, second), identifiers(page));
        ObjectNode next = mapper.createObjectNode().set("nextToken", page.path("nextToken"));
        assertEquals(List.of(third), identifiers(service.list(next, ACCOUNT)));
        assertEquals("BadRequestException", assertThrows(AwsException.class,
                () -> service.list(next, "111111111111")).getErrorCode());

        service.delete(byIdentifier(first));
        JsonNode deleted = service.get(byIdentifier(first));
        clock.advance(Duration.ofSeconds(1));
        service.delete(byIdentifier(first));
        assertEquals("Deleted", deleted.path("deliveryStatus").asString());
        assertTrue(deleted.has("deleteTimestamp"));
        assertEquals(deleted, service.get(byIdentifier(first)));
        assertEquals(List.of(second, third), identifiers(service.list(mapper.createObjectNode(), ACCOUNT)));

        service.delete(byIdentifier(second));
        assertEquals(List.of(third), identifiers(service.list(next, ACCOUNT)));
    }

    @Test
    void tagsAreAddedReplacedAndRemoved() {
        ObjectNode request = request(USAGE, "reports");
        request.putObject("tags").put("team", "data").put("stage", "");
        String arn = create(request);

        ObjectNode change = mapper.createObjectNode().put("resourceArn", arn);
        change.putObject("tags").put("team", "sales").put("owner", "ana");
        service.tag(change);
        ObjectNode removal = mapper.createObjectNode().put("resourceArn", arn);
        removal.putArray("tagKeys").add("stage").add("absent");
        service.untag(removal);

        assertEquals(Map.of("team", "sales", "owner", "ana"), service.storedTags(arn));
        assertEquals(Map.of(), service.storedTags(arn.replace(ACCOUNT, "111111111111")));
        ObjectNode tooMany = mapper.createObjectNode().put("resourceArn", arn);
        ObjectNode added = tooMany.putObject("tags");
        for (int i = 0; i < 49; i++) {
            added.put("key-" + i, "value");
        }
        assertEquals("BadRequestException", assertThrows(AwsException.class, () -> service.tag(tooMany)).getErrorCode());
        assertEquals(2, service.listTags(mapper.createObjectNode().put("resourceArn", arn)).path("tags").size());
    }

    private String create(ObjectNode request) {
        return service.create(request, ACCOUNT).path("dataSubscriptionIdentifier").asString();
    }

    private void assertCode(String code, ObjectNode request) {
        assertEquals(code, assertThrows(AwsException.class, () -> create(request)).getErrorCode());
    }

    private ObjectNode request(String dataset, String bucket) {
        return mapper.createObjectNode()
                .put("datasetIdentifier", "arn:aws:aws-marketplace::" + ACCOUNT + ":AWSMarketplace/ReportingData/" + dataset)
                .put("deliveryMethod", "S3")
                .put("s3Arn", "arn:aws:s3:::" + bucket)
                .put("kmsKeyArn", KEY);
    }

    private ObjectNode byIdentifier(String arn) {
        return mapper.createObjectNode().put("dataSubscriptionIdentifier", arn);
    }

    private static List<String> identifiers(JsonNode page) {
        return page.path("dataSubscriptions").valueStream()
                .map(subscription -> subscription.path("dataSubscriptionIdentifier").asString()).toList();
    }
}
