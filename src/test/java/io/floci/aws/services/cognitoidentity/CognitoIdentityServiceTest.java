package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.FederatedLogins;
import io.floci.aws.core.common.FederatedLogins.SamlLogin;
import io.floci.aws.core.common.FederatedLogins.Standing;
import io.floci.aws.core.common.IdentityPoolSessions;
import io.floci.aws.core.common.IdentityPoolTokenKeys;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognitoidentity.model.CognitoIdentityProvider;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import io.floci.aws.services.cognitoidentity.model.PooledIdentity;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CognitoIdentityServiceTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    private static final String FLOCI = "http://floci.test:4566";
    private static final String NORTH = "cognito-idp.us-east-1.amazonaws.com/us-east-1_north";
    private static final String SOUTH = "cognito-idp.us-east-1.amazonaws.com/us-east-1_south";
    private static final String IDENTITY_ID = "us-east-1:[0-9a-f-]{36}";
    private static final String IDENTITY = "us-east-1:00000000-0000-4000-8000-00000000000a";
    private static final String SIGNATURE = "c2lnbmF0dXJl";
    private static final String DEVELOPER = "login.example.com";
    private static final String OWN_ISSUER = "cognito-identity.amazonaws.com";
    private static final String GUEST_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/guest";
    private static final String MEMBER_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/member";
    private static final String SAML = "arn:aws:iam::" + ACCOUNT + ":saml-provider/corp";
    private static final String ADMIN_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/admin";
    private static final IdentityPoolSessions.Session SESSION = new IdentityPoolSessions.Session("ASIAEXAMPLE",
            "secret", "session", Instant.parse("2026-12-27T11:00:00Z"));
    private static final String LOGINS_DONT_MATCH =
            "Logins don't match. Please include at least one valid login for this identity or identity pool.";

    private final InMemoryStorage<String, IdentityPool> raw = new InMemoryStorage<>();
    private final CognitoService userPools = userPools();
    private final FederatedLogins federatedLogins = mock(FederatedLogins.class);
    private final IdentityPoolSessions sessions = mock(IdentityPoolSessions.class);
    private final ManualClock clock = new ManualClock(Instant.parse("2026-12-27T10:00:00.123456Z"));
    private final CognitoIdentityService service = new CognitoIdentityService(
            new InMemoryStorageFactory(ACCOUNT).withStore("cognitoidentity-pools.json",
                    new AccountAwareStorageBackend<>(raw, null, ACCOUNT)),
            new RegionResolver(REGION, ACCOUNT),
            JacksonConfig.jsonMapper(),
            userPools,
            federatedLogins,
            sessions,
            new WebIdentityTokenVerifier(JacksonConfig.jsonMapper()),
            clock);

    // A user pool issues its tokens under Floci's base URL, as CognitoService.getIssuer gives it, and a token here
    // carries the signature of the user pool its iss names when its signature part is SIGNATURE.
    private static CognitoService userPools() {
        CognitoService userPools = mock(CognitoService.class);
        when(userPools.getIssuer(anyString())).thenAnswer(call -> FLOCI + "/" + call.getArgument(0));
        when(userPools.verifiedIssuingPoolId(anyString())).thenAnswer(call -> signingPool(call.getArgument(0)));
        return userPools;
    }

    private static Optional<String> signingPool(String token) {
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || !parts[2].equals(SIGNATURE)) {
            return Optional.empty();
        }
        String issuer = JsonNodes.asText(JacksonConfig.jsonMapper().readTree(Base64Url.decode(parts[1])).path("iss"), "");
        return Optional.of(issuer.substring(issuer.lastIndexOf('/') + 1));
    }

    @Test
    void getIdMintsANewGuestIdentityEachCallOnlyInAPoolThatAllowsThem() {
        String open = pool(true).getIdentityPoolId();
        String closed = pool(false).getIdentityPoolId();

        String first = service.getId(open, null, REGION);
        String second = service.getId(open, Map.of(), REGION);

        assertTrue(first.matches(IDENTITY_ID), first);
        assertNotEquals(first, second);
        assertRefused("NotAuthorizedException", "Unauthenticated access is not supported for this identity pool.",
                () -> service.getId(closed, null, REGION));
    }

    @Test
    void aGuestIsDescribedWithoutLoginsUntilOneIsLinkedToIt() {
        String poolId = developerPool();
        String guest = service.getId(poolId, null, REGION);
        Instant created = Instant.parse("2026-12-27T10:00:00.123Z");
        assertEquals(new PooledIdentity(guest, poolId, created, created, List.of()),
                service.describeIdentity(guest, REGION));

        clock.advance(Duration.ofSeconds(5));
        signIn(poolId, guest, "member");
        PooledIdentity linked = new PooledIdentity(guest, poolId, created, created.plusSeconds(5), List.of(DEVELOPER));
        assertEquals(linked, service.describeIdentity(guest, REGION));

        clock.advance(Duration.ofSeconds(5));
        signIn(poolId, guest, "member");
        assertEquals(linked, service.describeIdentity(guest, REGION), "a login it already has changes nothing");
        assertRefused("ResourceNotFoundException", "Identity '" + guest + "' not found.",
                () -> service.describeIdentity(guest, "eu-west-1"));
    }

    @Test
    void anIdentityOfAnotherPoolTakesNoLogin() {
        String guest = service.getId(developerPool(), null, REGION);
        String other = developerPool();
        assertRefused("ResourceNotFoundException", "Identity '" + guest + "' not found.",
                () -> signIn(other, guest, "member"));
    }

    @Test
    void identitiesAreListedNewestFirstAPageAtATime() {
        String poolId = developerPool();
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            ids.addFirst(service.getId(poolId, null, REGION));
            clock.advance(Duration.ofSeconds(1));
        }
        service.getId(developerPool(), null, REGION);

        CognitoIdentityService.IdentityPage first = service.listIdentities(poolId, 1, null, false, REGION);
        assertEquals(ids.subList(0, 1), ids(first));
        service.deleteIdentities(ids.subList(0, 1), REGION);
        CognitoIdentityService.IdentityPage rest = service.listIdentities(poolId, 2, first.nextToken(), false, REGION);
        assertEquals(ids.subList(1, 3), ids(rest));
        assertNull(rest.nextToken());

        String otherPool = developerPool();
        assertRefused("InvalidParameterException", "Invalid NextToken: " + first.nextToken(),
                () -> service.listIdentities(otherPool, 1, first.nextToken(), false, REGION));
    }

    @Test
    void aDeletedIdentityLosesItsLoginsAndUnknownIdsArePassedOver() {
        String poolId = developerPool();
        String identity = signIn(poolId, null, "member");
        String kept = signIn(poolId, null, "other");
        String unknown = "us-east-1:00000000-0000-4000-8000-000000000001";

        assertRefused("InvalidParameterException", "List of identityIds contains duplicates.",
                () -> service.deleteIdentities(List.of(identity, unknown, identity), REGION));
        service.deleteIdentities(List.of(unknown, identity), REGION);

        assertRefused("ResourceNotFoundException", "Identity '" + identity + "' not found.",
                () -> service.describeIdentity(identity, REGION));
        assertEquals(kept, signIn(poolId, null, "other"));
        assertNotEquals(identity, signIn(poolId, null, "member"));
    }

    @Test
    void theIdentitiesOfADeletedPoolAreGone() {
        String poolId = developerPool();
        String guest = service.getId(poolId, null, REGION);
        service.deleteIdentityPool(poolId, REGION);
        assertRefused("ResourceNotFoundException", "Identity '" + guest + "' not found.",
                () -> service.describeIdentity(guest, REGION));
    }

    @Test
    void anIdentityAnEarlierFlociLinkedIsReadFromItsPool() {
        String poolId = pool(true, provider(NORTH, false)).getIdentityPoolId();
        IdentityPool pool = service.describeIdentityPool(poolId, REGION);
        pool.getDeveloperIdentities().put(NORTH + ":user:1", IDENTITY);
        pool.getDeveloperIdentities().put("retired.example.com:user", IDENTITY);

        PooledIdentity identity = service.describeIdentity(IDENTITY, REGION);
        assertEquals(List.of(NORTH, "retired.example.com"), identity.logins());
        assertEquals(Instant.parse("2026-12-27T10:00:00.123Z"), identity.creationDate());
        assertEquals(List.of(identity), service.listIdentities(poolId, 60, null, false, REGION).identities());

        service.deleteIdentities(List.of(IDENTITY), REGION);
        assertEquals(List.of(), service.listIdentities(poolId, 60, null, false, REGION).identities());
    }

    @Test
    void anIdentityAnEarlierFlociLinkedKeepsTheProvidersThePoolDrops() {
        String poolId = pool(true, provider("host.example.com:8443/oidc", false)).getIdentityPoolId();
        Map<String, String> linked = service.describeIdentityPool(poolId, REGION).getDeveloperIdentities();
        linked.put("host.example.com:8443/oidc:user", IDENTITY);
        String retired = REGION + ":0b6b2c1e-1f6e-4d7a-9a51-3c1f7f0e2d4a";
        linked.put("https://retired.example.com:user:1", retired);
        IdentityPool update = new IdentityPool();
        update.setIdentityPoolId(poolId);
        update.setIdentityPoolName("get id");
        update.setAllowUnauthenticatedIdentities(true);

        service.updateIdentityPool(update, REGION);

        assertEquals(List.of("host.example.com:8443/oidc"), service.describeIdentity(IDENTITY, REGION).logins());
        assertEquals(List.of("https://retired.example.com"), service.describeIdentity(retired, REGION).logins());
        assertEquals(Set.of(IDENTITY, retired),
                Set.copyOf(ids(service.listIdentities(poolId, 60, null, false, REGION))));
    }

    @Test
    void aMergeMovesTheLoginsToTheSourceUsersIdentityAndDisablesTheOther() {
        String poolId = developerPool();
        String left = signIn(poolId, null, "destination");
        String kept = signIn(poolId, null, "source");
        clock.advance(Duration.ofSeconds(5));

        assertEquals(kept, merge(poolId, "source", "destination"));
        assertEquals(kept, merge(poolId, "source", "destination"), "the two are one user already");

        assertEquals(List.of(DEVELOPER, DEVELOPER), service.describeIdentity(kept, REGION).logins());
        PooledIdentity disabled = service.describeIdentity(left, REGION);
        assertEquals(List.of("DISABLED", REGION), disabled.logins());
        assertEquals(disabled.creationDate().plusSeconds(5), disabled.lastModifiedDate());
        assertEquals(List.of(kept), ids(service.listIdentities(poolId, 60, null, true, REGION)));
        assertEquals(Set.of(kept, left), Set.copyOf(ids(service.listIdentities(poolId, 60, null, false, REGION))));
        assertEquals(new CognitoIdentityService.DeveloperUsers(kept, List.of("destination", "source"), null),
                lookup(poolId, kept, null, 60, null));
        assertEquals(kept, signIn(poolId, left, "destination"), "the disabled identity leads to the one kept");
        assertRefused("NotAuthorizedException", "You do not have access to this identity",
                () -> lookup(poolId, left, null, 60, null));

        service.unlinkDeveloperIdentity(kept, poolId, DEVELOPER, "destination", REGION);
        assertEquals(List.of(DEVELOPER), service.describeIdentity(kept, REGION).logins());
        assertEquals(kept, signIn(poolId, null, "source"));
        assertNotEquals(kept, signIn(poolId, null, "destination"));
    }

    @Test
    void aMergeRefusesUnknownUsersAnotherProviderAndTwoUsersOfOnePublicProvider() {
        String poolId = mixedPool();
        String ivy = signIn(poolId, service.getId(poolId, Map.of(NORTH, idToken("us-east-1_north", "ivy")), REGION),
                "ivy");
        String jon = signIn(poolId, service.getId(poolId, Map.of(NORTH, idToken("us-east-1_north", "jon")), REGION),
                "jon");

        assertRefused("ResourceNotFoundException", "User 'ghost' not found.", () -> merge(poolId, "ghost", "ivy"));
        assertRefused("ResourceNotFoundException", "User 'ghost' not found.", () -> merge(poolId, "ivy", "ghost"));
        assertRefused("InvalidParameterException",
                "This identity pool does not support the specified developer provider.",
                () -> service.mergeDeveloperIdentities(poolId, "login.other.com", "ivy", "jon", REGION));
        assertRefused("ResourceConflictException", "Cannot merge these identities.",
                () -> merge(poolId, "ivy", "jon"));

        assertEquals(ivy, lookup(poolId, null, "ivy", 60, null).identityId());
        assertEquals(jon, lookup(poolId, null, "jon", 60, null).identityId());
    }

    @Test
    void aMergeRefusesMoreThanTwentyLogins() {
        String poolId = developerPool();
        String first = signIn(poolId, null, "first");
        for (int i = 1; i < 20; i++) {
            signIn(poolId, first, "first" + i);
        }
        String second = signIn(poolId, null, "second");

        assertRefused("InvalidParameterException", "The number of linked logins is limited to 20.",
                () -> merge(poolId, "second", "first"));
        assertEquals(second, signIn(poolId, null, "second"));
    }

    @Test
    void aFullIdentityTakesNoNewLoginAndNoGuest() {
        String poolId = mixedPool();
        IdentityPool pool = service.describeIdentityPool(poolId, REGION);
        pool.setCognitoIdentityProviders(new ArrayList<>(List.of(provider(NORTH, false), provider(SOUTH, false))));
        String ana = idToken("us-east-1_north", "ana");
        String full = service.getId(poolId, Map.of(NORTH, ana), REGION);
        for (int i = 1; i < 20; i++) {
            service.getOpenIdTokenForDeveloperIdentity(poolId, full, Map.of(DEVELOPER, "user" + i), null, null, REGION);
        }
        String guest = service.getId(poolId, null, REGION);
        Map<String, String> logins = Map.of(NORTH, ana, SOUTH, idToken("us-east-1_south", "cai"));
        String limit = "The number of linked logins is limited to 20.";

        assertRefused("InvalidParameterException", limit, () -> service.getOpenIdToken(full, logins, REGION));
        assertRefused("InvalidParameterException", limit, () -> service.getOpenIdToken(guest, logins, REGION));
        assertRefused("InvalidParameterException", limit, () -> service.getId(poolId, logins, REGION));
        assertRefused("InvalidParameterException", limit, () -> signIn(poolId, full, "user20"));

        assertEquals(List.of(), service.describeIdentity(guest, REGION).logins());
        claims(service.getOpenIdToken(full, Map.of(NORTH, ana), REGION), full);
    }

    @Test
    void aLookupResolvesAUserOrAnIdentityAndPagesItsUsers() {
        String poolId = developerPool();
        String identity = signIn(poolId, null, "b");
        signIn(poolId, identity, "c");
        signIn(poolId, identity, "a");
        String other = signIn(poolId, null, "other");
        String guest = service.getId(poolId, null, REGION);

        assertEquals(new CognitoIdentityService.DeveloperUsers(identity, List.of("b"), null),
                lookup(poolId, null, "b", 1, null));
        assertEquals(List.of("b"), lookup(poolId, identity, "b", 1, null).developerUserIdentifiers());
        CognitoIdentityService.DeveloperUsers first = lookup(poolId, identity, null, 2, null);
        assertEquals(List.of("a", "b"), first.developerUserIdentifiers());
        assertEquals(new CognitoIdentityService.DeveloperUsers(identity, List.of("c"), null),
                lookup(poolId, identity, null, 2, first.nextToken()));

        assertRefused("InvalidParameterException", "Invalid NextToken: " + first.nextToken(),
                () -> lookup(poolId, other, null, 2, first.nextToken()));
        assertRefused("InvalidParameterException",
                "Please specify either an identity id or developer user identifier",
                () -> lookup(poolId, null, null, 1, null));
        assertRefused("ResourceConflictException", "The provided user identifier and identity id do not match.",
                () -> lookup(poolId, other, "b", 1, null));
        assertRefused("NotAuthorizedException", "You do not have access to this identity",
                () -> lookup(poolId, null, "nobody", 1, null));
        assertRefused("NotAuthorizedException", "You do not have access to this identity",
                () -> lookup(poolId, guest, null, 1, null));
        String otherPool = developerPool();
        assertRefused("NotAuthorizedException", "You do not have access to this identity",
                () -> lookup(otherPool, identity, null, 1, null));
    }

    @Test
    void anUnlinkedDeveloperUserSignsInAsANewIdentity() {
        String poolId = developerPool();
        String old = signIn(poolId, null, "member");
        String other = signIn(poolId, null, "other");

        assertRefused("ResourceConflictException",
                "The developer user identifier 'other' is already linked to another identity.",
                () -> service.unlinkDeveloperIdentity(old, poolId, DEVELOPER, "other", REGION));
        assertRefused("InvalidParameterException",
                "This identity pool does not support the specified developer provider.",
                () -> service.unlinkDeveloperIdentity(old, poolId, "login.other.com", "member", REGION));
        String otherPool = developerPool();
        assertRefused("NotAuthorizedException", "Access to Identity '" + old + "' is forbidden.",
                () -> service.unlinkDeveloperIdentity(old, otherPool, DEVELOPER, "member", REGION));

        service.unlinkDeveloperIdentity(old, poolId, DEVELOPER, "member", REGION);
        PooledIdentity disabled = service.describeIdentity(old, REGION);
        assertEquals(List.of("DISABLED"), disabled.logins());
        clock.advance(Duration.ofSeconds(5));
        service.unlinkDeveloperIdentity(old, poolId, DEVELOPER, "member", REGION);
        assertEquals(disabled, service.describeIdentity(old, REGION), "a second unlink changes nothing");

        assertRefused("NotAuthorizedException", LOGINS_DONT_MATCH, () -> signIn(poolId, old, "member"));
        String renewed = signIn(poolId, null, "member");
        assertNotEquals(old, renewed);
        assertEquals(renewed, signIn(poolId, old, "member"));
        assertEquals(other, signIn(poolId, null, "other"));
    }

    @Test
    void anUnlinkedPublicLoginResolvesToANewIdentity() {
        String poolId = mixedPool();
        Map<String, String> ivy = Map.of(NORTH, idToken("us-east-1_north", "ivy"));
        String old = service.getId(poolId, ivy, REGION);
        signIn(poolId, old, "ivy");

        service.unlinkIdentity(old, ivy, List.of("graph.facebook.com"), REGION);
        assertEquals(List.of(NORTH, DEVELOPER), service.describeIdentity(old, REGION).logins());
        service.unlinkIdentity(old, ivy, List.of("floci.test:4566/us-east-1_north"), REGION);
        assertEquals(List.of(DEVELOPER), service.describeIdentity(old, REGION).logins());
        assertEquals(old, signIn(poolId, null, "ivy"));

        String renewed = service.getId(poolId, ivy, REGION);
        assertNotEquals(old, renewed);
        service.unlinkIdentity(renewed, ivy, List.of(NORTH), REGION);
        assertEquals(List.of("DISABLED"), service.describeIdentity(renewed, REGION).logins());
        assertRefused("NotAuthorizedException", LOGINS_DONT_MATCH,
                () -> service.unlinkIdentity(renewed, ivy, List.of(NORTH), REGION));
    }

    @Test
    void anUnlinkTakesALoginOfTheIdentityWithAPublicProvider() {
        String poolId = mixedPool();
        Map<String, String> ivy = Map.of(NORTH, idToken("us-east-1_north", "ivy"));
        Map<String, String> jon = Map.of(NORTH, idToken("us-east-1_north", "jon"));
        String identity = service.getId(poolId, ivy, REGION);
        signIn(poolId, identity, "ivy");
        service.getId(poolId, jon, REGION);
        String guest = service.getId(poolId, null, REGION);

        assertRefused("NotAuthorizedException", "Cannot unlink unauthenticated user.",
                () -> service.unlinkIdentity(guest, ivy, List.of(NORTH), REGION));
        assertRefused("NotAuthorizedException", "Access to Identity '" + identity + "' is forbidden.",
                () -> service.unlinkIdentity(identity, Map.of(), List.of(), REGION));
        assertRefused("NotAuthorizedException", LOGINS_DONT_MATCH,
                () -> service.unlinkIdentity(identity, jon, List.of(NORTH), REGION));
        assertRefused("NotAuthorizedException", "Invalid login token. Not a valid OpenId Connect identity token.",
                () -> service.unlinkIdentity(identity, Map.of(NORTH, "bogus"), List.of(NORTH), REGION));
        assertRefused("InvalidParameterException", "Please provide a valid public provider",
                () -> service.unlinkIdentity(identity, Map.of(DEVELOPER, "ivy"), List.of(NORTH), REGION));
        assertRefused("ResourceConflictException", "A login presented for identity '" + identity
                        + "' is already linked to another identity.",
                () -> service.unlinkIdentity(identity, Map.of(DEVELOPER, "ivy", NORTH,
                        idToken("us-east-1_north", "jon")), List.of(NORTH), REGION));

        assertEquals(List.of(NORTH, DEVELOPER), service.describeIdentity(identity, REGION).logins());
        assertEquals(identity, service.getId(poolId, ivy, REGION));
    }

    @Test
    void anUnlinkTakesNoDeveloperUserAsProofAndUnlinksNone() {
        String poolId = mixedPool();
        Map<String, String> ivy = Map.of(NORTH, idToken("us-east-1_north", "ivy"));
        String identity = service.getId(poolId, ivy, REGION);
        signIn(poolId, identity, "ivy");

        assertRefused("NotAuthorizedException", LOGINS_DONT_MATCH, () -> service.unlinkIdentity(identity,
                Map.of(DEVELOPER, "ivy", NORTH, idToken("us-east-1_north", "stranger")), List.of(NORTH), REGION));
        service.unlinkIdentity(identity, ivy, List.of(DEVELOPER), REGION);

        assertEquals(List.of(NORTH, DEVELOPER), service.describeIdentity(identity, REGION).logins());
        assertEquals(identity, signIn(poolId, null, "ivy"));
    }

    @Test
    void theKeyOfADeletedPoolIsKeptWhileItsTokensMayBeValid() {
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("retired");
        spec.setAllowUnauthenticatedIdentities(true);
        String poolId = service.createIdentityPool(spec, REGION).getIdentityPoolId();
        service.getOpenIdToken(service.getId(poolId, Map.of(), REGION), Map.of(), REGION);
        String issuer = CognitoIdentityService.issuerForRegion(REGION);
        IdentityPoolTokenKeys.PoolKey key = service.findSigningKey(issuer, poolId).orElseThrow();
        assertEquals(ACCOUNT, key.accountId());
        assertEquals("cognito-identity.amazonaws.com", key.listedIssuer());
        assertEquals(Optional.empty(), service.findSigningKey("https://other.example.com", poolId));
        assertEquals(Optional.empty(), service.findSigningKey(issuer, IDENTITY));
        assertEquals(Optional.empty(), service.findSigningKey(issuer, "other"));

        service.deleteIdentityPool(poolId, REGION);

        assertEquals(Optional.of(key), service.findSigningKey(issuer, poolId));
        clock.advance(Duration.ofDays(1));
        assertEquals(Optional.empty(), service.findSigningKey(issuer, poolId));
    }

    @Test
    void anUnlinkedSamlLoginResolvesToANewIdentity() {
        String poolId = samlPool().getIdentityPoolId();
        assertedBy("one", List.of());
        Map<String, String> assertion = Map.of(SAML, "one");
        String old = service.getId(poolId, assertion, REGION);

        service.unlinkIdentity(old, assertion, List.of(SAML), REGION);

        assertEquals(List.of("DISABLED"), service.describeIdentity(old, REGION).logins());
        assertNotEquals(old, service.getId(poolId, assertion, REGION));
    }

    @Test
    void anUnlinkAndAMergeFollowAUserPoolThePoolNamesAnotherWayNow() {
        String issuerName = "floci.test:4566/us-east-1_north";
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("renamed");
        spec.setAllowUnauthenticatedIdentities(false);
        spec.setDeveloperProviderName(DEVELOPER);
        spec.setCognitoIdentityProviders(new ArrayList<>(List.of(provider(issuerName, false))));
        String poolId = service.createIdentityPool(spec, REGION).getIdentityPoolId();
        String ivy = service.getId(poolId, Map.of(issuerName, idToken("us-east-1_north", "ivy")), REGION);
        signIn(poolId, ivy, "ivy");
        IdentityPool update = new IdentityPool();
        update.setIdentityPoolId(poolId);
        update.setIdentityPoolName("renamed");
        update.setAllowUnauthenticatedIdentities(false);
        update.setDeveloperProviderName(DEVELOPER);
        update.setCognitoIdentityProviders(new ArrayList<>(List.of(provider(NORTH, false))));
        service.updateIdentityPool(update, REGION);
        Map<String, String> jon = Map.of(NORTH, idToken("us-east-1_north", "jon"));
        String other = signIn(poolId, service.getId(poolId, jon, REGION), "jon");

        assertRefused("ResourceConflictException", "Cannot merge these identities.",
                () -> merge(poolId, "jon", "ivy"));
        // The login of the same user under the new name, which is what a caller has to present now.
        service.describeIdentityPool(poolId, REGION).getDeveloperIdentities().put(NORTH + ":ivy", ivy);
        service.unlinkIdentity(ivy, Map.of(NORTH, idToken("us-east-1_north", "ivy")), List.of(NORTH), REGION);

        assertEquals(List.of(DEVELOPER), service.describeIdentity(ivy, REGION).logins());
        assertEquals(Set.of(DEVELOPER + ":ivy", DEVELOPER + ":jon", NORTH + ":jon"),
                service.describeIdentityPool(poolId, REGION).getDeveloperIdentities().keySet());
        assertEquals(other, signIn(poolId, null, "jon"));
    }

    @Test
    void aDeveloperProviderNamedDisabledLeavesItsIdentitiesActive() {
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("named disabled");
        spec.setAllowUnauthenticatedIdentities(false);
        spec.setDeveloperProviderName("DISABLED");
        String poolId = service.createIdentityPool(spec, REGION).getIdentityPoolId();
        String identity = service.getOpenIdTokenForDeveloperIdentity(poolId, null, Map.of("DISABLED", "ivy"),
                Map.of(), null, REGION).identityId();

        assertEquals(List.of(identity), ids(service.listIdentities(poolId, 60, null, true, REGION)));
        assertEquals(identity, service.getOpenIdTokenForDeveloperIdentity(poolId, identity, Map.of("DISABLED", "jon"),
                Map.of(), null, REGION).identityId());
        service.unlinkDeveloperIdentity(identity, poolId, "DISABLED", "ivy", REGION);
        service.unlinkDeveloperIdentity(identity, poolId, "DISABLED", "jon", REGION);
        assertEquals(List.of(), ids(service.listIdentities(poolId, 60, null, true, REGION)));
    }

    @Test
    void anIdentityStoredBeforeOneCouldBeDisabledIsActive() {
        PooledIdentity stored = JacksonConfig.jsonMapper().readValue("""
                {"identityId": "%s", "identityPoolId": "p", "logins": ["%s"]}""".formatted(IDENTITY, DEVELOPER),
                PooledIdentity.class);
        assertEquals(false, stored.disabled());
    }

    private String merge(String poolId, String source, String destination) {
        return service.mergeDeveloperIdentities(poolId, DEVELOPER, source, destination, REGION);
    }

    private CognitoIdentityService.DeveloperUsers lookup(String poolId, String identityId, String user,
                                                         int maxResults, String nextToken) {
        return service.lookupDeveloperIdentity(poolId, identityId, user, maxResults, nextToken, REGION);
    }

    private String mixedPool() {
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("developer and user pool");
        spec.setAllowUnauthenticatedIdentities(true);
        spec.setDeveloperProviderName(DEVELOPER);
        spec.setCognitoIdentityProviders(new ArrayList<>(List.of(provider(NORTH, false))));
        return service.createIdentityPool(spec, REGION).getIdentityPoolId();
    }

    private String developerPool() {
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("developer");
        spec.setAllowUnauthenticatedIdentities(true);
        spec.setDeveloperProviderName(DEVELOPER);
        return service.createIdentityPool(spec, REGION).getIdentityPoolId();
    }

    private String signIn(String poolId, String identityId, String user) {
        return service.getOpenIdTokenForDeveloperIdentity(poolId, identityId, Map.of(DEVELOPER, user), Map.of(), null,
                REGION).identityId();
    }

    private static List<String> ids(CognitoIdentityService.IdentityPage page) {
        return page.identities().stream().map(PooledIdentity::identityId).toList();
    }

    @Test
    void getIdRefusesAPoolIdOutsideItsPatternOrMoreThanTenLogins() {
        assertRefused("ValidationException", "1 validation error detected: Value 'not-a-valid-pool-id!!' at "
                        + "'identityPoolId' failed to satisfy constraint: Member must satisfy regular expression "
                        + "pattern: [\\w-]+:[0-9a-f-]+",
                () -> service.getId("not-a-valid-pool-id!!", null, REGION));
        assertRefused("ValidationException", "1 validation error detected: Value null at 'identityPoolId' failed to "
                + "satisfy constraint: Member must not be null", () -> service.getId(null, null, REGION));
        Map<String, String> eleven = new LinkedHashMap<>();
        for (int i = 0; i < 11; i++) {
            eleven.put("provider" + i + ".example.com", "token");
        }
        String poolId = pool(true).getIdentityPoolId();
        assertRefused("ValidationException", "1 validation error detected: Value at 'logins' failed to satisfy "
                + "constraint: Member must have length less than or equal to 10",
                () -> service.getId(poolId, eleven, REGION));
    }

    @Test
    void getIdRefusesALoginOfTheDeveloperProviderAlone() {
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("developer");
        spec.setAllowUnauthenticatedIdentities(true);
        spec.setDeveloperProviderName("login.example.com");
        String poolId = service.createIdentityPool(spec, REGION).getIdentityPoolId();

        assertRefused("InvalidParameterException", "Please provide a valid public provider",
                () -> service.getId(poolId, Map.of("login.example.com", "member-1"), REGION));
    }

    @Test
    void getIdRefusesAnEmptyOrOversizedProviderNameOrLoginToken() {
        String poolId = pool(true).getIdentityPoolId();

        assertRefused("ValidationException", "1 validation error detected: Value at 'logins' failed to satisfy "
                        + "constraint: Map keys must satisfy constraint: [Member must have length less than or equal to "
                        + "128, Member must have length greater than or equal to 1]",
                () -> service.getId(poolId, Map.of("", "token"), REGION));
        assertRefused("ValidationException", "1 validation error detected: Value at 'logins' failed to satisfy "
                        + "constraint: Map value must satisfy constraint: [Member must have length less than or equal "
                        + "to 50000, Member must have length greater than or equal to 1]",
                () -> service.getId(poolId, Map.of("graph.facebook.com", "x".repeat(50_001)), REGION));
    }

    @Test
    void getIdRefusesALoginOfTheDeveloperProviderBesideAPublicOneAndLinksNothing() {
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("developer and user pool");
        spec.setDeveloperProviderName(DEVELOPER);
        spec.setCognitoIdentityProviders(new ArrayList<>(List.of(provider(NORTH, false))));
        String poolId = service.createIdentityPool(spec, REGION).getIdentityPoolId();
        String ivy = idToken("us-east-1_north", "ivy");

        assertRefused("InvalidParameterException", "Please provide a valid public provider",
                () -> service.getId(poolId, Map.of(DEVELOPER, "member-1", NORTH, ivy), REGION));

        assertEquals(Map.of(), service.describeIdentityPool(poolId, REGION).getDeveloperIdentities());
        String member = service.getOpenIdTokenForDeveloperIdentity(poolId, null, Map.of(DEVELOPER, "member-1"),
                Map.of(), null, REGION).identityId();
        assertNotEquals(member, service.getId(poolId, Map.of(NORTH, ivy), REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-a-jwt-token", "forged.not-a-real.user-pool-id-token", "unsigned", "unsigned-alg"})
    void getIdRefusesAUserPoolLoginThatIsNoSignedIdentityToken(String kind) {
        String poolId = pool(true, provider(NORTH, false)).getIdentityPoolId();
        String claims = Base64Url.encode("{\"iss\":\"" + FLOCI + "/us-east-1_north\",\"sub\":\"ivy\"}");
        String token = switch (kind) {
            case "unsigned" -> Base64Url.encode("{\"alg\":\"RS256\"}") + "." + claims + ".";
            case "unsigned-alg" -> Base64Url.encode("{\"alg\":\"none\"}") + "." + claims + ".c2ln";
            default -> kind;
        };

        assertRefused("NotAuthorizedException", "Invalid login token. Not a valid OpenId Connect identity token.",
                () -> service.getId(poolId, Map.of(NORTH, token), REGION));
    }

    @Test
    void getIdRefusesATokenIssuedByAnotherProviderBeforeAnythingElse() {
        String poolId = pool(true, provider(NORTH, false)).getIdentityPoolId();
        String unsignedFromSouth = Base64Url.encode("{\"alg\":\"none\"}") + "."
                + Base64Url.encode("{\"iss\":\"" + FLOCI + "/us-east-1_south\",\"sub\":\"kim\"}") + ".";

        assertRefused("NotAuthorizedException", "Invalid login token. Issuer doesn't match providerName",
                () -> service.getId(poolId, Map.of(NORTH, idToken("us-east-1_south", "kim")), REGION));
        assertRefused("NotAuthorizedException", "Invalid login token. Issuer doesn't match providerName",
                () -> service.getId(poolId, Map.of(NORTH, unsignedFromSouth), REGION));
        assertRefused("NotAuthorizedException", "Invalid login token. Issuer doesn't match providerName",
                () -> service.getId(poolId, Map.of("cognito-idp.us-east-1.amazonaws.com/us-east-1_unknown",
                        idToken("us-east-1_north", "ivy")), REGION));
    }

    // AWS checks these whatever ServerSideTokenCheck says, so the pool here asks the user pool nothing.
    @Test
    void getIdRefusesAUserPoolLoginItDidNotSignWithNoAudienceOrExpired() {
        String poolId = pool(false, provider(NORTH, false)).getIdentityPoolId();
        String issuer = FLOCI + "/us-east-1_north";
        String forged = idToken("us-east-1_north", "ivy").replace(SIGNATURE, "Zm9yZ2Vk");
        String access = token("{\"iss\":\"" + issuer + "\",\"sub\":\"ivy\",\"client_id\":\"app-client\","
                + "\"token_use\":\"access\"}");
        String expired = token("{\"iss\":\"" + issuer + "\",\"sub\":\"ivy\",\"aud\":\"app-client\","
                + "\"token_use\":\"id\",\"exp\":1000000000}");
        String live = token("{\"iss\":\"" + issuer + "\",\"sub\":\"ivy\",\"aud\":\"app-client\","
                + "\"token_use\":\"id\",\"exp\":" + (Instant.now().getEpochSecond() + 3600) + "}");

        assertRefused("NotAuthorizedException", "Invalid login token. Token signature invalid.",
                () -> service.getId(poolId, Map.of(NORTH, forged), REGION));
        assertRefused("NotAuthorizedException", "Invalid login token. Missing a required claim: aud",
                () -> service.getId(poolId, Map.of(NORTH, access), REGION));
        assertExpired(1_000_000_000L, () -> service.getId(poolId, Map.of(NORTH, expired), REGION));
        assertTrue(service.getId(poolId, Map.of(NORTH, live), REGION).matches(IDENTITY_ID));
        verify(userPools, never()).identityTokenIsInactive(anyString(), anyString());
    }

    @Test
    void getIdRefusesAnExpiredOpenIdConnectLoginAndTakesALiveOneWithoutItsProvidersKeys() {
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("oidc");
        spec.setOpenIdConnectProviderArns(List.of("arn:aws:iam::" + ACCOUNT + ":oidc-provider/oidc.example.com"));
        String poolId = service.createIdentityPool(spec, REGION).getIdentityPoolId();
        String header = Base64Url.encode("{\"alg\":\"RS256\"}");
        String expired = header + "." + Base64Url.encode("{\"iss\":\"https://oidc.example.com\",\"sub\":\"ivy\","
                + "\"aud\":\"web\",\"exp\":1000000000}") + ".c2ln";
        String live = header + "." + Base64Url.encode("{\"iss\":\"https://oidc.example.com\",\"sub\":\"ivy\","
                + "\"aud\":\"web\",\"exp\":" + (Instant.now().getEpochSecond() + 3600) + "}") + ".c2ln";

        assertExpired(1_000_000_000L, () -> service.getId(poolId, Map.of("oidc.example.com", expired), REGION));
        assertTrue(service.getId(poolId, Map.of("oidc.example.com", live), REGION).matches(IDENTITY_ID));
    }

    @Test
    void withIamEnforcedAnOpenIdConnectLoginStandsForItsUserOnlyOnceItsProviderIsVerified() {
        String arn = "arn:aws:iam::" + ACCOUNT + ":oidc-provider/oidc.example.com";
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("oidc");
        spec.setOpenIdConnectProviderArns(List.of(arn));
        String poolId = service.createIdentityPool(spec, REGION).getIdentityPoolId();
        String token = publicToken("https://oidc.example.com");
        Map<String, String> login = Map.of("oidc.example.com", token);
        String identityId = service.getId(poolId, login, REGION);
        when(federatedLogins.checked()).thenReturn(true);

        when(federatedLogins.withRegisteredProvider(arn, token)).thenReturn(Standing.UNVERIFIED);
        assertRefusedLogin("Invalid login token. Token signature invalid.", poolId, identityId, login);
        when(federatedLogins.withRegisteredProvider(arn, token)).thenReturn(Standing.WRONG_AUDIENCE);
        assertRefusedLogin("Invalid login token. Incorrect token audience.", poolId, identityId, login);

        when(federatedLogins.withRegisteredProvider(arn, token)).thenReturn(Standing.TRUSTED);
        assertEquals(identityId, service.getId(poolId, login, REGION));
        assertEquals(identityId, service.getOpenIdToken(identityId, login, REGION).identityId());
    }

    @Test
    void aLoginCheckedBeforeThePoolChangedItsProviderIsRefused() {
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("social");
        spec.setSupportedLoginProviders(Map.of("accounts.google.com", "app"));
        String poolId = service.createIdentityPool(spec, REGION).getIdentityPoolId();
        String token = publicToken("https://accounts.google.com");
        when(federatedLogins.checked()).thenReturn(true);
        when(federatedLogins.withPublicProvider("accounts.google.com", "app", token)).thenAnswer(call -> {
            IdentityPool changed = new IdentityPool();
            changed.setIdentityPoolId(poolId);
            changed.setIdentityPoolName("social");
            changed.setSupportedLoginProviders(Map.of("accounts.google.com", "other-app"));
            service.updateIdentityPool(changed, REGION);
            return Standing.TRUSTED;
        });

        assertRefused("NotAuthorizedException", "Invalid login token. Incorrect token audience.",
                () -> service.getId(poolId, Map.of("accounts.google.com", token), REGION));
    }

    @Test
    void withIamEnforcedASocialLoginIsVerifiedOrGetsNoToken() {
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("social");
        spec.setSupportedLoginProviders(Map.of("accounts.google.com", "app", "graph.facebook.com", "app"));
        String poolId = service.createIdentityPool(spec, REGION).getIdentityPoolId();
        String token = publicToken("https://accounts.google.com");
        Map<String, String> google = Map.of("accounts.google.com", token);
        String identityId = service.getId(poolId, google, REGION);
        when(federatedLogins.checked()).thenReturn(true);

        when(federatedLogins.withPublicProvider("accounts.google.com", "app", token)).thenReturn(Standing.UNVERIFIED);
        assertRefusedLogin("Invalid login token. Token signature invalid.", poolId, identityId, google);
        when(federatedLogins.withPublicProvider("accounts.google.com", "app", token)).thenReturn(Standing.TRUSTED);
        assertEquals(identityId, service.getOpenIdToken(identityId, google, REGION).identityId());

        // An access token names no user, so it only ever stands for itself, and nobody vouches for it.
        Map<String, String> facebook = Map.of("graph.facebook.com", "bogus");
        String other = service.getId(poolId, facebook, REGION);
        assertRefused("NotAuthorizedException", "Invalid login token. Not a valid OpenId Connect identity token.",
                () -> service.getOpenIdToken(other, facebook, REGION));
    }

    @Test
    void withIamEnforcedALoginNamingNoUserHasAnIdentityOfItsOwn() {
        String poolId = checkedSocialPool("accounts.google.com");
        Map<String, String> verified = verifiedLogin("accounts.google.com", "ivy");
        Map<String, String> plain = Map.of("accounts.google.com", "ivy");

        String first = service.getId(poolId, plain, REGION);
        String ivy = service.getId(poolId, verified, REGION);
        assertNotEquals(first, ivy);
        assertEquals(first, service.getId(poolId, plain, REGION));
        assertEquals(first, service.getId(poolId, Map.of("accounts.google.com", "ivy",
                NORTH, idToken("us-east-1_north", "kim")), REGION));
        assertRefused("NotAuthorizedException", LOGINS_DONT_MATCH,
                () -> service.unlinkIdentity(ivy, plain, List.of("accounts.google.com"), REGION));
        assertEquals(ivy, service.getId(poolId, verified, REGION));
    }

    @ParameterizedTest
    @CsvSource({
            "accounts.google.com, :ivy, accounts.google.com",
            "accounts.google.com:, ivy, accounts.google.com",
            "accounts.google.com, 8443::ivy, accounts.google.com:8443"
    })
    void withIamEnforcedNoColonMakesALoginNamingNoUserReadAsAUsers(String userProvider, String subject,
                                                                   String plainProvider) {
        String poolId = checkedSocialPool(userProvider, plainProvider);
        Map<String, String> verified = verifiedLogin(userProvider, subject);
        Map<String, String> plain = Map.of(plainProvider, "ivy");

        String user = service.getId(poolId, verified, REGION);
        String other = service.getId(poolId, plain, REGION);

        assertNotEquals(user, other);
        assertEquals(other, service.getId(poolId, plain, REGION));
        assertRefused("NotAuthorizedException", LOGINS_DONT_MATCH,
                () -> service.unlinkIdentity(user, plain, List.of(userProvider), REGION));
        assertEquals(user, service.getId(poolId, verified, REGION));
    }

    @Test
    void withIamEnforcedALoginNamingNoUserTakesItsProvidersPlaceUntilItIsUnlinked() {
        String poolId = checkedSocialPool("accounts.google.com");
        Map<String, String> kim = Map.of(NORTH, idToken("us-east-1_north", "kim"));
        Map<String, String> plain = Map.of("accounts.google.com", "opaque");
        Map<String, String> withUser = new LinkedHashMap<>(kim);
        withUser.putAll(verifiedLogin("accounts.google.com", "ivy"));
        String identityId = service.getId(poolId, plain, REGION);
        Map<String, String> withPlain = new LinkedHashMap<>(kim);
        withPlain.putAll(plain);
        assertEquals(identityId, service.getId(poolId, withPlain, REGION));

        assertRefused("ResourceConflictException", "Cannot link these logins.",
                () -> service.getId(poolId, withUser, REGION));
        service.unlinkIdentity(identityId, kim, List.of("accounts.google.com"), REGION);

        assertEquals(identityId, service.getId(poolId, withUser, REGION));
        assertNotEquals(identityId, service.getId(poolId, plain, REGION));
    }

    // A pool of NORTH and these public providers, with IAM enforced.
    private String checkedSocialPool(String... publicProviders) {
        Map<String, String> clientIds = new LinkedHashMap<>();
        for (String publicProvider : publicProviders) {
            clientIds.put(publicProvider, "app");
        }
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("social");
        spec.setSupportedLoginProviders(clientIds);
        spec.setCognitoIdentityProviders(List.of(provider(NORTH, false)));
        when(federatedLogins.checked()).thenReturn(true);
        return service.createIdentityPool(spec, REGION).getIdentityPoolId();
    }

    private Map<String, String> verifiedLogin(String publicProvider, String subject) {
        String token = publicToken("https://" + publicProvider, subject);
        when(federatedLogins.withPublicProvider(publicProvider, "app", token)).thenReturn(Standing.TRUSTED);
        return Map.of(publicProvider, token);
    }

    private void assertRefusedLogin(String message, String poolId, String identityId, Map<String, String> login) {
        assertRefused("NotAuthorizedException", message, () -> service.getId(poolId, login, REGION));
        assertRefused("NotAuthorizedException", message, () -> service.getOpenIdToken(identityId, login, REGION));
        assertRefused("NotAuthorizedException", message, () -> service.unlinkIdentity(identityId, login,
                List.copyOf(login.keySet()), REGION));
    }

    private static String publicToken(String issuer) {
        return publicToken(issuer, "ivy");
    }

    private static String publicToken(String issuer, String subject) {
        return Base64Url.encode("{\"alg\":\"RS256\"}") + "." + Base64Url.encode("{\"iss\":\"" + issuer
                + "\",\"sub\":\"" + subject + "\",\"aud\":\"app\",\"exp\":"
                + (Instant.now().getEpochSecond() + 3600) + "}") + ".c2ln";
    }

    @Test
    void getIdRefusesALoginOfAProviderThePoolIsNotConfiguredWith() {
        IdentityPool bare = pool(true);
        String configured = pool(true, provider(NORTH, false)).getIdentityPoolId();

        assertRefused("NotAuthorizedException",
                "Identity pool - " + bare.getIdentityPoolId() + " does not have identity providers configured.",
                () -> service.getId(bare.getIdentityPoolId(), Map.of("graph.facebook.com", "bogus"), REGION));
        assertRefused("NotAuthorizedException", "Token is not from a supported provider of this identity pool.",
                () -> service.getId(configured, Map.of(SOUTH, idToken("us-east-1_south", "kim")), REGION));
        assertRefused("NotAuthorizedException", "Token is not from a supported provider of this identity pool.",
                () -> service.getId(configured, Map.of("graph.facebook.com", "bogus"), REGION));
        String otherApp = token("{\"iss\":\"" + FLOCI + "/us-east-1_north\",\"sub\":\"ivy\","
                + "\"aud\":\"other-client\",\"token_use\":\"id\"}");
        assertRefused("NotAuthorizedException", "Token is not from a supported provider of this identity pool.",
                () -> service.getId(configured, Map.of(NORTH, otherApp), REGION));
    }

    @Test
    void getIdReadsAUserPoolProviderNameUnderTheDnsSuffixOfItsRegionsPartition() {
        String china = "cognito-idp.cn-north-1.amazonaws.com.cn/cn-north-1_north";
        String poolId = pool(false, provider(china, false)).getIdentityPoolId();
        String ivy = idToken("cn-north-1_north", "ivy");

        assertTrue(service.getId(poolId, Map.of(china, ivy), REGION).matches(IDENTITY_ID));
        assertRefused("NotAuthorizedException", "Invalid login token. Issuer doesn't match providerName",
                () -> service.getId(poolId, Map.of(china, idToken("us-east-1_north", "ivy")), REGION));
        assertRefused("NotAuthorizedException", "Token is not from a supported provider of this identity pool.",
                () -> service.getId(poolId, Map.of("cognito-idp.cn-north-1.amazonaws.com/cn-north-1_north", ivy),
                        REGION));
    }

    @Test
    void getIdResolvesEachLoginToOneIdentityAndLinksTheLoginsPresentedWithIt() {
        String poolId = pool(false, provider(NORTH, false), provider(SOUTH, false)).getIdentityPoolId();
        String ivy = idToken("us-east-1_north", "ivy");

        String identity = service.getId(poolId, Map.of(NORTH, ivy), REGION);
        String linked = service.getId(poolId, Map.of(NORTH, idToken("us-east-1_north", "ivy"),
                SOUTH, idToken("us-east-1_south", "kim")), REGION);

        assertTrue(identity.matches(IDENTITY_ID), identity);
        assertEquals(identity, linked, "a login nobody holds joins the identity of the login presented with it");
        assertEquals(identity, service.getId(poolId, Map.of(SOUTH, idToken("us-east-1_south", "kim")), REGION));
        assertEquals(identity, service.getId(poolId, Map.of("floci.test:4566/us-east-1_north", ivy), REGION),
                "the pool's own issuer names the user pool as well");
        assertNotEquals(identity, service.getId(poolId, Map.of(NORTH, idToken("us-east-1_north", "jon")), REGION));
    }

    @Test
    void getIdRefusesToMergeTwoIdentitiesOrLinkASecondUserOfAHeldProvider() {
        String poolId = pool(false, provider(NORTH, false), provider(SOUTH, false)).getIdentityPoolId();
        String ivy = service.getId(poolId, Map.of(NORTH, idToken("us-east-1_north", "ivy")), REGION);
        String jon = service.getId(poolId, Map.of(NORTH, idToken("us-east-1_north", "jon"),
                SOUTH, idToken("us-east-1_south", "kim")), REGION);
        int linked = service.describeIdentityPool(poolId, REGION).getDeveloperIdentities().size();

        assertRefused("ResourceConflictException", "Cannot merge these identities.",
                () -> service.getId(poolId, Map.of(NORTH, idToken("us-east-1_north", "ivy"),
                        SOUTH, idToken("us-east-1_south", "kim")), REGION));
        assertRefused("ResourceConflictException", "Cannot link these logins.",
                () -> service.getId(poolId, Map.of(SOUTH, idToken("us-east-1_south", "kim"),
                        NORTH, idToken("us-east-1_north", "amy")), REGION));

        assertEquals(linked, service.describeIdentityPool(poolId, REGION).getDeveloperIdentities().size(),
                "a refused call links nothing");
        assertEquals(jon, service.getId(poolId, Map.of(SOUTH, idToken("us-east-1_south", "kim")), REGION));
        assertNotEquals(ivy, jon);
    }

    @Test
    void getIdTakesAUserPoolUnderBothItsNamesAsOneProvider() {
        String poolId = pool(false, provider(NORTH, false)).getIdentityPoolId();
        String issuerName = "floci.test:4566/us-east-1_north";

        assertRefused("ResourceConflictException", "Cannot link these logins.",
                () -> service.getId(poolId, Map.of(NORTH, idToken("us-east-1_north", "ivy"),
                        issuerName, idToken("us-east-1_north", "jon")), REGION));
        assertEquals(Map.of(), service.describeIdentityPool(poolId, REGION).getDeveloperIdentities());

        String ivy = service.getId(poolId, Map.of(NORTH, idToken("us-east-1_north", "ivy"),
                issuerName, idToken("us-east-1_north", "ivy")), REGION);
        assertEquals(ivy, service.getId(poolId, Map.of(issuerName, idToken("us-east-1_north", "ivy")), REGION));
    }

    @Test
    void getIdAsksTheUserPoolAboutATokenOnlyForAProviderEntryWithTheServerSideCheck() {
        String checked = pool(false, provider(NORTH, true)).getIdentityPoolId();
        String unchecked = pool(false, provider(NORTH, false)).getIdentityPoolId();
        String ivy = idToken("us-east-1_north", "ivy");
        when(userPools.identityTokenIsInactive("us-east-1_north", ivy)).thenReturn(true);

        assertRefused("NotAuthorizedException", "Token is inactive",
                () -> service.getId(checked, Map.of(NORTH, ivy), REGION));
        assertTrue(service.getId(unchecked, Map.of(NORTH, ivy), REGION).matches(IDENTITY_ID));
        String jon = idToken("us-east-1_north", "jon");
        assertTrue(service.getId(checked, Map.of(NORTH, jon), REGION).matches(IDENTITY_ID));
        verify(userPools).identityTokenIsInactive("us-east-1_north", jon);
        verify(userPools, never()).identityTokenIsInactive("us-east-1_south", ivy);
    }

    @Test
    void getIdAsksTheUserPoolThroughTheProviderEntryOfTheTokensAppClient() {
        CognitoIdentityProvider checkedClient = provider(NORTH, true);
        checkedClient.setClientId("checked-client");
        String poolId = pool(false, provider(NORTH, false), checkedClient).getIdentityPoolId();
        String checked = token("{\"iss\":\"" + FLOCI + "/us-east-1_north\",\"sub\":\"ivy\","
                + "\"aud\":\"checked-client\",\"token_use\":\"id\"}");
        String unchecked = idToken("us-east-1_north", "ivy");
        when(userPools.identityTokenIsInactive(anyString(), anyString())).thenReturn(true);

        assertRefused("NotAuthorizedException", "Token is inactive",
                () -> service.getId(poolId, Map.of(NORTH, checked), REGION));
        assertTrue(service.getId(poolId, Map.of(NORTH, unchecked), REGION).matches(IDENTITY_ID));
        verify(userPools, never()).identityTokenIsInactive("us-east-1_north", unchecked);
    }

    private IdentityPool pool(boolean allowUnauthenticated, CognitoIdentityProvider... providers) {
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("get id");
        spec.setAllowUnauthenticatedIdentities(allowUnauthenticated);
        spec.setCognitoIdentityProviders(new ArrayList<>(List.of(providers)));
        return service.createIdentityPool(spec, REGION);
    }

    private static CognitoIdentityProvider provider(String name, boolean serverSideTokenCheck) {
        CognitoIdentityProvider provider = new CognitoIdentityProvider();
        provider.setProviderName(name);
        provider.setClientId("app-client");
        provider.setServerSideTokenCheck(serverSideTokenCheck);
        return provider;
    }

    // An ID token as a Floci user pool issues it to app-client, signed by that user pool.
    private static String idToken(String userPoolId, String subject) {
        return token("{\"iss\":\"" + FLOCI + "/" + userPoolId + "\",\"sub\":\"" + subject
                + "\",\"aud\":\"app-client\",\"token_use\":\"id\"}");
    }

    // A token with these claims, signed by the user pool its iss names.
    private static String token(String claims) {
        return Base64Url.encode("{\"alg\":\"RS256\",\"typ\":\"JWT\"}") + "." + Base64Url.encode(claims) + "."
                + SIGNATURE;
    }

    // Refused as expired at exp, the time of the refusal first, as AWS writes it.
    private static void assertExpired(long exp, Executable call) {
        long before = Instant.now().getEpochSecond();
        AwsException refused = assertThrows(AwsException.class, call);
        long after = Instant.now().getEpochSecond();
        Matcher message = Pattern.compile("Invalid login token\\. Token expired: (\\d+) >= " + exp)
                .matcher(refused.getMessage());
        assertTrue(message.matches(), refused.getMessage());
        long now = Long.parseLong(message.group(1));
        assertTrue(before <= now && now <= after, refused.getMessage());
        assertEquals("NotAuthorizedException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    /**
     * IAM's tag lookup reads the tags of the identity pool whose ARN it is given, as tag calls leave them, a tag call
     * giving the pool a new map rather than changing the one a reader holds, and those of a pool stored before storage
     * was account-aware, in place, without migrating it; nothing for an ARN of another account or Region, or of no
     * pool.
     */
    @Test
    void storedTagsAreTheTagsOfTheIdentityPoolTheArnNamesAndTaggingPutsANewMap() {
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("tagged");
        spec.setIdentityPoolTags(new LinkedHashMap<>(Map.of("env", "dev")));
        String arn = service.createIdentityPool(spec, REGION).getArn();
        Map<String, String> held = service.listTagsForResource(arn, REGION);
        service.tagResource(arn, Map.of("team", "data"), REGION);
        service.untagResource(arn, List.of("env"), REGION);

        String legacyId = REGION + ":0b6b2c1e-1f6e-4d7a-9a51-3c1f7f0e2d4a";
        String legacyArn = "arn:aws:cognito-identity:" + REGION + ":" + ACCOUNT + ":identitypool/" + legacyId;
        IdentityPool legacy = new IdentityPool();
        legacy.setIdentityPoolId(legacyId);
        legacy.setIdentityPoolName("legacy");
        legacy.setArn(legacyArn);
        legacy.setIdentityPoolTags(Map.of("tier", "web"));
        raw.put(REGION + "::" + legacyId, legacy);

        assertEquals(Map.of("env", "dev"), held);
        assertEquals(Map.of("team", "data"), service.storedTags(arn));
        assertEquals(Map.of("tier", "web"), service.storedTags(legacyArn));
        assertTrue(raw.get(REGION + "::" + legacyId).isPresent());
        assertEquals(Map.of(), service.storedTags(arn.replace(":" + ACCOUNT + ":", ":111122223333:")));
        assertEquals(Map.of(), service.storedTags(arn.replace(":" + REGION + ":" + ACCOUNT, ":eu-west-1:" + ACCOUNT)));
        assertEquals(Map.of(), service.storedTags(arn + "0"));
        assertEquals(Map.of(), service.storedTags("arn:aws:cognito-idp:" + REGION + ":" + ACCOUNT + ":userpool/x"));
    }

    @Test
    void aGuestGetsATenMinuteTokenOfItsOwnAndAMemberNeedsOneOfItsLogins() {
        String poolId = pool(true, provider(NORTH, false)).getIdentityPoolId();
        String guest = service.getId(poolId, null, REGION);
        String member = service.getId(poolId, Map.of(NORTH, idToken("us-east-1_north", "ana")), REGION);

        JsonNode claims = claims(service.getOpenIdToken(guest, null, REGION), guest);
        assertEquals(poolId, JsonNodes.asText(claims.path("aud")));
        assertEquals("[\"unauthenticated\"]", claims.path("amr").toString());
        assertEquals(600, claims.path("exp").longValue() - claims.path("iat").longValue());

        assertRefused("NotAuthorizedException", "Access to Identity '" + member + "' is forbidden.",
                () -> service.getOpenIdToken(member, Map.of(), REGION));
        assertRefused("NotAuthorizedException", LOGINS_DONT_MATCH, () -> service.getOpenIdToken(member,
                Map.of(NORTH, idToken("us-east-1_north", "ben")), REGION));
        JsonNode signedIn = claims(service.getOpenIdToken(member,
                Map.of(NORTH, idToken("us-east-1_north", "ana")), REGION), member);
        assertEquals("[\"authenticated\",\"" + NORTH + "\",\"" + NORTH + ":CognitoSignIn:ana\"]",
                signedIn.path("amr").toString());
    }

    @Test
    void theClassicFlowNeedsAPoolThatDoesNotTurnItOffOrMapRoles() {
        IdentityPool pool = pool(true);
        String guest = service.getId(pool.getIdentityPoolId(), null, REGION);
        pool.setAllowClassicFlow(false);
        assertRefused("InvalidParameterException", "Basic (classic) flow is not enabled, please use enhanced flow.",
                () -> service.getOpenIdToken(guest, null, REGION));

        pool.setAllowClassicFlow(true);
        pool.setRoleMappings(JacksonConfig.jsonMapper().readTree("{\"" + NORTH + ":app\": {\"Type\": \"Token\"}}"));
        assertRefused("InvalidParameterException",
                "Basic (classic) flow is not supported with RoleMappings, please use enhanced flow.",
                () -> service.getOpenIdToken(guest, null, REGION));

        pool.setRoleMappings(JacksonConfig.jsonMapper().readTree("{}"));
        claims(service.getOpenIdToken(guest, null, REGION), guest);
    }

    @Test
    void getOpenIdTokenRefusesLoginsThatProveNothingAndLinksNone() {
        IdentityPool pool = pool(true, provider(NORTH, false));
        pool.setDeveloperProviderName(DEVELOPER);
        String guest = service.getId(pool.getIdentityPoolId(), null, REGION);
        String issued = service.getOpenIdToken(guest, null, REGION).token();

        assertRefused("NotAuthorizedException", "Invalid login token. Can't pass in a Cognito token.",
                () -> service.getOpenIdToken(guest, Map.of("cognito-identity.amazonaws.com", issued), REGION));
        assertRefused("InvalidParameterException", "Please provide a valid public provider",
                () -> service.getOpenIdToken(guest, Map.of(DEVELOPER, "member"), REGION));
        assertRefused("NotAuthorizedException", LOGINS_DONT_MATCH,
                () -> service.getOpenIdToken(guest, Map.of("graph.facebook.com", "forged"), REGION));
        assertRefused("NotAuthorizedException", "Invalid login token. Issuer doesn't match providerName",
                () -> service.getOpenIdToken(guest, Map.of(NORTH, idToken("us-east-1_south", "ana")), REGION));
        assertEquals(List.of(), service.describeIdentity(guest, REGION).logins());
    }

    @Test
    void aGuestWithALoginAnotherIdentityHoldsIsTakenOverByIt() {
        String poolId = pool(true, provider(NORTH, false)).getIdentityPoolId();
        Map<String, String> ana = Map.of(NORTH, idToken("us-east-1_north", "ana"));
        String owner = service.getId(poolId, ana, REGION);
        String guest = service.getId(poolId, null, REGION);

        claims(service.getOpenIdToken(guest, ana, REGION), owner);

        assertEquals(List.of(NORTH), service.describeIdentity(owner, REGION).logins());
        assertEquals(List.of("DISABLED", REGION), service.describeIdentity(guest, REGION).logins());
        assertRefused("NotAuthorizedException", "Access to Identity '" + guest + "' is forbidden.",
                () -> service.getOpenIdToken(guest, null, REGION));

        String other = service.getId(poolId, null, REGION);
        claims(service.getOpenIdToken(other, Map.of(NORTH, idToken("us-east-1_north", "ben")), REGION), other);
        assertEquals(List.of(NORTH), service.describeIdentity(other, REGION).logins(), "a new login makes it a member");
    }

    @Test
    void aMemberLinksNewLoginsAndTakesOverTheIdentityOfAnother() {
        IdentityPool pool = pool(false, provider(NORTH, false), provider(SOUTH, false));
        pool.setDeveloperProviderName(DEVELOPER);
        String poolId = pool.getIdentityPoolId();
        String ana = idToken("us-east-1_north", "ana");
        String cai = idToken("us-east-1_south", "cai");
        String keeper = service.getOpenIdTokenForDeveloperIdentity(poolId, null,
                Map.of(DEVELOPER, "keeper", NORTH, ana), null, null, REGION).identityId();
        String absorbed = service.getOpenIdTokenForDeveloperIdentity(poolId, null,
                Map.of(DEVELOPER, "absorbed", SOUTH, cai), null, null, REGION).identityId();

        claims(service.getOpenIdToken(keeper, Map.of(NORTH, ana, SOUTH, cai), REGION), keeper);

        assertEquals(List.of("absorbed", "keeper"), lookup(poolId, keeper, null, 10, null).developerUserIdentifiers());
        assertEquals(List.of("DISABLED", REGION), service.describeIdentity(absorbed, REGION).logins());
        assertEquals(keeper, service.getId(poolId, Map.of(SOUTH, cai), REGION));

        assertRefused("ResourceConflictException", "Cannot link these logins.", () -> service.getOpenIdToken(keeper,
                Map.of(NORTH, ana, SOUTH, idToken("us-east-1_south", "dee")), REGION));
        String ben = idToken("us-east-1_north", "ben");
        String rival = service.getId(poolId, Map.of(NORTH, ben), REGION);
        assertRefused("ResourceConflictException", "Cannot merge these identities.",
                () -> service.getOpenIdToken(keeper, Map.of(SOUTH, cai, NORTH, ben), REGION));
        assertEquals(rival, service.getId(poolId, Map.of(NORTH, ben), REGION));
    }

    @Test
    void aGuestAndAMemberGetASessionOfTheirPoolsRoleEvenWithTheClassicFlowOff() {
        IdentityPool pool = rolePool(null);
        pool.setAllowClassicFlow(false);
        String guest = service.getId(pool.getIdentityPoolId(), null, REGION);
        Map<String, String> ana = Map.of(NORTH, idToken("us-east-1_north", "ana"));
        String member = service.getId(pool.getIdentityPoolId(), ana, REGION);

        assertEquals(new CognitoIdentityService.IdentityCredentials(guest, SESSION),
                service.getCredentialsForIdentity(guest, null, null, REGION));
        assertEquals("[\"unauthenticated\"]", opened(GUEST_ROLE, true).path("amr").toString());
        assertEquals(member, service.getCredentialsForIdentity(member, ana, null, REGION).identityId());
        assertEquals(member, JsonNodes.asText(opened(MEMBER_ROLE, false).path("sub")));

        assertRefused("NotAuthorizedException", "Access to Identity '" + member + "' is forbidden.",
                () -> service.getCredentialsForIdentity(member, null, null, REGION));
        assertRefused("ResourceNotFoundException", "Identity '" + IDENTITY + "' not found.",
                () -> service.getCredentialsForIdentity(IDENTITY, null, null, REGION));
    }

    @Test
    void aPoolWhoseRoleIsMissingOfAnotherAccountOrRefusedIsMisconfigured() {
        IdentityPool pool = rolePool(null);
        String guest = service.getId(pool.getIdentityPoolId(), null, REGION);
        when(sessions.open(eq(GUEST_ROLE), anyString(), eq(true))).thenReturn(Optional.empty());
        assertMisconfigured(guest);

        pool.setRoles(Map.of("unauthenticated", "arn:aws:iam::111111111111:role/guest"));
        assertMisconfigured(guest);
        verify(sessions, never()).open(eq("arn:aws:iam::111111111111:role/guest"), anyString(), anyBoolean());

        pool.setRoles(Map.of());
        assertMisconfigured(guest);
    }

    @Test
    void anIdentityPresentsTheTokenItsPoolIssuedItAndNoOther() {
        IdentityPool pool = rolePool(null);
        pool.setDeveloperProviderName(DEVELOPER);
        String poolId = pool.getIdentityPoolId();
        CognitoIdentityService.OpenIdToken user = service.getOpenIdTokenForDeveloperIdentity(poolId, null,
                Map.of(DEVELOPER, "user"), null, null, REGION);
        String guest = service.getId(poolId, null, REGION);
        String guestToken = service.getOpenIdToken(guest, null, REGION).token();

        service.getCredentialsForIdentity(user.identityId(), Map.of(OWN_ISSUER, user.token()), null, REGION);
        verify(sessions).open(MEMBER_ROLE, user.token(), false);
        service.getCredentialsForIdentity(guest, Map.of(OWN_ISSUER, guestToken), null, REGION);
        verify(sessions).open(GUEST_ROLE, guestToken, true);

        String notOwn = "Invalid login token. Not a Cognito token.";
        assertRefused("NotAuthorizedException", notOwn, () -> service.getCredentialsForIdentity(guest,
                Map.of(OWN_ISSUER, user.token()), null, REGION));
        assertRefused("NotAuthorizedException", notOwn, () -> service.getCredentialsForIdentity(guest,
                Map.of(OWN_ISSUER, "garbage"), null, REGION));
        assertRefused("NotAuthorizedException", notOwn, () -> service.getCredentialsForIdentity(user.identityId(),
                Map.of(OWN_ISSUER, user.token()), ADMIN_ROLE, REGION));
        assertRefused("NotAuthorizedException", "Invalid login token. Can't pass in a Cognito token.",
                () -> service.getCredentialsForIdentity(user.identityId(),
                        Map.of("https://" + OWN_ISSUER, user.token()), null, REGION));

        pool.setAllowUnauthenticatedIdentities(false);
        assertRefused("NotAuthorizedException", "Unauthenticated access is not supported for this identity pool.",
                () -> service.getCredentialsForIdentity(guest, Map.of(OWN_ISSUER, guestToken), null, REGION));
    }

    @Test
    void aTokenMappingGivesThePreferredRoleOrOneTheTokenLists() {
        IdentityPool pool = rolePool("""
                {"Type":"Token","AmbiguousRoleResolution":"Deny"}""");
        String listed = roleToken("\"cognito:roles\":[\"" + ADMIN_ROLE + "\",\"" + GUEST_ROLE
                + "\"],\"cognito:preferred_role\":\"" + ADMIN_ROLE + "\"");
        assertRole(ADMIN_ROLE, pool, listed, null);
        assertRole(GUEST_ROLE, pool, listed, GUEST_ROLE);
        assertRefused("NotAuthorizedException", "CustomRoleARN: " + MEMBER_ROLE
                + " is not present in the token in the cognito:roles claim", () -> vend(pool, listed, MEMBER_ROLE));

        String unlisted = roleToken("\"email\":\"ana@example.com\"");
        assertRefused("NotAuthorizedException", "The ambiguous role mapping rules for: " + NORTH
                + " denied this request.", () -> vend(pool, unlisted, null));
        mapRoles(pool, """
                {"Type":"Token","AmbiguousRoleResolution":"AuthenticatedRole"}""");
        assertRole(MEMBER_ROLE, pool, unlisted, null);
    }

    @Test
    void rulesAreReadInOrderAndTheFirstThatMatchesGivesTheRole() {
        IdentityPool pool = rolePool(rules(rule("custom:team", "NotEqual", "ops", GUEST_ROLE),
                rule("email", "Contains", "@corp.", ADMIN_ROLE), rule("email", "StartsWith", "ana", GUEST_ROLE)));

        assertRole(ADMIN_ROLE, pool, roleToken("\"email\":\"ana@corp.example\""), null);
        assertRole(GUEST_ROLE, pool, roleToken("\"email\":\"ana@example.com\""), null);
        assertRole(GUEST_ROLE, pool, roleToken("\"custom:team\":\"dev\""), null);
        assertRole(MEMBER_ROLE, pool, roleToken("\"custom:team\":\"ops\""), null);
    }

    @Test
    void aCustomRoleNeedsALoginWithARoleMapping() {
        IdentityPool pool = rolePool(null);
        String guest = service.getId(pool.getIdentityPoolId(), null, REGION);
        String message = "Only SAML providers and providers with RoleMappings support custom role ARN.";
        assertRefused("InvalidParameterException", message,
                () -> service.getCredentialsForIdentity(guest, null, ADMIN_ROLE, REGION));
        assertRefused("InvalidParameterException", message,
                () -> vend(pool, idToken("us-east-1_north", "ana"), ADMIN_ROLE));
    }

    @Test
    void aSamlUserGetsTheRoleItsAssertionGivesOrTheOneItAsksForOfSeveral() {
        String poolId = samlPool().getIdentityPoolId();
        assertedBy("one", List.of(ADMIN_ROLE));
        String identityId = service.getId(poolId, Map.of(SAML, "one"), REGION);
        assertSamlRole(ADMIN_ROLE, identityId, "one", null);

        assertedBy("several", List.of(ADMIN_ROLE, GUEST_ROLE));
        assertSamlRole(GUEST_ROLE, identityId, "several", GUEST_ROLE);
        assertSamlRole(MEMBER_ROLE, identityId, "several", null);
        assertRefused("NotAuthorizedException",
                "CustomRoleARN: " + MEMBER_ROLE + " is not present in the SAML assertion",
                () -> service.getCredentialsForIdentity(identityId, Map.of(SAML, "several"), MEMBER_ROLE, REGION));

        String invalid = "Invalid login token. Not a valid SAML assertion.";
        assertRefused("NotAuthorizedException", invalid,
                () -> service.getId(poolId, Map.of(SAML, "bogus"), REGION));
        assertRefused("NotAuthorizedException", invalid,
                () -> service.getCredentialsForIdentity(identityId, Map.of(SAML, "bogus"), null, REGION));
    }

    @Test
    void theAttributesOfASamlAssertionAreReadByRulesAndAttributeMaps() {
        String poolId = samlPool().getIdentityPoolId();
        when(federatedLogins.checked()).thenReturn(true);
        assertedBy("one", List.of(ADMIN_ROLE));
        JsonNode mappings = JacksonConfig.jsonMapper().readTree(
                "{\"" + SAML + "\":" + rules(rule("team", "Equals", "dev", GUEST_ROLE)) + "}");
        service.setIdentityPoolRoles(poolId, Map.of("authenticated", MEMBER_ROLE), mappings, REGION);
        service.setPrincipalTagAttributeMap(poolId, SAML, false, Map.of("squad", "team"), REGION);

        String identityId = service.getId(poolId, Map.of(SAML, "one"), REGION);
        assertSamlRole(GUEST_ROLE, identityId, "one", null);
        assertEquals("{\"squad\":[\"dev\"]}", tags(opened(GUEST_ROLE, false)));
    }

    private IdentityPool samlPool() {
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("saml");
        spec.setAllowUnauthenticatedIdentities(false);
        spec.setSamlProviderArns(List.of(SAML));
        IdentityPool pool = service.createIdentityPool(spec, REGION);
        pool.setRoles(Map.of("authenticated", MEMBER_ROLE));
        when(sessions.open(anyString(), anyString(), anyBoolean())).thenReturn(Optional.of(SESSION));
        return pool;
    }

    /** Has {@code assertion} be a valid one of the user ana that gives {@code roles}. */
    private void assertedBy(String assertion, List<String> roles) {
        when(federatedLogins.samlLogin(SAML, assertion)).thenReturn(Optional.of(new SamlLogin(
                JacksonConfig.jsonMapper().readTree("{\"team\":[\"dev\"],\"sub\":\"ana\"}"), roles)));
    }

    private void assertSamlRole(String role, String identityId, String assertion, String customRoleArn) {
        clearInvocations(sessions);
        service.getCredentialsForIdentity(identityId, Map.of(SAML, assertion), customRoleArn, REGION);
        verify(sessions).open(eq(role), anyString(), eq(false));
    }

    @Test
    void theClaimsAnAttributeMapNamesBecomeTheSessionsTags() {
        IdentityPool pool = rolePool(null);
        String poolId = pool.getIdentityPoolId();
        assertRefused("ResourceNotFoundException", "No Principal Tags configured for Provider " + NORTH,
                () -> service.getPrincipalTagAttributeMap(poolId, NORTH, REGION));

        service.setPrincipalTagAttributeMap(poolId, NORTH, false, Map.of("team", "custom:team", "none", "absent"),
                REGION);
        vend(pool, roleToken("\"custom:team\":\"dev\""), null);
        assertEquals("{\"team\":[\"dev\"]}", tags(opened(MEMBER_ROLE, false)));

        service.setPrincipalTagAttributeMap(poolId, NORTH, true, Map.of("team", "custom:team"), REGION);
        assertEquals(Map.of("client", "aud", "username", "sub"),
                service.getPrincipalTagAttributeMap(poolId, NORTH, REGION).getPrincipalTags());
        vend(pool, roleToken("\"custom:team\":\"dev\""), null);
        assertEquals("{\"client\":[\"app-client\"],\"username\":[\"ana\"]}", tags(opened(MEMBER_ROLE, false)));
    }

    @Test
    void aRoleMappingNeedsItsAmbiguousRoleResolution() {
        String poolId = pool(true).getIdentityPoolId();
        JsonNode mappings = JacksonConfig.jsonMapper().readTree("{\"" + NORTH + ":app-client\":{\"Type\":\"Token\"}}");
        assertRefused("InvalidParameterException", "AmbiguousRoleResolution must be specified for Token",
                () -> service.setIdentityPoolRoles(poolId, Map.of("authenticated", MEMBER_ROLE), mappings, REGION));
    }

    @Test
    void theCredentialsOfAnIdentityCallNoSignedOperation() {
        when(sessions.providerOf("ASIAIDENTITY")).thenReturn(Optional.of(OWN_ISSUER));
        when(sessions.providerOf("ASIAGOOGLE")).thenReturn(Optional.of("accounts.google.com"));

        assertRefused("AccessDeniedException", "These credentials are not valid for accessing this resource",
                () -> service.refuseIdentityCredentials("ASIAIDENTITY"));
        assertDoesNotThrow(() -> service.refuseIdentityCredentials("ASIAGOOGLE"));
        assertDoesNotThrow(() -> service.refuseIdentityCredentials("AKIAUSER"));
        assertDoesNotThrow(() -> service.refuseIdentityCredentials(null));
    }

    // A pool with both roles, whose logins of NORTH have this role mapping unless it is null.
    private IdentityPool rolePool(String mapping) {
        when(sessions.open(anyString(), anyString(), anyBoolean())).thenReturn(Optional.of(SESSION));
        IdentityPool pool = pool(true, provider(NORTH, false));
        pool.setRoles(Map.of("unauthenticated", GUEST_ROLE, "authenticated", MEMBER_ROLE));
        if (mapping != null) {
            mapRoles(pool, mapping);
        }
        return pool;
    }

    private static void mapRoles(IdentityPool pool, String mapping) {
        pool.setRoleMappings(JacksonConfig.jsonMapper().readTree("{\"" + NORTH + ":app-client\":" + mapping + "}"));
    }

    private static String rules(String... rules) {
        return "{\"Type\":\"Rules\",\"AmbiguousRoleResolution\":\"AuthenticatedRole\",\"RulesConfiguration\":"
                + "{\"Rules\":[" + String.join(",", rules) + "]}}";
    }

    private static String rule(String claim, String matchType, String value, String role) {
        return "{\"Claim\":\"" + claim + "\",\"MatchType\":\"" + matchType + "\",\"Value\":\"" + value
                + "\",\"RoleARN\":\"" + role + "\"}";
    }

    private static String roleToken(String claims) {
        return token("{\"iss\":\"" + FLOCI + "/us-east-1_north\",\"sub\":\"ana\",\"aud\":\"app-client\","
                + "\"token_use\":\"id\"," + claims + "}");
    }

    private CognitoIdentityService.IdentityCredentials vend(IdentityPool pool, String token, String customRole) {
        Map<String, String> login = Map.of(NORTH, token);
        String member = service.getId(pool.getIdentityPoolId(), login, REGION);
        return service.getCredentialsForIdentity(member, login, customRole, REGION);
    }

    private void assertRole(String role, IdentityPool pool, String token, String customRole) {
        clearInvocations(sessions);
        vend(pool, token, customRole);
        verify(sessions).open(eq(role), anyString(), eq(false));
    }

    // The claims of the token the last session of this role was opened with.
    private JsonNode opened(String role, boolean guest) {
        ArgumentCaptor<String> token = ArgumentCaptor.forClass(String.class);
        verify(sessions, atLeastOnce()).open(eq(role), token.capture(), eq(guest));
        return JacksonConfig.jsonMapper().readTree(Base64Url.decode(token.getValue().split("\\.")[1]));
    }

    private static String tags(JsonNode claims) {
        return claims.path("https://aws.amazon.com/tags").path("principal_tags").toString();
    }

    private void assertMisconfigured(String identityId) {
        assertRefused("InvalidIdentityPoolConfigurationException",
                "Invalid identity pool configuration. Check assigned IAM roles for this pool.",
                () -> service.getCredentialsForIdentity(identityId, null, null, REGION));
    }

    private static JsonNode claims(CognitoIdentityService.OpenIdToken result, String identityId) {
        JsonNode claims = JacksonConfig.jsonMapper().readTree(Base64Url.decode(result.token().split("\\.")[1]));
        assertEquals(identityId, result.identityId());
        assertEquals(identityId, JsonNodes.asText(claims.path("sub")));
        return claims;
    }

    @Test
    void getOpenIdTokenForDeveloperIdentity_mintsSignedJwtAndReusesIdentityId() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        IdentityPool spec = new IdentityPool();
        spec.setIdentityPoolName("fed-pool");
        spec.setDeveloperProviderName("login.example.com");
        IdentityPool pool = service.createIdentityPool(spec, REGION);

        CognitoIdentityService.OpenIdToken first = service.getOpenIdTokenForDeveloperIdentity(
                pool.getIdentityPoolId(), null, Map.of("login.example.com", "workload-1"),
                Map.of("env", "test"), null, REGION);
        CognitoIdentityService.OpenIdToken second = service.getOpenIdTokenForDeveloperIdentity(
                pool.getIdentityPoolId(), null, Map.of("login.example.com", "workload-1"),
                Map.of(), 3600L, REGION);

        assertEquals(first.identityId(), second.identityId());
        assertTrue(first.identityId().startsWith(REGION + ":"));

        String[] parts = second.token().split("\\.");
        assertEquals(3, parts.length);

        JsonNode header = mapper.readTree(Base64Url.decode(parts[0]));
        assertEquals("RS512", header.get("alg").asString());
        assertEquals("JWT", header.get("typ").asString());
        assertEquals(pool.getIdentityPoolId() + ":1", header.get("kid").asString());

        JsonNode payload = mapper.readTree(Base64Url.decode(parts[1]));
        assertEquals("https://cognito-identity.amazonaws.com", payload.get("iss").asString());
        assertEquals(pool.getIdentityPoolId(), payload.get("aud").asString());
        assertEquals(first.identityId(), payload.get("sub").asString());
        assertEquals(3600L, payload.get("exp").longValue() - payload.get("iat").longValue());
        assertEquals(List.of("authenticated", "login.example.com",
                "login.example.com:" + pool.getIdentityPoolId() + ":workload-1"),
                List.of(payload.get("amr").get(0).asString(),
                        payload.get("amr").get(1).asString(),
                        payload.get("amr").get(2).asString()));
        JsonNode firstPayload = mapper.readTree(Base64Url.decode(first.token().split("\\.")[1]));
        assertEquals("test",
                firstPayload.path("https://aws.amazon.com/tags").path("principal_tags").path("env").get(0).asString());

        IdentityPool stored = service.describeIdentityPool(pool.getIdentityPoolId(), REGION);
        byte[] pubBytes = Base64.getDecoder().decode(stored.getSigningPublicKey());
        PublicKey publicKey = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(pubBytes));
        Signature verifier = Signature.getInstance("SHA512withRSA");
        verifier.initVerify(publicKey);
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8));
        assertTrue(verifier.verify(Base64.getUrlDecoder().decode(parts[2])));
    }

    @Test
    void getOpenIdTokenForDeveloperIdentity_usesRegionSpecificIssuerRules() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        IdentityPool cnSpec = new IdentityPool();
        cnSpec.setIdentityPoolName("cn-pool");
        cnSpec.setDeveloperProviderName("login.example.com");
        IdentityPool cnPool = service.createIdentityPool(cnSpec, "cn-north-1");

        CognitoIdentityService.OpenIdToken cnResult = service.getOpenIdTokenForDeveloperIdentity(
                cnPool.getIdentityPoolId(), null, Map.of("login.example.com", "workload-1"),
                Map.of(), 900L, "cn-north-1");
        JsonNode cnPayload = mapper.readTree(Base64Url.decode(cnResult.token().split("\\.")[1]));
        assertEquals("https://cognito-identity.cn-north-1.amazonaws.com.cn", cnPayload.get("iss").asString());

        IdentityPool euSouthSpec = new IdentityPool();
        euSouthSpec.setIdentityPoolName("eu-south-pool");
        euSouthSpec.setDeveloperProviderName("login.example.com");
        IdentityPool euSouthPool = service.createIdentityPool(euSouthSpec, "eu-south-1");

        CognitoIdentityService.OpenIdToken euSouthResult = service.getOpenIdTokenForDeveloperIdentity(
                euSouthPool.getIdentityPoolId(), null, Map.of("login.example.com", "workload-1"),
                Map.of(), 900L, "eu-south-1");
        JsonNode euSouthPayload = mapper.readTree(Base64Url.decode(euSouthResult.token().split("\\.")[1]));
        assertEquals("https://cognito-identity.eu-south-1.amazonaws.com", euSouthPayload.get("iss").asString());
    }

    @Test
    void getOpenIdTokenForDeveloperIdentity_validatesInputs() {
        IdentityPool withoutDev = new IdentityPool();
        withoutDev.setIdentityPoolName("no-dev-provider");
        IdentityPool poolWithoutDev = service.createIdentityPool(withoutDev, REGION);

        IdentityPool withDev = new IdentityPool();
        withDev.setIdentityPoolName("with-dev-provider");
        withDev.setDeveloperProviderName("login.example.com");
        IdentityPool poolWithDev = service.createIdentityPool(withDev, REGION);

        AwsException missingPool = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        "us-east-1:00000000-0000-0000-0000-000000000000", null,
                        Map.of("login.example.com", "workload-1"), Map.of(), null, REGION));
        assertEquals("ResourceNotFoundException", missingPool.getErrorCode());

        AwsException emptyLogins = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), null, Map.of(), Map.of(), null, REGION));
        assertEquals("InvalidParameterException", emptyLogins.getErrorCode());

        AwsException noDevProvider = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithoutDev.getIdentityPoolId(), null,
                        Map.of("login.example.com", "workload-1"), Map.of(), null, REGION));
        assertEquals("InvalidParameterException", noDevProvider.getErrorCode());

        AwsException wrongProvider = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), null,
                        Map.of("other.example.com", "workload-1"), Map.of(), null, REGION));
        assertEquals("InvalidParameterException", wrongProvider.getErrorCode());

        AwsException badDurationLow = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), null,
                        Map.of("login.example.com", "workload-1"), Map.of(), 0L, REGION));
        assertEquals("InvalidParameterException", badDurationLow.getErrorCode());

        AwsException badDurationHigh = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), null,
                        Map.of("login.example.com", "workload-1"), Map.of(), 86401L, REGION));
        assertEquals("InvalidParameterException", badDurationHigh.getErrorCode());

        Map<String, String> tooManyLogins = new LinkedHashMap<>();
        tooManyLogins.put("login.example.com", "workload-1");
        for (int i = 0; i < 10; i++) {
            tooManyLogins.put("provider-" + i, "token-" + i);
        }
        AwsException loginsOverflow = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), null, tooManyLogins, Map.of(), null, REGION));
        assertEquals("InvalidParameterException", loginsOverflow.getErrorCode());

        Map<String, String> tooManyTags = new LinkedHashMap<>();
        for (int i = 0; i < 51; i++) {
            tooManyTags.put("k" + i, "v" + i);
        }
        AwsException tagsOverflow = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), null,
                        Map.of("login.example.com", "workload-1"), tooManyTags, null, REGION));
        assertEquals("InvalidParameterException", tagsOverflow.getErrorCode());

        CognitoIdentityService.OpenIdToken registered = service.getOpenIdTokenForDeveloperIdentity(
                poolWithDev.getIdentityPoolId(), null,
                Map.of("login.example.com", "registered-user"), Map.of(), null, REGION);
        CognitoIdentityService.OpenIdToken otherIdentity = service.getOpenIdTokenForDeveloperIdentity(
                poolWithDev.getIdentityPoolId(), null,
                Map.of("login.example.com", "other-user"), Map.of(), null, REGION);

        AwsException unknownIdentityId = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), "us-east-1:aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
                        Map.of("login.example.com", "new-user"), Map.of(), null, REGION));
        assertEquals("ResourceNotFoundException", unknownIdentityId.getErrorCode());

        AwsException emptyIdentityId = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), "   ",
                        Map.of("login.example.com", "new-user"), Map.of(), null, REGION));
        assertEquals("InvalidParameterException", emptyIdentityId.getErrorCode());

        AwsException conflictingId = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), otherIdentity.identityId(),
                        Map.of("login.example.com", "registered-user"), Map.of(), null, REGION));
        assertEquals("DeveloperUserAlreadyRegisteredException", conflictingId.getErrorCode());

        CognitoIdentityService.OpenIdToken linkedNewUser = service.getOpenIdTokenForDeveloperIdentity(
                poolWithDev.getIdentityPoolId(), registered.identityId(),
                Map.of("login.example.com", "second-alias"), Map.of(), null, REGION);
        assertEquals(registered.identityId(), linkedNewUser.identityId());

        CognitoIdentityService.OpenIdToken sameExplicit = service.getOpenIdTokenForDeveloperIdentity(
                poolWithDev.getIdentityPoolId(), registered.identityId(),
                Map.of("login.example.com", "registered-user"), Map.of(), null, REGION);
        assertEquals(registered.identityId(), sameExplicit.identityId());

        AwsException unconfiguredAdditionalProvider = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), null,
                        Map.of("login.example.com", "registered-user", "graph.facebook.com", "fb-token"),
                        Map.of(), null, REGION));
        assertEquals("InvalidParameterException", unconfiguredAdditionalProvider.getErrorCode());

        AwsException longTagKey = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), null,
                        Map.of("login.example.com", "registered-user"),
                        Map.of("k".repeat(129), "v"), null, REGION));
        assertEquals("InvalidParameterException", longTagKey.getErrorCode());

        AwsException longTagValue = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithDev.getIdentityPoolId(), null,
                        Map.of("login.example.com", "registered-user"),
                        Map.of("k", "v".repeat(257)), null, REGION));
        assertEquals("InvalidParameterException", longTagValue.getErrorCode());

        IdentityPool withOidc = new IdentityPool();
        withOidc.setIdentityPoolName("with-oidc-provider");
        withOidc.setDeveloperProviderName("login.example.com");
        withOidc.setOpenIdConnectProviderArns(
                List.of("not-an-arn", "arn:aws:iam::" + ACCOUNT + ":oidc-provider/oidc.example.com"));
        IdentityPool poolWithOidc = service.createIdentityPool(withOidc, REGION);

        CognitoIdentityService.OpenIdToken linkedOidc = service.getOpenIdTokenForDeveloperIdentity(
                poolWithOidc.getIdentityPoolId(), null,
                Map.of("login.example.com", "user-a", "oidc.example.com", "oidc-token-1"),
                Map.of(), null, REGION);
        assertTrue(linkedOidc.identityId().startsWith(REGION + ":"));

        AwsException oidcConflict = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithOidc.getIdentityPoolId(), null,
                        Map.of("login.example.com", "user-b", "oidc.example.com", "oidc-token-1"),
                        Map.of(), null, REGION));
        assertEquals("ResourceConflictException", oidcConflict.getErrorCode());
        assertEquals(400, oidcConflict.getHttpStatus());

        // Refreshed JWTs for the same OIDC subject reuse the subject-keyed link instead of
        // storing per-token entries, and conflict when another developer user presents a fresh JWT.
        String jwtHeader = Base64Url.encode("{\"alg\":\"RS256\",\"typ\":\"JWT\"}");
        String jwt1 = jwtHeader + "." + Base64Url.encode("{\"sub\":\"oidc-sub-42\",\"iat\":1000,\"jti\":\"t1\"}") + ".sig1";
        String jwt2 = jwtHeader + "." + Base64Url.encode("{\"sub\":\"oidc-sub-42\",\"iat\":2000,\"jti\":\"t2\"}") + ".sig2";
        String jwt3 = jwtHeader + "." + Base64Url.encode("{\"sub\":\"oidc-sub-42\",\"iat\":3000,\"jti\":\"t3\"}") + ".sig3";

        CognitoIdentityService.OpenIdToken jwtFirst = service.getOpenIdTokenForDeveloperIdentity(
                poolWithOidc.getIdentityPoolId(), null,
                Map.of("login.example.com", "jwt-user-a", "oidc.example.com", jwt1),
                Map.of(), null, REGION);
        int entriesAfterFirstJwt = service.describeIdentityPool(poolWithOidc.getIdentityPoolId(), REGION)
                .getDeveloperIdentities().size();

        CognitoIdentityService.OpenIdToken jwtRefreshed = service.getOpenIdTokenForDeveloperIdentity(
                poolWithOidc.getIdentityPoolId(), null,
                Map.of("login.example.com", "jwt-user-a", "oidc.example.com", jwt2),
                Map.of(), null, REGION);
        assertEquals(jwtFirst.identityId(), jwtRefreshed.identityId());
        IdentityPool reloadedPool = service.describeIdentityPool(poolWithOidc.getIdentityPoolId(), REGION);
        assertEquals(entriesAfterFirstJwt, reloadedPool.getDeveloperIdentities().size());
        assertEquals(jwtFirst.identityId(), reloadedPool.getDeveloperIdentities().get("oidc.example.com:oidc-sub-42"));

        AwsException refreshedJwtConflict = assertThrows(AwsException.class, () ->
                service.getOpenIdTokenForDeveloperIdentity(
                        poolWithOidc.getIdentityPoolId(), null,
                        Map.of("login.example.com", "jwt-user-b", "oidc.example.com", jwt3),
                        Map.of(), null, REGION));
        assertEquals("ResourceConflictException", refreshedJwtConflict.getErrorCode());
        assertEquals(400, refreshedJwtConflict.getHttpStatus());

        // A 3-part JWT payload without a `sub` claim falls back to the raw token instead of throwing NPE.
        String jwtWithoutSub = jwtHeader + "." + Base64Url.encode("{}") + ".sig4";
        CognitoIdentityService.OpenIdToken noSubResult = service.getOpenIdTokenForDeveloperIdentity(
                poolWithOidc.getIdentityPoolId(), null,
                Map.of("login.example.com", "jwt-user-c", "oidc.example.com", jwtWithoutSub),
                Map.of(), null, REGION);
        assertEquals(noSubResult.identityId(),
                service.describeIdentityPool(poolWithOidc.getIdentityPoolId(), REGION)
                        .getDeveloperIdentities().get("oidc.example.com:" + jwtWithoutSub));
    }
}
