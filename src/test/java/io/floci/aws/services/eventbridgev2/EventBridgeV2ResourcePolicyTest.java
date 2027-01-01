package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.eventbridgev2.model.EventBusV2;
import io.floci.aws.services.eventbridgev2.model.RetainedEventV2;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.testing.KeptPrincipalFixture;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class EventBridgeV2ResourcePolicyTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String CONFLICT = "The resource policy revision does not match ExpectedRevisionId, or the "
            + "event bus was recreated since that revision was read. Re-read the policy and re-evaluate before "
            + "retrying. A recent policy change can take up to a minute to be reflected on all endpoints, so a read "
            + "taken immediately after one may still return the earlier revision.";

    private EventBridgeV2Service service;
    private String busArn;
    private String document;

    @BeforeEach
    void setUp() {
        ManualClock clock = new ManualClock(Instant.parse("2026-11-27T00:00:00Z"));
        service = new EventBridgeV2Service(AccountAwareStorageBackend.<EventBusV2>inMemory(ACCOUNT),
                AccountAwareStorageBackend.<SubscriberV2>inMemory(ACCOUNT),
                AccountAwareStorageBackend.<RetainedEventV2>inMemory(ACCOUNT), new RegionResolver(REGION, ACCOUNT),
                mock(EventBridgeV2Delivery.class), mock(EventBridgeV2EventSources.class), clock, true);
        busArn = service.createEventBus(json("{\"Name\":\"orders\"}"), REGION).getArn();
        document = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
                + "arn:aws:iam::" + ACCOUNT + ":user/a\"},\"Action\":\"events:PutEvents\",\"Resource\":\""
                + busArn + "\"}]}";
    }

    /** A bus policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
    @Test
    void aBusPolicyKeepsItsPrincipalsByUniqueId(@TempDir Path dir) {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        service.useIamService(fixture.iam());
        document = KeptPrincipalFixture.policy("events:PutEvents", busArn);
        assertEquals(document, service.putResourcePolicy(put(busArn, "", ""), REGION).policyDocument());

        String kept = fixture.recreateRole(document);
        assertEquals(kept, service.getResourcePolicy(request(busArn, ""), REGION).policyDocument());
        assertEquals(kept, service.listResourcePolicies(request(busArn, ""), REGION).getFirst().policyDocument());
        assertEquals(Optional.of(kept), service.resourcePolicy(busArn));
    }

    @Test
    void putStoresTheKeptFormAndGetReturnsIt() {
        EventBridgeV2Service.BusPolicy put = service.putResourcePolicy(put(busArn, "", ""), REGION);

        assertEquals(busArn, put.resourceArn());
        assertEquals("default", put.policyName());
        EventBridgeV2Service.BusPolicy got = service.getResourcePolicy(request(busArn, ""), REGION);
        assertEquals(document, got.policyDocument());
        assertEquals(put.revisionId(), got.revisionId());
        assertEquals("default", got.policyName());
        assertEquals(document, service.resourcePolicy(busArn).orElseThrow());
    }

    @Test
    void everyPutMakesANewRevision() {
        String first = service.putResourcePolicy(put(busArn, "", ""), REGION).revisionId();
        String second = service.putResourcePolicy(put(busArn, "", ""), REGION).revisionId();

        assertNotEquals(first, second);
        assertEquals(second, service.getResourcePolicy(request(busArn, ""), REGION).revisionId());
    }

    @Test
    void putDoesNotChangeLastModifiedTime() {
        Instant before = service.describeEventBus(json("{\"EventBusArn\":\"" + busArn + "\"}"), REGION)
                .getLastModifiedTime();

        service.putResourcePolicy(put(busArn, "", ""), REGION);

        assertEquals(before, service.describeEventBus(json("{\"EventBusArn\":\"" + busArn + "\"}"), REGION)
                .getLastModifiedTime());
    }

    @Test
    void anInvalidNameIsRefusedByEveryOperation() {
        String message = "PolicyName 'extra' is not a valid resource policy name. "
                + "Valid values are 'default' and 'AWS_RAM'.";

        assertInvalid(message, () -> service.putResourcePolicy(put(busArn, "extra", ""), REGION));
        assertInvalid(message, () -> service.getResourcePolicy(request(busArn, "extra"), REGION));
        assertInvalid(message, () -> service.listResourcePolicies(request(busArn, "extra"), REGION));
        assertInvalid(message, () -> service.deleteResourcePolicy(request(busArn, "extra"), REGION));
        assertInvalid("PolicyName 'DEFAULT' is not a valid resource policy name. "
                + "Valid values are 'default' and 'AWS_RAM'.",
                () -> service.putResourcePolicy(put(busArn, "DEFAULT", ""), REGION));
    }

    @Test
    void theNameIsCheckedBeforeTheBusExists() {
        String missing = busArn.replace("orders", "none");

        assertInvalid("PolicyName 'x' is not a valid resource policy name. Valid values are 'default' and 'AWS_RAM'.",
                () -> service.deleteResourcePolicy(request(missing, "x"), REGION));
    }

    @Test
    void awsRamCannotBeChangedAndIsNotFoundOnGet() {
        String denied = "Only AWS Resource Access Manager can modify the AWS_RAM resource policy";

        AwsException put = assertThrows(AwsException.class,
                () -> service.putResourcePolicy(put(busArn, "AWS_RAM", ""), REGION));
        AwsException delete = assertThrows(AwsException.class,
                () -> service.deleteResourcePolicy(request(busArn, "AWS_RAM"), REGION));
        AwsException get = assertThrows(AwsException.class,
                () -> service.getResourcePolicy(request(busArn, "AWS_RAM"), REGION));

        assertEquals("AccessDeniedException", put.getErrorCode());
        assertEquals(403, put.getHttpStatus());
        assertEquals(denied, put.getMessage());
        assertEquals(denied, delete.getMessage());
        assertEquals("ResourceNotFoundException", get.getErrorCode());
        assertEquals(404, get.getHttpStatus());
        assertEquals("No 'AWS_RAM' resource policy is attached to this event bus", get.getMessage());
    }

    @Test
    void awsRamIsDeniedBeforeAMissingBusIsFound() {
        String missing = busArn.replace("orders", "none");

        assertEquals(403, assertThrows(AwsException.class,
                () -> service.putResourcePolicy(put(missing, "AWS_RAM", ""), REGION)).getHttpStatus());
    }

    @Test
    void aMissingBusIsNotFoundExceptForADeleteWithoutExpectedRevision() {
        String missing = busArn.replace("orders", "none");
        String message = "Event bus not found: none";

        for (Runnable call : List.<Runnable>of(
                () -> service.putResourcePolicy(put(missing, "", ""), REGION),
                () -> service.getResourcePolicy(request(missing, ""), REGION),
                () -> service.listResourcePolicies(request(missing, ""), REGION),
                () -> service.deleteResourcePolicy(deleteWith(missing, "r"), REGION))) {
            AwsException exception = assertThrows(AwsException.class, call::run);
            assertEquals("ResourceNotFoundException", exception.getErrorCode());
            assertEquals(404, exception.getHttpStatus());
            assertEquals(message, exception.getMessage());
        }
        assertNull(service.deleteResourcePolicy(request(missing, ""), REGION));
    }

    @Test
    void aBusInAnotherRegionIsNotFound() {
        assertEquals("Event bus not found: orders", assertThrows(AwsException.class,
                () -> service.getResourcePolicy(request(busArn, ""), "eu-west-1")).getMessage());
    }

    @Test
    void getWithNoPolicyIsNotFound() {
        AwsException exception = assertThrows(AwsException.class,
                () -> service.getResourcePolicy(request(busArn, ""), REGION));

        assertEquals("No 'default' resource policy is attached to this event bus", exception.getMessage());
        assertTrue(service.resourcePolicy(busArn).isEmpty());
    }

    @Test
    void putConflictsWhenTheExpectedRevisionIsStaleOrThereIsNoPolicy() {
        assertConflict(() -> service.putResourcePolicy(put(busArn, "", "r1"), REGION));
        String revision = service.putResourcePolicy(put(busArn, "", ""), REGION).revisionId();
        assertConflict(() -> service.putResourcePolicy(put(busArn, "", "stale"), REGION));

        String next = service.putResourcePolicy(put(busArn, "", revision), REGION).revisionId();

        assertEquals(next, service.getResourcePolicy(request(busArn, ""), REGION).revisionId());
    }

    @Test
    void noPolicyMakesAPutCreateOnly() {
        String revision = service.putResourcePolicy(put(busArn, "", "NO_POLICY"), REGION).revisionId();

        assertConflict(() -> service.putResourcePolicy(put(busArn, "", "NO_POLICY"), REGION));
        assertConflict(() -> service.putResourcePolicy(put(busArn, "", "no_policy"), REGION));
        assertEquals(revision, service.getResourcePolicy(request(busArn, ""), REGION).revisionId());
    }

    @Test
    void noPolicyIsRefusedOnADeleteBeforeTheBusIsFound() {
        String message = "ExpectedRevisionId NO_POLICY is not valid on a request that removes the resource policy. "
                + "Omit ExpectedRevisionId, or supply the policy's current revision ID.";

        assertInvalid(message, () -> service.deleteResourcePolicy(deleteWith(busArn, "NO_POLICY"), REGION));
        assertInvalid(message, () -> service.deleteResourcePolicy(
                deleteWith(busArn.replace("orders", "none"), "NO_POLICY"), REGION));
        service.putResourcePolicy(put(busArn, "", ""), REGION);
        assertInvalid(message, () -> service.deleteResourcePolicy(deleteWith(busArn, "NO_POLICY"), REGION));
        assertTrue(service.resourcePolicy(busArn).isPresent());
    }

    @Test
    void anInvalidDocumentIsRefusedBeforeTheRevisionCheck() {
        JsonNode request = json("{\"ResourceArn\":\"" + busArn + "\",\"PolicyDocument\":\"{}\","
                + "\"ExpectedRevisionId\":\"r\"}");

        assertInvalid("PolicyDocument must not be the empty policy \"{}\". "
                + "Use DeleteResourcePolicy to remove the resource policy.",
                () -> service.putResourcePolicy(request, REGION));
    }

    @Test
    void deleteConflictsOnAStaleRevisionOrNoPolicy() {
        assertConflict(() -> service.deleteResourcePolicy(deleteWith(busArn, "r1"), REGION));
        service.putResourcePolicy(put(busArn, "", ""), REGION);
        assertConflict(() -> service.deleteResourcePolicy(deleteWith(busArn, "stale"), REGION));
        assertTrue(service.resourcePolicy(busArn).isPresent());
    }

    @Test
    void deleteAnswersTheRemovedRevisionThenNothing() {
        String revision = service.putResourcePolicy(put(busArn, "", ""), REGION).revisionId();

        assertEquals(revision, service.deleteResourcePolicy(deleteWith(busArn, revision), REGION));
        assertNull(service.deleteResourcePolicy(request(busArn, ""), REGION));
        assertTrue(service.resourcePolicy(busArn).isEmpty());
    }

    @Test
    void listIsEmptyOrHoldsTheDefaultPolicy() {
        assertTrue(service.listResourcePolicies(request(busArn, ""), REGION).isEmpty());

        String revision = service.putResourcePolicy(put(busArn, "", ""), REGION).revisionId();

        List<EventBridgeV2Service.BusPolicy> listed = service.listResourcePolicies(
                json("{\"ResourceArn\":\"" + busArn + "\",\"MaxResults\":1,\"NextToken\":\"x\"}"), REGION);
        assertEquals(1, listed.size());
        assertEquals("default", listed.get(0).policyName());
        assertEquals(revision, listed.get(0).revisionId());
    }

    @Test
    void taggingTheBusKeepsItsPolicy() {
        String revision = service.putResourcePolicy(put(busArn, "", ""), REGION).revisionId();

        service.tagResource(json("{\"ResourceArn\":\"" + busArn + "\",\"Tags\":{\"team\":\"a\"}}"), REGION);
        service.untagResource(json("{\"ResourceArn\":\"" + busArn + "\",\"TagKeys\":[\"team\"]}"), REGION);

        EventBridgeV2Service.BusPolicy got = service.getResourcePolicy(request(busArn, ""), REGION);
        assertEquals(document, got.policyDocument());
        assertEquals(revision, got.revisionId());
    }

    @Test
    void aDeletedBusTakesItsPolicyWithIt() {
        service.putResourcePolicy(put(busArn, "", ""), REGION);
        service.deleteEventBus(busArn, REGION);
        String recreated = service.createEventBus(json("{\"Name\":\"orders\"}"), REGION).getArn();

        assertThrows(AwsException.class, () -> service.getResourcePolicy(request(recreated, ""), REGION));
        assertTrue(service.listResourcePolicies(request(recreated, ""), REGION).isEmpty());
        assertTrue(service.resourcePolicy(recreated).isEmpty());
        assertTrue(service.resourcePolicy(busArn).isEmpty());
    }

    @Test
    void resourcePolicyIsEmptyForAnythingButABusArn() {
        service.putResourcePolicy(put(busArn, "", ""), REGION);

        assertTrue(service.resourcePolicy("arn:aws:sqs:us-east-1:000000000000:orders").isEmpty());
        assertTrue(service.resourcePolicy("orders").isEmpty());
        assertTrue(service.resourcePolicy(busArn.replace("orders", "other")).isEmpty());
    }

    private JsonNode put(String arn, String name, String expected) {
        String text = "{\"ResourceArn\":\"" + arn + "\",\"PolicyDocument\":" + MAPPER.writeValueAsString(document)
                + (name.isEmpty() ? "" : ",\"PolicyName\":\"" + name + "\"")
                + (expected.isEmpty() ? "" : ",\"ExpectedRevisionId\":\"" + expected + "\"") + "}";
        return json(text);
    }

    private static JsonNode request(String arn, String name) {
        return json("{\"ResourceArn\":\"" + arn + "\"" + (name.isEmpty() ? "" : ",\"PolicyName\":\"" + name + "\"")
                + "}");
    }

    private static JsonNode deleteWith(String arn, String expected) {
        return json("{\"ResourceArn\":\"" + arn + "\",\"ExpectedRevisionId\":\"" + expected + "\"}");
    }

    private static void assertInvalid(String message, Runnable call) {
        AwsException exception = assertThrows(AwsException.class, call::run);
        assertEquals("InvalidInputException", exception.getErrorCode());
        assertEquals(400, exception.getHttpStatus());
        assertEquals(message, exception.getMessage());
    }

    private static void assertConflict(Runnable call) {
        AwsException exception = assertThrows(AwsException.class, call::run);
        assertEquals("ConflictException", exception.getErrorCode());
        assertEquals(409, exception.getHttpStatus());
        assertEquals(CONFLICT, exception.getMessage());
    }

    private static JsonNode json(String value) {
        return MAPPER.readTree(value);
    }
}
