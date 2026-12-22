package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridgev2.model.EventBusV2;
import io.floci.aws.services.eventbridgev2.model.EventSourceV2;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EventBridgeV2TaggingTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ROLE = "arn:aws:iam::000000000000:role/Hook";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:orders";
    private static final String NO_KEY_RULES = "Member must have length less than or equal to 128, "
            + "Member must have length greater than or equal to 1, "
            + "Member must satisfy regular expression pattern: \\S([\\s\\S]*\\S)?(?![\\s\\S]).*";
    private static final String MORE_THAN_200_TAGS = "1 validation error detected: Value '"
            + "{k31=v, k30=v, k33=v, k32=v, k35=v, k34=v, k37=v, k36=v, k39=v, k38=v, k141=v, k140=v, "
            + "k143=v, k142=v, k145=v, k144=v, k147=v, k146=v, k149=v, k148=v, k40=v, k42=v, k41=v, k44=v, "
            + "k43=v, k46=v, k45=v, k48=v, k47=v, k49=v, k130=v, k132=v, k131=v, k134=v, k133=v, k136=v, "
            + "k135=v, k138=v, k137=v, k139=v, k51=v, k50=v, k53=v, k52=v, k55=v, k54=v, k57=v, k56=v, "
            + "k59=v, k170=v, k58=v, k161=v, k160=v, k163=v, k162=v, k165=v, k164=v, k167=v, k166=v, k169=v, "
            + "k168=v, k60=v, k62=v, k61=v, k64=v, k63=v, k66=v, k65=v, k68=v, k67=v, k69=v, k150=v, "
            + "k152=v, k151=v, k154=v, k153=v, k156=v, k155=v, k158=v, k157=v, k159=v, k71=v, k70=v, k73=v, "
            + "k72=v, k75=v, k74=v, k77=v, k76=v, k79=v, k190=v, k78=v, k192=v, k191=v, k183=v, k182=v, "
            + "k185=v, k184=v, k187=v, k186=v, k189=v, k188=v, k80=v, k82=v, k81=v, k84=v, k83=v, k86=v, "
            + "k85=v, k88=v, k87=v, k89=v, k181=v, k180=v, k172=v, k171=v, k174=v, k173=v, k176=v, k175=v, "
            + "k178=v, k177=v, k179=v, k91=v, k90=v, k93=v, k92=v, k95=v, k94=v, k97=v, k96=v, k99=v, "
            + "k98=v, k194=v, k193=v, k196=v, k195=v, k198=v, k197=v, k199=v, k0=v, k1=v, k2=v, k3=v, "
            + "k4=v, k5=v, k6=v, k7=v, k8=v, k9=v, k200=v, k101=v, k100=v, k103=v, k102=v, k105=v, "
            + "k104=v, k107=v, k106=v, k109=v, k108=v, k11=v, k10=v, k13=v, k12=v, k15=v, k14=v, k17=v, "
            + "k16=v, k19=v, k18=v, k121=v, k120=v, k123=v, k122=v, k125=v, k124=v, k127=v, k126=v, k129=v, "
            + "k128=v, k20=v, k22=v, k21=v, k24=v, k23=v, k26=v, k25=v, k28=v, k27=v, k29=v, k110=v, "
            + "k112=v, k111=v, k114=v, k113=v, k116=v, k115=v, k118=v, k117=v, k119=v}"
            + "' at 'addedTags' failed to satisfy constraint: Member must have length less than or equal to 200";

    private AccountAwareStorageBackend<EventBusV2> buses;
    private AccountAwareStorageBackend<SubscriberV2> subscribers;
    private AccountAwareStorageBackend<EventSourceV2> sources;
    private EventBridgeV2Service service;
    private SecretsManagerService secrets;
    private KmsService kms;
    private String busArn;
    private String subscriberArn;
    private String sourceArn;

    @BeforeEach
    void setUp() {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        ManualClock clock = new ManualClock(Instant.parse("2026-11-27T00:00:00Z"));
        sources = spy(AccountAwareStorageBackend.<EventSourceV2>inMemory(ACCOUNT));
        secrets = mock(SecretsManagerService.class, RETURNS_DEEP_STUBS);
        kms = mock(KmsService.class);
        EventBridgeV2EventSources eventSources = new EventBridgeV2EventSources(sources,
                secrets, regionResolver, clock,
                "http://floci.test:4566", mock(TlsCertificateManager.class), mock(EventBridgeService.class), kms);
        buses = spy(AccountAwareStorageBackend.<EventBusV2>inMemory(ACCOUNT));
        subscribers = spy(AccountAwareStorageBackend.<SubscriberV2>inMemory(ACCOUNT));
        service = new EventBridgeV2Service(buses, subscribers,
                AccountAwareStorageBackend.inMemory(ACCOUNT), regionResolver, mock(EventBridgeV2Delivery.class),
                eventSources, clock, true);
        busArn = service.createEventBus(json("{\"Name\":\"orders\",\"Tags\":{\"b\":\"2\",\"a\":\"1\"}}"), REGION)
                .getArn();
        subscriberArn = service.createSubscriber(json("{\"Name\":\"sub\",\"EventBusArn\":\"" + busArn
                + "\",\"InvokeConfiguration\":{\"TargetArn\":\"" + QUEUE + "\",\"RoleArn\":\"" + ROLE
                + "\"},\"Tags\":{\"team\":\"x\"}}"), REGION).getArn();
        sourceArn = service.createEventSource(json("{\"ClientToken\":\"t\",\"Name\":\"hook\","
                + "\"EventBusArn\":\"" + busArn + "\",\"Configuration\":{\"WebhookEventsConfiguration\":"
                + "{\"AuthConfiguration\":{\"StaticTokenAuthConfiguration\":{\"TokenHttpHeader\":\"X-Tok\","
                + "\"SecretValue\":\"original-token\"}},\"RoleArn\":\"" + ROLE + "\"}},\"Tags\":{\"src\":\"y\"}}"),
                REGION).getArn();
        clock.advance(Duration.ofDays(1));
    }

    @Test
    void tagReplacesValuesAndKeepsOtherKeysOfEachKind() {
        tag(busArn, Map.of("a", "9", "c", "3"));
        tag(subscriberArn, Map.of("team", "y", "env", "dev"));
        tag(sourceArn, Map.of("src", "z", "env", "dev"));

        assertEquals(Map.of("b", "2", "a", "9", "c", "3"), service.storedTags(busArn));
        assertEquals(Map.of("team", "y", "env", "dev"), service.storedTags(subscriberArn));
        assertEquals(Map.of("src", "z", "env", "dev"), service.storedTags(sourceArn));
    }

    @Test
    void aFailedWriteLeavesTheTagsOfEachKindAsTheyWere() {
        IllegalStateException failure = new IllegalStateException("disk full");
        doThrow(failure).when(buses).putForAccount(any(), any(), any());
        doThrow(failure).when(subscribers).putForAccount(any(), any(), any());
        doThrow(failure).when(sources).putForAccount(any(), any(), any());

        for (String arn : List.of(busArn, subscriberArn, sourceArn)) {
            Map<String, String> before = service.storedTags(arn);
            assertSame(failure, assertThrows(IllegalStateException.class, () -> tag(arn, Map.of("c", "3"))));
            assertSame(failure, assertThrows(IllegalStateException.class,
                    () -> untag(arn, before.keySet().toArray(new String[0]))));
            assertEquals(before, service.storedTags(arn));
        }
    }

    @Test
    void tagKeepsInsertionOrderOfStoredTags() {
        tag(busArn, linked("c", "3", "b", "9"));

        assertEquals(List.of("b", "a", "c"), List.copyOf(service.storedTags(busArn).keySet()));
    }

    @Test
    void untagRemovesTheListedKeysAndIgnoresMissingAndRepeatedOnes() {
        untag(busArn, "a", "a", "missing");
        untag(subscriberArn, "team");
        untag(sourceArn, "nothing");

        assertEquals(Map.of("b", "2"), service.storedTags(busArn));
        assertTrue(service.storedTags(subscriberArn).isEmpty());
        assertEquals(Map.of("src", "y"), service.storedTags(sourceArn));
    }

    @Test
    void tagAndUntagChangeNeitherLastModifiedTimeNorAnythingElse() {
        Instant busModified = service.describeEventBus(json("{\"EventBusArn\":\"" + busArn + "\"}"), REGION)
                .getLastModifiedTime();
        Instant subscriberModified = service.describeSubscriber(
                json("{\"SubscriberArn\":\"" + subscriberArn + "\"}"), REGION).getLastModifiedTime();
        Instant sourceModified = service.describeEventSource(
                json("{\"EventSourceArn\":\"" + sourceArn + "\"}"), REGION).getLastModifiedTime();

        tag(busArn, Map.of("c", "3"));
        tag(subscriberArn, Map.of("c", "3"));
        tag(sourceArn, Map.of("c", "3"));
        untag(busArn, "a");
        untag(subscriberArn, "team");
        untag(sourceArn, "src");

        EventBusV2 bus = service.describeEventBus(json("{\"EventBusArn\":\"" + busArn + "\"}"), REGION);
        SubscriberV2 subscriber = service.describeSubscriber(
                json("{\"SubscriberArn\":\"" + subscriberArn + "\"}"), REGION);
        EventSourceV2 source = service.describeEventSource(
                json("{\"EventSourceArn\":\"" + sourceArn + "\"}"), REGION);
        assertEquals(busModified, bus.getLastModifiedTime());
        assertEquals(subscriberModified, subscriber.getLastModifiedTime());
        assertEquals(sourceModified, source.getLastModifiedTime());
        assertEquals("orders", bus.getName());
        assertEquals(QUEUE, subscriber.getInvokeConfiguration().get("TargetArn").stringValue());
        assertEquals("hook", source.getName());
    }

    @Test
    void listAnswersTheTagsOfEachKindAndNothingForNone() {
        assertEquals(Map.of("b", "2", "a", "1"), service.listTagsForResource(listRequest(busArn), REGION));
        assertEquals(Map.of("team", "x"), service.listTagsForResource(listRequest(subscriberArn), REGION));
        assertEquals(Map.of("src", "y"), service.listTagsForResource(listRequest(sourceArn), REGION));
        untag(busArn, "a", "b");
        assertTrue(service.listTagsForResource(listRequest(busArn), REGION).isEmpty());
    }

    @Test
    void listOrdersKeysAsACopyOfAHashMapFilledInKeyOrder() {
        tag(busArn, linked("c", "1", "k", "1", "s", "1", "t", "1"));
        untag(busArn, "a", "b");
        assertEquals(List.of("c", "s", "k", "t"), listedKeys(busArn));

        untag(busArn, "c", "k", "s", "t");
        tag(busArn, linked("s", "1", "t", "1"));
        assertEquals(List.of("t", "s"), listedKeys(busArn));

        untag(busArn, "s", "t");
        tag(busArn, linked("s", "1", "t", "1", "env", "1", "Env", "1"));
        assertEquals(List.of("s", "t", "Env", "env"), listedKeys(busArn));
    }

    @Test
    void replacingAValueAtFiftyTagsWorksAndANewKeyFails() {
        tag(busArn, numbered(48));
        assertEquals(50, service.storedTags(busArn).size());

        tag(busArn, Map.of("k0", "changed"));
        assertEquals("changed", service.storedTags(busArn).get("k0"));

        assertError("LimitExceededException", 400, "The maximum number of tags for this resource was exceeded.",
                () -> tag(busArn, Map.of("one-more", "v")));
        assertEquals(50, service.storedTags(busArn).size());
    }

    @Test
    void fiftyOneTagsAtOnceFail() {
        untag(busArn, "a", "b");

        assertError("LimitExceededException", 400, "The maximum number of tags for this resource was exceeded.",
                () -> tag(busArn, numbered(51)));
        assertTrue(service.storedTags(busArn).isEmpty());
    }

    @Test
    void theLimitAppliesToSubscribersAndEventSourcesToo() {
        for (String arn : List.of(subscriberArn, sourceArn)) {
            assertError("LimitExceededException", 400, "The maximum number of tags for this resource was exceeded.",
                    () -> tag(arn, numbered(51)));
        }
    }

    @Test
    void moreThan200TagsInTheRequestAnswerTheAddedTagsMessageInHashOrder() {
        assertError("InvalidInputException", 400, MORE_THAN_200_TAGS, () -> tag(busArn, numbered(201)));
    }

    @Test
    void moreThan200TagKeysInTheRequestAnswerTheRemovedTagKeysMessageInRequestOrder() {
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < 201; i++) {
            keys.add("k" + i);
        }

        assertError("InvalidInputException", 400, "1 validation error detected: Value '" + keys
                + "' at 'removedTagKeys' failed to satisfy constraint: Member must have length less than or equal to 200",
                () -> untag(busArn, keys.toArray(new String[0])));
    }

    @Test
    void aReservedPrefixIsRefusedInAnyCaseOnTagAndUntag() {
        for (String key : List.of("aws:x", "AWS:x", "Aws:y")) {
            assertError("AccessDeniedException", 403,
                    "Not authorized to set or remove tag keys with the reserved 'aws:' prefix",
                    () -> tag(busArn, Map.of(key, "v")));
            assertError("AccessDeniedException", 403,
                    "Not authorized to set or remove tag keys with the reserved 'aws:' prefix",
                    () -> untag(busArn, "ok", key));
        }
        assertEquals(Map.of("b", "2", "a", "1"), service.storedTags(busArn));
    }

    @Test
    void theRegionIsCheckedBeforeTheReservedKeyAndTheAccountAfterIt() {
        String otherRegion = busArn.replace("us-east-1", "us-west-2");
        String otherAccount = busArn.replace(":" + ACCOUNT + ":", ":111122223333:");

        assertError("InvalidInputException", 400, "The region or partition in ResourceArn does not match this endpoint",
                () -> tag(otherRegion, Map.of("aws:x", "v")));
        assertError("AccessDeniedException", 403,
                "Not authorized to set or remove tag keys with the reserved 'aws:' prefix",
                () -> tag(otherAccount, Map.of("aws:x", "v")));
        assertError("AccessDeniedException", 403, "Access denied.", () -> tag(otherAccount, Map.of("x", "v")));
        assertError("AccessDeniedException", 403, "Access denied.", () -> untag(otherAccount, "x"));
        assertError("AccessDeniedException", 403, "Access denied.",
                () -> service.listTagsForResource(listRequest(otherAccount), REGION));
        assertError("InvalidInputException", 400, "The region or partition in ResourceArn does not match this endpoint",
                () -> untag(otherRegion, "x"));
        assertError("InvalidInputException", 400, "The region or partition in ResourceArn does not match this endpoint",
                () -> service.listTagsForResource(listRequest(otherRegion), REGION));
    }

    @Test
    void aBusThatDoesNotExistIsNotFound() {
        String missing = busArn.replace("orders", "nothing");

        assertError("ResourceNotFoundException", 404, "Resource does not exist", () -> tag(missing, Map.of("x", "v")));
        assertError("ResourceNotFoundException", 404, "Resource does not exist", () -> untag(missing, "x"));
        assertError("ResourceNotFoundException", 404, "Resource does not exist",
                () -> service.listTagsForResource(listRequest(missing), REGION));
    }

    @Test
    void aBusWithAnotherIdNamesTheBus() {
        String otherId = withOtherId(busArn);

        assertError("ResourceNotFoundException", 404, "Event bus not found: orders", () -> tag(otherId, Map.of("x", "v")));
        assertError("ResourceNotFoundException", 404, "Event bus not found: orders", () -> untag(otherId, "x"));
        assertError("ResourceNotFoundException", 404, "Event bus not found: orders",
                () -> service.listTagsForResource(listRequest(otherId), REGION));
    }

    @Test
    void aSubscriberThatDoesNotExistOrHasAnotherIdIsNotFound() {
        String missing = subscriberArn.replace("/sub/", "/nothing/");
        String otherId = withOtherId(subscriberArn);

        for (String arn : List.of(missing, otherId)) {
            assertError("ResourceNotFoundException", 404, "Subscriber not found: " + arn, () -> tag(arn, Map.of("x", "v")));
            assertError("ResourceNotFoundException", 404, "Subscriber not found: " + arn, () -> untag(arn, "x"));
            assertError("ResourceNotFoundException", 404, "Subscriber not found: " + arn,
                    () -> service.listTagsForResource(listRequest(arn), REGION));
        }
    }

    @Test
    void anEventSourceThatDoesNotExistHasAnotherIdOrKindIsNotFound() {
        String missing = sourceArn.replace("/hook/", "/nothing/");
        String otherId = withOtherId(sourceArn);
        String serviceKind = sourceArn.replace("/webhook/", "/aws.service/");
        String partner = sourceArn.replace("/webhook/", "/aws.partner/");

        for (String arn : List.of(missing, otherId, serviceKind, partner)) {
            assertError("ResourceNotFoundException", 404, "EventSource not found: " + arn, () -> tag(arn, Map.of("x", "v")));
            assertError("ResourceNotFoundException", 404, "EventSource not found: " + arn, () -> untag(arn, "x"));
            assertError("ResourceNotFoundException", 404, "EventSource not found: " + arn,
                    () -> service.listTagsForResource(listRequest(arn), REGION));
        }
    }

    @Test
    void theLookupComesBeforeTheTwoHundredAndTheFiftyChecks() {
        String missing = busArn.replace("orders", "nothing");

        assertError("ResourceNotFoundException", 404, "Resource does not exist", () -> tag(missing, numbered(201)));
        assertError("ResourceNotFoundException", 404, "Resource does not exist", () -> tag(missing, numbered(51)));
    }

    @Test
    void aRevokedSubscriberOrEventSourceCannotBeTaggedOrUntaggedButStillLists() {
        service.revokeResource(json("{\"Arn\":\"" + subscriberArn + "\"}"), REGION);
        service.revokeResource(json("{\"Arn\":\"" + sourceArn + "\"}"), REGION);

        for (String arn : List.of(subscriberArn, sourceArn)) {
            assertError("InvalidStateException", 409, "Resource is revoked and cannot be tagged",
                    () -> tag(arn, Map.of("x", "v")));
            assertError("InvalidStateException", 409, "Resource is revoked and cannot be untagged",
                    () -> untag(arn, "x"));
            assertError("InvalidStateException", 409, "Resource is revoked and cannot be tagged",
                    () -> tag(arn, numbered(201)));
            assertError("InvalidStateException", 409, "Resource is revoked and cannot be untagged",
                    () -> untag(arn, "a", "b"));
        }
        assertEquals(Map.of("team", "x"), service.listTagsForResource(listRequest(subscriberArn), REGION));
        assertEquals(Map.of("src", "y"), service.listTagsForResource(listRequest(sourceArn), REGION));
    }

    @Test
    void aRevokedSubscriberWhoseBusIsGoneStillListsItsTags() {
        service.revokeResource(json("{\"Arn\":\"" + subscriberArn + "\"}"), REGION);
        service.revokeResource(json("{\"Arn\":\"" + sourceArn + "\"}"), REGION);
        service.deleteEventBus(busArn, REGION);

        assertEquals(Map.of("team", "x"), service.listTagsForResource(listRequest(subscriberArn), REGION));
        assertError("InvalidStateException", 409, "Resource is revoked and cannot be tagged",
                () -> tag(subscriberArn, Map.of("x", "v")));
    }

    @Test
    void aBusThatIsStillCreatingCanBeTagged() {
        EventBusV2 bus = buses.get(EventBridgeV2Service.storageKey(REGION, "orders")).orElseThrow();
        bus.setState("CREATING");
        buses.put(EventBridgeV2Service.storageKey(REGION, "orders"), bus);

        tag(busArn, Map.of("c", "3"));

        assertEquals(Map.of("b", "2", "a", "1", "c", "3"), service.storedTags(busArn));
    }

    @Test
    void anEmptyTagKeyAnswersTheModelConstraintMessage() {
        ObjectNode request = tagRequest(busArn, Map.of());
        request.putObject("Tags").put("", "v");

        assertError("InvalidInputException", 400, "1 validation error detected: Value '{=v}' at 'tags' failed to "
                + "satisfy constraint: Map keys must satisfy constraint: [" + NO_KEY_RULES + "]",
                () -> service.tagResource(request, REGION));
    }

    @Test
    void anEmptyTagKeyListAnswersTheModelConstraintMessage() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("ResourceArn", busArn);
        request.putArray("TagKeys").add("");

        assertError("InvalidInputException", 400, "1 validation error detected: Value '[]' at 'tagKeys' failed to "
                + "satisfy constraint: Member must satisfy constraint: [" + NO_KEY_RULES + ", Member must not be null]",
                () -> service.untagResource(request, REGION));
    }

    // ──────────────────────────── Create-time tag checks ────────────────────────────

    private static final String RESERVED = "Not authorized to set or remove tag keys with the reserved 'aws:' prefix";
    private static final String TAG_LIMIT = "The maximum number of tags for this resource was exceeded.";
    private static final String OTHER_ACCOUNT_BUS =
            "arn:aws:events:us-east-1:111111111111:event-busv2/orders/abcdefghijklmnopqrstuvwxy";

    @Test
    void createEventBusRefusesAReservedKeyInAnyCaseAndStoresNothing() {
        assertError("AccessDeniedException", 403, RESERVED,
                () -> service.createEventBus(bus("new", "{\"aws:x\":\"v\"}", null), REGION));
        assertError("AccessDeniedException", 403, RESERVED,
                () -> service.createEventBus(bus("new", "{\"AWS:y\":\"v\"}", null), REGION));

        assertEquals(1, service.listEventBuses(json("{}"), REGION).items().size());
    }

    @Test
    void createEventBusAcceptsFiftyTagsAndRefusesFiftyOne() {
        assertEquals(50, service.createEventBus(bus("fifty", tagsOf(50), null), REGION).getTags().size());

        assertError("LimitExceededException", 400, TAG_LIMIT,
                () -> service.createEventBus(bus("fifty-one", tagsOf(51), null), REGION));
        assertEquals(2, service.listEventBuses(json("{}"), REGION).items().size());
    }

    @Test
    void createEventBusAnswersAReservedKeyBeforeTheNameClashAndTheReplay() {
        assertError("AccessDeniedException", 403, RESERVED,
                () -> service.createEventBus(bus("orders", "{\"aws:x\":\"v\"}", null), REGION));
        service.createEventBus(bus("first", "{}", "t1"), REGION);
        assertError("AccessDeniedException", 403, RESERVED,
                () -> service.createEventBus(bus("second", "{\"aws:x\":\"v\"}", "t1"), REGION));
    }

    @Test
    void createEventBusAnswersTheNameClashBeforeTheLimit() {
        assertError("ResourceAlreadyExistsException", 409, "Resource already exists",
                () -> service.createEventBus(bus("orders", tagsOf(51), "other"), REGION));
    }

    @Test
    void createEventBusAnswersTheLimitBeforeTheMismatchOfAnotherNameOnly() {
        service.createEventBus(bus("first", "{}", "t1"), REGION);

        assertError("LimitExceededException", 400, TAG_LIMIT,
                () -> service.createEventBus(bus("second", tagsOf(51), "t1"), REGION));
        assertError("IdempotentParameterMismatchException", 409, "ClientToken t1 was used with a different request.",
                () -> service.createEventBus(bus("first", tagsOf(51), "t1"), REGION));
    }

    @Test
    void createSubscriberRefusesAReservedKeyInAnyCaseAndStoresNothing() {
        assertError("AccessDeniedException", 403, RESERVED,
                () -> service.createSubscriber(subscriber("new", busArn, "{\"aws:x\":\"v\"}", null), REGION));
        assertError("AccessDeniedException", 403, RESERVED,
                () -> service.createSubscriber(subscriber("new", busArn, "{\"AWS:y\":\"v\"}", null), REGION));

        assertEquals(1, subscribers.scan(key -> true).size());
    }

    @Test
    void createSubscriberAnswersABadClientTokenBeforeAReservedKey() {
        assertError("InvalidInputException", 400, "ClientToken must be 1-64 printable ASCII characters.",
                () -> service.createSubscriber(subscriber("new", busArn, "{\"aws:x\":\"v\"}", ""), REGION));
    }

    @Test
    void aCloudFormationUpdateRefusesAReservedKeyAndMoreThanFiftyTagsAndChangesNothing() {
        Map<String, String> busTags = service.storedTags(busArn);
        Map<String, String> subscriberTags = service.storedTags(subscriberArn);

        assertError("AccessDeniedException", 403, RESERVED, () -> service.replaceEventBusSettings(busArn,
                json("{\"Description\":\"changed\",\"Tags\":{\"aws:x\":\"v\"}}"), REGION));
        assertError("LimitExceededException", 400, TAG_LIMIT, () -> service.replaceEventBusSettings(busArn,
                json("{\"Description\":\"changed\",\"Tags\":" + tagsOf(51) + "}"), REGION));
        assertError("AccessDeniedException", 403, RESERVED, () -> service.replaceSubscriberSettings(subscriberArn,
                json("{\"Description\":\"changed\",\"Tags\":{\"AWS:y\":\"v\"}}"), REGION));
        assertError("LimitExceededException", 400, TAG_LIMIT, () -> service.replaceSubscriberSettings(subscriberArn,
                json("{\"Description\":\"changed\",\"Tags\":" + tagsOf(51) + "}"), REGION));

        assertEquals(busTags, service.storedTags(busArn));
        assertEquals(subscriberTags, service.storedTags(subscriberArn));
        assertNull(service.describeEventBus(json("{\"EventBusArn\":\"" + busArn + "\"}"), REGION).getDescription());
        assertNull(service.describeSubscriber(json("{\"SubscriberArn\":\"" + subscriberArn + "\"}"), REGION)
                .getDescription());
    }

    @Test
    void createSubscriberAcceptsFiftyTagsAndRefusesFiftyOne() {
        assertEquals(50, service.createSubscriber(subscriber("fifty", busArn, tagsOf(50), null), REGION)
                .getTags().size());

        assertError("LimitExceededException", 400, TAG_LIMIT,
                () -> service.createSubscriber(subscriber("fifty-one", busArn, tagsOf(51), null), REGION));
        assertEquals(2, subscribers.scan(key -> true).size());
    }

    @Test
    void createSubscriberAnswersAReservedKeyBeforeTheFilterTheReplayTheBusAndTheNameClash() {
        ObjectNode badFilter = (ObjectNode) subscriber("new", busArn, "{\"aws:x\":\"v\"}", null);
        badFilter.putObject("FilterConfiguration").put("Scope", "BAD");
        assertError("AccessDeniedException", 403, RESERVED, () -> service.createSubscriber(badFilter, REGION));
        service.createSubscriber(subscriber("first", busArn, "{}", "t1"), REGION);
        assertError("AccessDeniedException", 403, RESERVED,
                () -> service.createSubscriber(subscriber("second", busArn, "{\"aws:x\":\"v\"}", "t1"), REGION));
        assertError("AccessDeniedException", 403, RESERVED, () -> service.createSubscriber(
                subscriber("new", withOtherId(busArn), "{\"aws:x\":\"v\"}", null), REGION));
        assertError("AccessDeniedException", 403, RESERVED,
                () -> service.createSubscriber(subscriber("sub", busArn, "{\"aws:x\":\"v\"}", null), REGION));
    }

    @Test
    void createSubscriberAnswersTheBusLookupAndTheNameClashBeforeTheLimit() {
        String missing = withOtherId(busArn);
        assertError("ResourceNotFoundException", 404, "Event bus " + missing + " does not exist.",
                () -> service.createSubscriber(subscriber("new", missing, tagsOf(51), null), REGION));
        assertError("ResourceAlreadyExistsException", 409, "Resource already exists",
                () -> service.createSubscriber(subscriber("sub", busArn, tagsOf(51), "other"), REGION));
    }

    @Test
    void createSubscriberAnswersTheLimitBeforeTheMismatchOfAnotherNameOnly() {
        service.createSubscriber(subscriber("first", busArn, "{}", "t1"), REGION);

        assertError("LimitExceededException", 400, TAG_LIMIT,
                () -> service.createSubscriber(subscriber("second", busArn, tagsOf(51), "t1"), REGION));
        assertError("IdempotentParameterMismatchException", 409, "ClientToken t1 was used with a different request.",
                () -> service.createSubscriber(subscriber("first", busArn, tagsOf(51), "t1"), REGION));
    }

    @Test
    void createEventSourceRefusesAReservedKeyInAnyCaseAndStoresNothing() {
        assertError("AccessDeniedException", 403, RESERVED, () -> service.createEventSource(
                webhook("new", "n1", busArn, "{\"aws:x\":\"v\"}"), REGION));
        assertError("AccessDeniedException", 403, RESERVED, () -> service.createEventSource(
                webhook("new", "n2", busArn, "{\"AWS:y\":\"v\"}"), REGION));

        assertEquals(1, sources.scan(key -> true).size());
        verify(secrets, times(1)).createSecret(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void createEventSourceAcceptsFiftyTagsAndRefusesFiftyOneWithoutASecret() {
        assertEquals(50, service.createEventSource(webhook("fifty", "n1", busArn, tagsOf(50)), REGION)
                .getTags().size());

        assertError("LimitExceededException", 400, TAG_LIMIT, () -> service.createEventSource(
                webhook("fifty-one", "n2", busArn, tagsOf(51)), REGION));
        assertEquals(2, sources.scan(key -> true).size());
        verify(secrets, times(2)).createSecret(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void createEventSourceAnswersAReservedKeyBeforeEverythingButAnotherAccountsRole() {
        String reserved = "{\"aws:x\":\"v\"}";
        assertError("AccessDeniedException", 403, RESERVED, () -> service.createEventSource(
                webhook("new", "n1", OTHER_ACCOUNT_BUS, reserved), REGION));
        assertError("AccessDeniedException", 403, RESERVED, () -> service.createEventSource(
                webhook("new", "n2", withOtherId(busArn), reserved), REGION));
        assertError("AccessDeniedException", 403, RESERVED, () -> service.createEventSource(
                webhook("hook", "n3", busArn, reserved), REGION));
        assertError("AccessDeniedException", 403, RESERVED, () -> service.createEventSource(
                webhook("new", "t", busArn, reserved), REGION));
        assertError("AccessDeniedException", 403, "Access denied.", () -> service.createEventSource(
                json(webhook("new", "n4", busArn, reserved).toString().replace(ROLE,
                        "arn:aws:iam::111111111111:role/Hook")), REGION));
        assertError("AccessDeniedException", 403, "Access denied.", () -> service.createEventSource(
                webhook("new", "n5", OTHER_ACCOUNT_BUS, "{}"), REGION));
    }

    @Test
    void createEventSourceAnswersTheBusTheNameClashTheMismatchAndTheManagedKeyBeforeTheLimit() {
        String missing = withOtherId(busArn);
        assertError("ResourceNotFoundException", 404, "Event bus not found: orders", () -> service.createEventSource(
                webhook("new", "n1", missing, tagsOf(51)), REGION));
        assertError("ResourceAlreadyExistsException", 409, "Resource already exists", () -> service.createEventSource(
                webhook("hook", "n2", busArn, tagsOf(51)), REGION));
        assertError("IdempotentParameterMismatchException", 409,
                "ClientToken was used by a previous request with different parameters",
                () -> service.createEventSource(webhook("other", "t", busArn, tagsOf(51)), REGION));

        KmsKey key = new KmsKey();
        key.setArn("arn:aws:kms:us-east-1:000000000000:key/aws-key");
        when(kms.describeKey("alias/aws/secretsmanager", REGION)).thenReturn(key);
        when(kms.isAwsManagedKey(key.getArn())).thenReturn(true);
        ObjectNode managed = (ObjectNode) webhook("managed", "n3", busArn, tagsOf(51));
        ((ObjectNode) managed.get("Configuration").get("WebhookEventsConfiguration"))
                .put("KmsKeyIdentifier", "alias/aws/secretsmanager");
        AwsException refused = assertThrows(AwsException.class, () -> service.createEventSource(managed, REGION));
        assertEquals("InvalidInputException", refused.getErrorCode());
        assertTrue(refused.getMessage().endsWith("because it is an AWS managed key. Supply a customer managed key, "
                + "or omit KmsKeyIdentifier to use the AWS managed key aws/secretsmanager"), refused.getMessage());
    }

    private static ObjectNode bus(String name, String tagsJson, String clientToken) {
        ObjectNode request = (ObjectNode) json("{\"Name\":\"" + name + "\",\"Tags\":" + tagsJson + "}");
        if (clientToken != null) {
            request.put("ClientToken", clientToken);
        }
        return request;
    }

    private static JsonNode subscriber(String name, String eventBusArn, String tagsJson, String clientToken) {
        ObjectNode request = (ObjectNode) json("{\"Name\":\"" + name + "\",\"EventBusArn\":\"" + eventBusArn
                + "\",\"InvokeConfiguration\":{\"TargetArn\":\"" + QUEUE + "\",\"RoleArn\":\"" + ROLE
                + "\"},\"Tags\":" + tagsJson + "}");
        if (clientToken != null) {
            request.put("ClientToken", clientToken);
        }
        return request;
    }

    private static JsonNode webhook(String name, String clientToken, String eventBusArn, String tagsJson) {
        return json("{\"ClientToken\":\"" + clientToken + "\",\"Name\":\"" + name + "\",\"EventBusArn\":\""
                + eventBusArn + "\",\"Configuration\":{\"WebhookEventsConfiguration\":"
                + "{\"AuthConfiguration\":{\"StaticTokenAuthConfiguration\":{\"TokenHttpHeader\":\"X-Tok\","
                + "\"SecretValue\":\"original-token\"}},\"RoleArn\":\"" + ROLE + "\"}},\"Tags\":" + tagsJson + "}");
    }

    private static String tagsOf(int count) {
        return MAPPER.valueToTree(numbered(count)).toString();
    }

    private void tag(String arn, Map<String, String> tags) {
        service.tagResource(tagRequest(arn, tags), REGION);
    }

    private void untag(String arn, String... keys) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("ResourceArn", arn);
        for (String key : keys) {
            request.withArray("TagKeys").add(key);
        }
        service.untagResource(request, REGION);
    }

    private static ObjectNode tagRequest(String arn, Map<String, String> tags) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("ResourceArn", arn);
        ObjectNode tagNode = request.putObject("Tags");
        tags.forEach(tagNode::put);
        return request;
    }

    private static JsonNode listRequest(String arn) {
        return MAPPER.createObjectNode().put("ResourceArn", arn);
    }

    private List<String> listedKeys(String arn) {
        return List.copyOf(service.listTagsForResource(listRequest(arn), REGION).keySet());
    }

    private static Map<String, String> numbered(int count) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            tags.put("k" + i, "v");
        }
        return tags;
    }

    private static Map<String, String> linked(String... keysAndValues) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            tags.put(keysAndValues[i], keysAndValues[i + 1]);
        }
        return tags;
    }

    private static void assertError(String code, int status, String message, Runnable call) {
        AwsException exception = assertThrows(AwsException.class, call::run);
        assertEquals(code, exception.getErrorCode());
        assertEquals(status, exception.getHttpStatus());
        assertEquals(message, exception.getMessage());
    }

    private static String withOtherId(String arn) {
        return arn.substring(0, arn.lastIndexOf('/') + 1) + "zzzzzzzzzzzzzzzzzzzzzzzzz";
    }

    private static JsonNode json(String value) {
        try {
            return MAPPER.readTree(value);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
