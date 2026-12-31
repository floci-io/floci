package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.cognito.model.CognitoAuthEvent;
import io.floci.aws.services.cognito.model.CognitoUser;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CognitoAuthEventsServiceTest {

    private static final String ADD_ON_REFUSAL = "This is an add on feature. Please update AdvancedSecurityMode "
            + "for your user pool to access this API.";

    private InMemoryStorage<String, CognitoAuthEvent> authEvents;
    private CognitoService service;

    @BeforeEach
    void setUp() {
        authEvents = new InMemoryStorage<>();
        AcmService acmService = mock(AcmService.class);
        CognitoCertificateStubs.everyCertificateIsIssued(acmService);
        // A frozen clock: every event is created in the same millisecond, so only the sequence orders them.
        Clock frozen = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        service = new CognitoService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), authEvents, "http://localhost:4566", null,
                new RegionResolver("us-east-1", "000000000000"), null, acmService, null, null, null, frozen, true,
                null);
    }

    @Test
    void onlyPlusWithAuditOrEnforcedRecordsEvents() {
        assertFalse(CognitoService.signInEventsEnabled(pool(null, null)));
        assertFalse(CognitoService.signInEventsEnabled(pool("ESSENTIALS", "AUDIT")));
        assertFalse(CognitoService.signInEventsEnabled(pool("LITE", "ENFORCED")));
        assertFalse(CognitoService.signInEventsEnabled(pool("PLUS", "OFF")));
        assertFalse(CognitoService.signInEventsEnabled(pool("PLUS", null)));
        assertTrue(CognitoService.signInEventsEnabled(pool("PLUS", "AUDIT")));
        assertTrue(CognitoService.signInEventsEnabled(pool("PLUS", "ENFORCED")));
    }

    @Test
    void ineligiblePoolRecordsNothing() {
        UserPool pool = createPool("ESSENTIALS", "AUDIT");
        CognitoUser user = createUser(pool, "alice");

        assertNull(service.recordSignInEvent(pool, user, true));
        assertEquals(0, authEvents.keys().size());
    }

    @Test
    void eventsCreatedInTheSameMillisecondListNewestFirstAcrossPages() {
        UserPool pool = createPool("PLUS", "AUDIT");
        CognitoUser user = createUser(pool, "alice");
        List<String> recorded = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            recorded.add(service.recordSignInEvent(pool, user, i % 2 == 0));
        }

        List<String> listed = new ArrayList<>();
        String token = null;
        do {
            Map<String, Object> page = service.adminListUserAuthEvents(pool.getId(), "alice", 2, token);
            for (Object event : (List<?>) page.get("AuthEvents")) {
                listed.add((String) ((Map<?, ?>) event).get("EventId"));
            }
            token = (String) page.get("NextToken");
        } while (token != null);

        List<String> newestFirst = new ArrayList<>(recorded);
        Collections.reverse(newestFirst);
        assertEquals(newestFirst, listed);
    }

    @Test
    void tokenSurvivesAnEventRecordedBetweenPages() {
        UserPool pool = createPool("PLUS", "AUDIT");
        CognitoUser user = createUser(pool, "alice");
        String oldest = service.recordSignInEvent(pool, user, true);
        String middle = service.recordSignInEvent(pool, user, true);
        String newest = service.recordSignInEvent(pool, user, true);

        Map<String, Object> first = service.adminListUserAuthEvents(pool.getId(), "alice", 2, null);
        service.recordSignInEvent(pool, user, false);
        Map<String, Object> second = service.adminListUserAuthEvents(pool.getId(), "alice", 2,
                (String) first.get("NextToken"));

        List<?> secondEvents = (List<?>) second.get("AuthEvents");
        assertEquals(1, secondEvents.size());
        assertEquals(oldest, ((Map<?, ?>) secondEvents.get(0)).get("EventId"));
        assertNotNull(middle);
        assertNotNull(newest);
        assertFalse(second.containsKey("NextToken"));
    }

    @Test
    void completingAnEventMarksPassAndAddsTheMfaChallenge() {
        UserPool pool = createPool("PLUS", "ENFORCED");
        CognitoUser user = createUser(pool, "alice");
        String eventId = service.recordSignInEvent(pool, user, true);

        service.completeSignInEvent(pool.getId(), user, eventId, true);

        List<?> events = (List<?>) service.adminListUserAuthEvents(pool.getId(), "alice", null, null)
                .get("AuthEvents");
        Map<?, ?> event = (Map<?, ?>) events.get(0);
        assertEquals("Pass", event.get("EventResponse"));
        assertEquals(2, ((List<?>) event.get("ChallengeResponses")).size());
        assertFalse(event.containsKey("EventRisk"));
    }

    @Test
    void deletingTheUserOrThePoolDeletesItsEvents() {
        UserPool pool = createPool("PLUS", "AUDIT");
        CognitoUser alice = createUser(pool, "alice");
        CognitoUser bob = createUser(pool, "bob");
        service.recordSignInEvent(pool, alice, true);
        service.recordSignInEvent(pool, bob, true);
        assertEquals(2, authEvents.keys().size());

        service.adminDeleteUser(pool.getId(), "alice");
        assertEquals(1, authEvents.keys().size());

        service.deleteUserPool(pool.getId());
        assertEquals(0, authEvents.keys().size());
    }

    @Test
    void delimiterOverlappingSubsKeepTheirOwnEvents() {
        UserPool pool = createPool("PLUS", "AUDIT");
        CognitoUser shortSub = createUserWithSub(pool, "short-user", "a");
        CognitoUser longSub = createUserWithSub(pool, "long-user", "a::b");
        String shortEvent = service.recordSignInEvent(pool, shortSub, true);
        String longEvent = service.recordSignInEvent(pool, longSub, true);

        assertEquals(List.of(shortEvent), listedEventIds(pool.getId(), "short-user"));
        assertEquals(List.of(longEvent), listedEventIds(pool.getId(), "long-user"));

        service.adminDeleteUser(pool.getId(), "short-user");

        assertEquals(List.of(longEvent), listedEventIds(pool.getId(), "long-user"));
        assertEquals(1, authEvents.keys().size());
    }

    @Test
    void delimiterOverlappingPoolIdsKeepTheirOwnEvents() {
        UserPool outer = createPoolWithId("us-east-1_pool");
        UserPool inner = createPoolWithId("us-east-1_pool::x");
        CognitoUser outerUser = createUserWithSub(outer, "alice", "x::alice");
        CognitoUser innerUser = createUserWithSub(inner, "alice", "alice");
        String outerEvent = service.recordSignInEvent(outer, outerUser, true);
        String innerEvent = service.recordSignInEvent(inner, innerUser, true);

        assertEquals(List.of(outerEvent), listedEventIds(outer.getId(), "alice"));
        assertEquals(List.of(innerEvent), listedEventIds(inner.getId(), "alice"));

        service.deleteUserPool(outer.getId());

        assertEquals(List.of(innerEvent), listedEventIds(inner.getId(), "alice"));
        assertEquals(1, authEvents.keys().size());
    }

    @Test
    void signInEventsOfADeletedUserAreNotRecreated() {
        UserPool pool = createPool("PLUS", "AUDIT");
        CognitoUser stale = createUser(pool, "alice");
        String eventId = service.recordSignInEvent(pool, stale, true);
        service.adminDeleteUser(pool.getId(), "alice");
        assertEquals(0, authEvents.keys().size());

        service.completeSignInEvent(pool.getId(), stale, eventId, true);
        assertEquals(0, authEvents.keys().size());

        assertNull(service.recordSignInEvent(pool, stale, true));
        assertEquals(0, authEvents.keys().size());
    }

    @Test
    void ineligibleListingFailsBeforeTheUserIsLookedUp() {
        UserPool pool = createPool("ESSENTIALS", null);

        AwsException error = assertThrows(AwsException.class,
                () -> service.adminListUserAuthEvents(pool.getId(), "nobody", null, null));
        assertEquals("UserPoolAddOnNotEnabledException", error.getErrorCode());
        assertEquals(ADD_ON_REFUSAL, error.getMessage());
    }

    @Test
    void adminFeedbackIsListedAsTheEventsFeedbackFromAdmin() {
        UserPool pool = createPool("PLUS", "AUDIT");
        CognitoUser user = createUser(pool, "alice");
        String rated = service.recordSignInEvent(pool, user, true);
        String unrated = service.recordSignInEvent(pool, user, false);

        service.adminUpdateAuthEventFeedback(pool.getId(), "alice", rated, "Valid");
        assertEquals(Map.of("FeedbackValue", "Valid", "Provider", "Admin",
                "FeedbackDate", EpochSeconds.fromMillis(Instant.parse("2026-01-01T00:00:00Z").toEpochMilli())),
                listedEvent(pool.getId(), "alice", rated).get("EventFeedback"));
        assertFalse(listedEvent(pool.getId(), "alice", unrated).containsKey("EventFeedback"));

        service.adminUpdateAuthEventFeedback(pool.getId(), "alice", rated, "Invalid");
        assertEquals("Invalid",
                ((Map<?, ?>) listedEvent(pool.getId(), "alice", rated).get("EventFeedback")).get("FeedbackValue"));
    }

    @Test
    void adminFeedbackNamingAUserThePoolDoesNotHaveIsRefusedLikeAWrongPassword() {
        UserPool pool = createPool("PLUS", "AUDIT");
        CognitoUser user = createUser(pool, "alice");
        String eventId = service.recordSignInEvent(pool, user, true);

        AwsException stranger = assertThrows(AwsException.class,
                () -> service.adminUpdateAuthEventFeedback(pool.getId(), "stranger", eventId, "Invalid"));
        assertEquals("NotAuthorizedException", stranger.getErrorCode());
        assertEquals("Incorrect username or password.", stranger.getMessage());
        assertFalse(listedEvent(pool.getId(), "alice", eventId).containsKey("EventFeedback"));

        service.adminDeleteUser(pool.getId(), "alice");
        AwsException deleted = assertThrows(AwsException.class,
                () -> service.adminUpdateAuthEventFeedback(pool.getId(), "alice", eventId, "Valid"));
        assertEquals("NotAuthorizedException", deleted.getErrorCode());
    }

    @Test
    void adminFeedbackOnAnEventThatIsNotTheUsersIsAnInvalidEventId() {
        UserPool pool = createPool("PLUS", "AUDIT");
        createUser(pool, "alice");
        CognitoUser bob = createUser(pool, "bob");
        String bobsEvent = service.recordSignInEvent(pool, bob, true);

        for (String eventId : List.of(bobsEvent, "00000000-0000-4000-8000-000000000000")) {
            AwsException error = assertThrows(AwsException.class,
                    () -> service.adminUpdateAuthEventFeedback(pool.getId(), "alice", eventId, "Valid"));
            assertEquals("InvalidParameterException", error.getErrorCode());
            assertEquals("EventId is invalid", error.getMessage());
        }
        assertFalse(listedEvent(pool.getId(), "bob", bobsEvent).containsKey("EventFeedback"));
    }

    @Test
    void feedbackIsRefusedOnAPoolWithoutThreatProtectionBeforeTheUserIsLookedUp() {
        UserPool pool = createPool("ESSENTIALS", null);

        AwsException admin = assertThrows(AwsException.class, () -> service.adminUpdateAuthEventFeedback(
                pool.getId(), "nobody", "00000000-0000-0000-0000-000000000000", "Valid"));
        assertEquals("UserPoolAddOnNotEnabledException", admin.getErrorCode());
        assertEquals(ADD_ON_REFUSAL, admin.getMessage());
        AwsException self = assertThrows(AwsException.class, () -> service.updateAuthEventFeedback(pool.getId(),
                "nobody", "00000000-0000-0000-0000-000000000000", "forged-feedback-token.not-real", "Invalid"));
        assertEquals("UserPoolAddOnNotEnabledException", self.getErrorCode());
        assertEquals(ADD_ON_REFUSAL, self.getMessage());
    }

    @Test
    void updateAuthEventFeedbackRefusesEveryTokenWithoutLookingTheUserUp() {
        UserPool pool = createPool("PLUS", "AUDIT");
        CognitoUser user = createUser(pool, "alice");
        String eventId = service.recordSignInEvent(pool, user, true);

        for (String username : List.of("alice", "no-such-user-ever")) {
            AwsException refused = assertThrows(AwsException.class, () -> service.updateAuthEventFeedback(
                    pool.getId(), username, eventId, "c2lnbmFs-ZmVlZC9iYWNr_dG9rZW4=", "Valid"));
            assertEquals("NotAuthorizedException", refused.getErrorCode());
            assertEquals("Invalid session provided", refused.getMessage());
        }
        assertFalse(listedEvent(pool.getId(), "alice", eventId).containsKey("EventFeedback"));

        AwsException missingPool = assertThrows(AwsException.class, () -> service.updateAuthEventFeedback(
                "us-east-1_NoSuchPool2", "alice", eventId, "c2lnbmFs-ZmVlZC9iYWNr_dG9rZW4=", "Valid"));
        assertEquals("ResourceNotFoundException", missingPool.getErrorCode());
        assertEquals("User pool us-east-1_NoSuchPool2 does not exist.", missingPool.getMessage());
    }

    @Test
    void feedbackMembersAreValidatedBeforeThePoolIsLookedUp() {
        AwsException dotted = assertThrows(AwsException.class, () -> service.adminUpdateAuthEventFeedback(
                "us-east-1_missing", "alice", "a1b2c3d4.event", "Invalid"));
        assertEquals("InvalidParameterException", dotted.getErrorCode());
        assertEquals("1 validation error detected: Value 'a1b2c3d4.event' at 'eventId' failed to satisfy "
                + "constraint: Member must satisfy regular expression pattern: [\\w+-]+", dotted.getMessage());

        String overlong = "fabricated-event-id-80de6819-da58-4799-a9de-2dc995201269";
        AwsException two = assertThrows(AwsException.class, () -> service.adminUpdateAuthEventFeedback(
                "us-east-1_missing", "alice", overlong, "valid"));
        assertEquals("2 validation errors detected: Value '" + overlong + "' at 'eventId' failed to satisfy "
                + "constraint: Member must have length less than or equal to 50; Value 'valid' at 'feedbackValue' "
                + "failed to satisfy constraint: Member must satisfy enum value set: [Invalid, Valid]",
                two.getMessage());

        AwsException token = assertThrows(AwsException.class, () -> service.updateAuthEventFeedback(
                "us-east-1_missing", "alice", "4f2a9c1e-77b0-4d3e-9a51-0c6e8d2b3f10",
                "c2lnbmFs+ZmVlZC9iYWNr/dG9rZW4=", "Valid"));
        assertEquals("InvalidParameterException", token.getErrorCode());
        assertEquals("1 validation error detected: Value at 'feedbackToken' failed to satisfy constraint: "
                + "Member must satisfy regular expression pattern: [A-Za-z0-9-_=.]+", token.getMessage());
    }

    private Map<?, ?> listedEvent(String poolId, String username, String eventId) {
        for (Object event : (List<?>) service.adminListUserAuthEvents(poolId, username, null, null)
                .get("AuthEvents")) {
            if (eventId.equals(((Map<?, ?>) event).get("EventId"))) {
                return (Map<?, ?>) event;
            }
        }
        throw new AssertionError("event " + eventId + " is not listed for " + username);
    }

    private UserPool createPool(String tier, String mode) {
        Map<String, Object> request = new HashMap<>();
        request.put("PoolName", "events");
        request.put("UserPoolTier", tier);
        if (mode != null) {
            request.put("UserPoolAddOns", Map.of("AdvancedSecurityMode", mode));
        }
        return service.createUserPool(request, "us-east-1");
    }

    private CognitoUser createUser(UserPool pool, String username) {
        service.adminCreateUser(pool.getId(), username, Map.of(), "TempPass1!");
        return service.adminGetUser(pool.getId(), username);
    }

    private List<String> listedEventIds(String poolId, String username) {
        List<String> ids = new ArrayList<>();
        for (Object event : (List<?>) service.adminListUserAuthEvents(poolId, username, null, null)
                .get("AuthEvents")) {
            ids.add((String) ((Map<?, ?>) event).get("EventId"));
        }
        return ids;
    }

    private UserPool createPoolWithId(String id) {
        Map<String, Object> request = new HashMap<>();
        request.put("PoolName", "events");
        request.put("UserPoolTier", "PLUS");
        request.put("UserPoolAddOns", Map.of("AdvancedSecurityMode", "AUDIT"));
        request.put("UserPoolTags", new HashMap<>(Map.of("floci:override-id", id)));
        return service.createUserPool(request, "us-east-1");
    }

    private CognitoUser createUserWithSub(UserPool pool, String username, String sub) {
        service.adminCreateUser(pool.getId(), username, Map.of("sub", sub), "TempPass1!");
        return service.adminGetUser(pool.getId(), username);
    }

    private static UserPool pool(String tier, String mode) {
        UserPool pool = new UserPool();
        pool.setUserPoolTier(tier);
        if (mode != null) {
            pool.setUserPoolAddOns(Map.of("AdvancedSecurityMode", mode));
        }
        return pool;
    }
}
