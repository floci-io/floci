package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.CompactJws;
import io.floci.aws.core.common.FederatedLogins;
import io.floci.aws.core.common.FederatedLogins.SamlLogin;
import io.floci.aws.core.common.FederatedLogins.Standing;
import io.floci.aws.core.common.IdentityPoolSessions;
import io.floci.aws.core.common.IdentityPoolTokenKeys;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.WebIdentityToken;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognitoidentity.model.CognitoIdentityProvider;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import io.floci.aws.services.cognitoidentity.model.PooledIdentity;
import io.floci.aws.services.cognitoidentity.model.PrincipalTagAttributeMap;
import io.floci.aws.services.cognitoidentity.model.RetiredKey;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Amazon Cognito Identity (federated identity pools) management plane.
 *
 * <p>Pool ids follow the AWS format {@code <region>:<uuid>} and pool ARNs the documented
 * {@code arn:aws:cognito-identity:<region>:<account>:identitypool/<poolId>} form, so a caller
 * that parses either gets the same structure it would from AWS.
 */
@ApplicationScoped
public class CognitoIdentityService implements StoredResourceArns, IdentityPoolTokenKeys {

    private static final Logger LOG = Logger.getLogger(CognitoIdentityService.class);

    private static final Pattern IDENTITY_POOL_NAME = Pattern.compile("[\\w\\s+=,.@-]+");
    private static final Pattern DEVELOPER_PROVIDER_NAME = Pattern.compile("[\\w._-]+");
    private static final Pattern IDENTITY_ID = Pattern.compile("[\\w-]+:[0-9a-f-]+");
    private static final Pattern IDENTITY_POOL_ID = IDENTITY_ID;
    private static final int MAX_IDENTITY_POOL_ID_LENGTH = 55;
    // A Logins key naming a user pool as AWS documents it: cognito-idp.<region>.<DNS suffix>/<user pool id>.
    private static final Pattern USER_POOL_PROVIDER =
            Pattern.compile("cognito-idp\\.([a-z0-9-]+)\\.([a-z0-9.-]+)/([^/]+)");
    /** The pool's kinds of role, which are also what an identity's token says of it in {@code amr}. */
    private static final String AUTHENTICATED = "authenticated";
    private static final String UNAUTHENTICATED = "unauthenticated";
    private static final Set<String> ROLE_TYPES = Set.of(AUTHENTICATED, UNAUTHENTICATED);
    private static final Set<String> ROLE_MAPPING_TYPES = Set.of("Token", "Rules");
    /**
     * Commercial AWS Regions where Cognito Identity OpenID tokens use the global issuer host
     * ({@code cognito-identity.amazonaws.com}) rather than a regional host.
     */
    private static final Set<String> GLOBAL_ISSUER_REGIONS = Set.of(
            "us-east-1", "us-east-2", "us-west-1", "us-west-2", // partition-literal: AWS Cognito global-issuer legacy region
            "ap-northeast-1", "ap-northeast-2", "ap-northeast-3", // partition-literal: AWS Cognito global-issuer legacy region
            "ap-south-1", "ap-southeast-1", "ap-southeast-2", // partition-literal: AWS Cognito global-issuer legacy region
            "ca-central-1", // partition-literal: AWS Cognito global-issuer legacy region
            "eu-central-1", "eu-north-1", "eu-west-1", "eu-west-2", "eu-west-3", // partition-literal: AWS Cognito global-issuer legacy region
            "sa-east-1"); // partition-literal: AWS Cognito global-issuer legacy region
    /** A Region of the issuer the IAM User Guide lists identity pools under. */
    private static final String LISTED_ISSUER_REGION =
            "us-east-1"; // partition-literal: AWS Cognito global-issuer legacy region
    private static final String ARN_RESOURCE_PREFIX = "identitypool/";
    private static final String AWS_TAGS_CLAIM = "https://aws.amazon.com/tags";
    private static final int MAX_LIST_RESULTS = 60;
    private static final String OIDC_PROVIDER_PREFIX = "oidc-provider/";
    private static final int MAX_LOGINS = 10;
    private static final int MAX_LINKED_LOGINS = 20;
    /** The claims {@code UseDefaults} maps to principal tags, by tag key. */
    private static final Map<String, String> DEFAULT_PRINCIPAL_TAGS = new TreeMap<>(
            Map.of("client", "aud", "username", "sub"));
    private static final String LOGINS_DONT_MATCH =
            "Logins don't match. Please include at least one valid login for this identity or identity pool.";
    /**
     * Starts the key of a login that names no user while logins are checked. No checked login's key starts with a
     * colon: its provider's name starts with the host that publishes the provider's keys, or is an ARN.
     */
    private static final String NAMES_NO_USER = ":";
    private static final int MAX_LOGIN_PROVIDER_LENGTH = 128;
    private static final int MAX_LOGIN_TOKEN_LENGTH = 50000;
    private static final List<String> LOGIN_PROVIDER_RULES =
            SmithyValidationErrors.constraintSet(1, MAX_LOGIN_PROVIDER_LENGTH, null, null);
    private static final List<String> LOGIN_TOKEN_RULES =
            SmithyValidationErrors.constraintSet(1, MAX_LOGIN_TOKEN_LENGTH, null, null);
    private static final int MAX_PRINCIPAL_TAGS = 50;
    private static final int MAX_PRINCIPAL_TAG_KEY_LENGTH = 128;
    private static final int MAX_PRINCIPAL_TAG_VALUE_LENGTH = 256;
    private static final long MIN_TOKEN_DURATION_SECONDS = 1L;
    private static final long MAX_TOKEN_DURATION_SECONDS = 86400L;
    private static final long DEFAULT_TOKEN_DURATION_SECONDS = 900L;
    private static final long PUBLIC_TOKEN_DURATION_SECONDS = 600L;

    /** The newest identity first, as AWS lists them, and those of one millisecond by their id. */
    private static final Comparator<PooledIdentity> NEWEST_FIRST =
            Comparator.comparing(PooledIdentity::creationDate).reversed().thenComparing(PooledIdentity::identityId);

    private final StorageBackend<String, IdentityPool> pools;
    private final StorageBackend<String, PooledIdentity> identities;
    private final StorageBackend<String, RetiredKey> retiredKeys;
    private final SignedMarkers identityMarkers = new SignedMarkers();
    private final Clock clock;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final CognitoService userPools;
    private final FederatedLogins federatedLogins;
    private final IdentityPoolSessions sessions;
    private final WebIdentityTokenVerifier tokenVerifier;

    @Inject
    public CognitoIdentityService(StorageFactory storageFactory, RegionResolver regionResolver,
                                  ObjectMapper objectMapper, CognitoService userPools, FederatedLogins federatedLogins,
                                  IdentityPoolSessions sessions, WebIdentityTokenVerifier tokenVerifier, Clock clock) {
        this.pools = storageFactory.create("cognitoidentity", "cognitoidentity-pools.json",
                new TypeReference<Map<String, IdentityPool>>() {});
        this.identities = storageFactory.create("cognitoidentity", "cognitoidentity-identities.json",
                new TypeReference<Map<String, PooledIdentity>>() {});
        this.retiredKeys = storageFactory.create("cognitoidentity", "cognitoidentity-retired-keys.json",
                new TypeReference<Map<String, RetiredKey>>() {});
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.userPools = userPools;
        this.federatedLogins = federatedLogins;
        this.sessions = sessions;
        this.tokenVerifier = tokenVerifier;
        this.clock = clock;
    }

    // ──────────────────────────── Identity pools ────────────────────────────

    public IdentityPool createIdentityPool(IdentityPool spec, String region) {
        validatePoolConfiguration(spec);

        String identityPoolId = region + ":" + UUID.randomUUID();
        spec.setIdentityPoolId(identityPoolId);
        spec.setArn(regionResolver.buildArn("cognito-identity", region, ARN_RESOURCE_PREFIX + identityPoolId));
        spec.setAccountId(regionResolver.getAccountId());
        spec.setCreatedAt(clock.instant());

        pools.put(storageKey(region, identityPoolId), spec);
        LOG.infov("Created Cognito identity pool: {0}", identityPoolId);
        return spec;
    }

    public IdentityPool describeIdentityPool(String identityPoolId, String region) {
        requireIdentityPoolId(identityPoolId);
        return pools.get(storageKey(region, identityPoolId))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "IdentityPool '" + identityPoolId + "' not found.", 400));
    }

    /**
     * {@code UpdateIdentityPool} takes the whole {@code IdentityPool} shape and replaces the
     * stored pool with it: a member the caller omits is reset to its default rather than
     * carried over. The roles, role mappings and principal-tag maps are set by their own
     * operations and are not part of the shape, so they survive the replace. The shape carries
     * the tags, so the replace runs one at a time with the tag calls, which never write back a
     * pool it replaced.
     */
    public synchronized IdentityPool updateIdentityPool(IdentityPool spec, String region) {
        IdentityPool existing = describeIdentityPool(spec.getIdentityPoolId(), region);
        validatePoolConfiguration(spec);
        keepLinkedIdentities(existing, region);

        spec.setArn(existing.getArn());
        spec.setAccountId(existing.getAccountId());
        spec.setCreatedAt(existing.getCreatedAt());
        spec.setRoles(existing.getRoles());
        spec.setRoleMappings(existing.getRoleMappings());
        spec.setPrincipalTagAttributeMaps(existing.getPrincipalTagAttributeMaps());
        spec.setDeveloperIdentities(existing.getDeveloperIdentities());
        spec.setSigningKeyId(existing.getSigningKeyId());
        spec.setSigningPublicKey(existing.getSigningPublicKey());
        spec.setSigningPrivateKey(existing.getSigningPrivateKey());

        pools.put(storageKey(region, spec.getIdentityPoolId()), spec);
        LOG.infov("Updated Cognito identity pool: {0}", spec.getIdentityPoolId());
        return spec;
    }

    public synchronized void deleteIdentityPool(String identityPoolId, String region) {
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        retireSigningKey(pool, region);
        pools.delete(storageKey(region, identityPoolId));
        storedIdentities(identityPoolId, region)
                .forEach(identity -> identities.delete(storageKey(region, identity.identityId())));
        LOG.infov("Deleted Cognito identity pool: {0}", identityPoolId);
    }

    /**
     * Returns one page of pools ordered by pool id. The pagination token is the index of the
     * first pool of the next page, which keeps the token stable for the common case of a pool
     * set that only grows.
     */
    public Page listIdentityPools(Integer maxResults, String nextToken, String region) {
        int limit = maxResults == null ? MAX_LIST_RESULTS : maxResults;
        if (limit < 1 || limit > MAX_LIST_RESULTS) {
            throw new AwsException("InvalidParameterException",
                    "MaxResults must be between 1 and " + MAX_LIST_RESULTS + ".", 400);
        }
        int offset = parseToken(nextToken);

        String regionPrefix = region + "::";
        List<IdentityPool> ordered = pools.scan(key -> key.startsWith(regionPrefix)).stream()
                .sorted(Comparator.comparing(IdentityPool::getIdentityPoolId))
                .toList();
        if (offset >= ordered.size()) {
            return new Page(List.of(), null);
        }
        int end = Math.min(offset + limit, ordered.size());
        return new Page(ordered.subList(offset, end), end < ordered.size() ? String.valueOf(end) : null);
    }

    // ──────────────────────────── Pool roles ────────────────────────────

    public synchronized IdentityPool setIdentityPoolRoles(String identityPoolId, Map<String, String> roles,
                                                          JsonNode roleMappings, String region) {
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        if (roles == null || roles.isEmpty()) {
            throw new AwsException("InvalidParameterException", "Roles is required.", 400);
        }
        for (Map.Entry<String, String> entry : roles.entrySet()) {
            if (!ROLE_TYPES.contains(entry.getKey())) {
                throw new AwsException("InvalidParameterException",
                        "Role key '" + entry.getKey() + "' must be one of authenticated, unauthenticated.", 400);
            }
            if (entry.getValue() == null || entry.getValue().isBlank()) {
                throw new AwsException("InvalidParameterException",
                        "Role ARN for '" + entry.getKey() + "' must not be empty.", 400);
            }
        }
        validateRoleMappings(roleMappings);

        pool.setRoles(new LinkedHashMap<>(roles));
        pool.setRoleMappings(roleMappings != null && roleMappings.isObject() ? roleMappings : null);
        pools.put(storageKey(region, identityPoolId), pool);
        return pool;
    }

    public IdentityPool getIdentityPoolRoles(String identityPoolId, String region) {
        return describeIdentityPool(identityPoolId, region);
    }

    // ──────────────────────── Principal tag attribute maps ────────────────────────

    public synchronized PrincipalTagAttributeMap setPrincipalTagAttributeMap(String identityPoolId,
                                                                             String identityProviderName,
                                                                             Boolean useDefaults,
                                                                             Map<String, String> principalTags,
                                                                             String region) {
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        if (identityProviderName == null || identityProviderName.isBlank()) {
            throw new AwsException("InvalidParameterException", "IdentityProviderName is required.", 400);
        }

        PrincipalTagAttributeMap attributeMap = new PrincipalTagAttributeMap();
        attributeMap.setIdentityProviderName(identityProviderName);
        attributeMap.setUseDefaults(useDefaults != null && useDefaults);
        // With the defaults on, AWS keeps them in place of the pairs a request sends beside them.
        attributeMap.setPrincipalTags(new LinkedHashMap<>(attributeMap.isUseDefaults() ? DEFAULT_PRINCIPAL_TAGS
                : Objects.requireNonNullElseGet(principalTags, Map::of)));

        pool.getPrincipalTagAttributeMaps().put(identityProviderName, attributeMap);
        pools.put(storageKey(region, identityPoolId), pool);
        return attributeMap;
    }

    public PrincipalTagAttributeMap getPrincipalTagAttributeMap(String identityPoolId, String identityProviderName,
                                                                String region) {
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        if (identityProviderName == null || identityProviderName.isBlank()) {
            throw new AwsException("InvalidParameterException", "IdentityProviderName is required.", 400);
        }
        PrincipalTagAttributeMap attributeMap = pool.getPrincipalTagAttributeMaps().get(identityProviderName);
        if (attributeMap != null) {
            return attributeMap;
        }
        throw new AwsException("ResourceNotFoundException",
                "No Principal Tags configured for Provider " + identityProviderName, 400);
    }

    // ──────────────────────────── Identities ────────────────────────────

    /**
     * {@code GetId}: the identity the logins resolve to, with each login not yet linked linked to it, or a new
     * identity holding them all. With no login, a new unauthenticated identity each call; Floci serves no read of
     * identities, so it keeps none of those.
     *
     * <p>Logins are refused before anything is linked, in AWS's order. A login of the developer provider is refused:
     * its users sign in through {@code GetOpenIdTokenForDeveloperIdentity}, which takes the developer's credentials,
     * and this call takes none. Then, entry by entry in provider-name order: a login whose provider issues OpenID
     * Connect identity tokens (a user pool, or one of the pool's OpenID Connect providers) must be one, issued by that
     * provider and not expired, and a user pool's must carry the user pool's signature and an {@code aud}; the pool
     * must be configured with the provider, and with the app client a user pool token names; and a user pool provider
     * entry with {@code ServerSideTokenCheck} on asks the user pool whether the token's user still signs in. AWS
     * checks a token "is valid and from the configured provider", "is not expired" and "matches the application
     * identifier created with that provider" whatever that setting (Developer Guide, "Identity pools authentication
     * flow"). A login of another provider is checked against the provider's keys and client ids only where IAM is
     * enforced ({@link FederatedLogins}).
     *
     * <p>The checks and the links read one configuration: they run under the lock {@code UpdateIdentityPool} takes,
     * so a provider an update removes links nothing once the update is done.
     */
    public String getId(String identityPoolId, Map<String, String> logins, String region) {
        List<String> violations = new ArrayList<>();
        if (identityPoolId == null) {
            violations.add(SmithyValidationErrors.notNull("identityPoolId"));
        } else {
            String length = SmithyValidationErrors.lengthOutOfRange("identityPoolId", identityPoolId, 1,
                    MAX_IDENTITY_POOL_ID_LENGTH);
            if (length != null) {
                violations.add(length);
            }
            if (!IDENTITY_POOL_ID.matcher(identityPoolId).matches()) {
                violations.add(SmithyValidationErrors.pattern("identityPoolId", identityPoolId,
                        IDENTITY_POOL_ID.pattern()));
            }
        }
        String loginCount = logins == null ? null : SmithyValidationErrors.sizeOutOfRange("logins", logins.size(), 0,
                MAX_LOGINS);
        if (loginCount != null) {
            violations.add(loginCount);
        }
        // A login token is sensitive in the model, so neither half of an entry is quoted back.
        if (logins != null && logins.keySet().stream().anyMatch(provider -> !lengthWithin(provider,
                MAX_LOGIN_PROVIDER_LENGTH))) {
            violations.add(SmithyValidationErrors.Violations.WITHOUT_VALUES.mapKeys("logins", null,
                    LOGIN_PROVIDER_RULES));
        }
        if (logins != null && logins.values().stream().anyMatch(token -> !lengthWithin(token,
                MAX_LOGIN_TOKEN_LENGTH))) {
            violations.add(SmithyValidationErrors.Violations.WITHOUT_VALUES.mapValues("logins", null,
                    LOGIN_TOKEN_RULES));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        Map<String, CheckedLogin> standings = standings(describeIdentityPool(identityPoolId, region), logins);
        return resolveIdentity(identityPoolId, logins, standings, region);
    }

    private static boolean lengthWithin(String value, int max) {
        return value != null && !value.isEmpty() && value.length() <= max;
    }

    private synchronized String resolveIdentity(String identityPoolId, Map<String, String> logins,
                                                Map<String, CheckedLogin> standings, String region) {
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        Map<String, String> presented = new TreeMap<>(logins == null ? Map.of() : logins);
        if (presented.isEmpty()) {
            if (!pool.isAllowUnauthenticatedIdentities()) {
                throw unauthenticatedAccessRefused();
            }
            return mintIdentity(identityPoolId, region);
        }
        String developerProviderName = pool.getDeveloperProviderName();
        if (developerProviderName != null && presented.containsKey(developerProviderName)) {
            throw noPublicProvider();
        }
        refuseLogins(pool, presented, standings);

        // The identity the logins resolve to, with the unlinked ones linked to it, or a new identity holding them all.
        Map<String, String> linked = pool.getDeveloperIdentities();
        Map<String, String> loginKeys = loginKeys(pool, presented);
        String identityId = null;
        for (String loginKey : loginKeys.values()) {
            String owner = linked.get(loginKey);
            if (owner != null && identityId != null && !owner.equals(identityId)) {
                throw cannotMerge();
            }
            identityId = owner != null ? owner : identityId;
        }
        if (identityId != null) {
            refuseMerge(pool, identityId, List.of(), loginKeys, region);
            // An identity holds one user of each provider, so a second user of a provider it holds is not linked.
            refuseSecondUsers(pool, loginKeys, identityId);
        } else {
            identityId = mintIdentity(identityPoolId, region);
        }
        if (link(pool, loginKeys, identityId, region)) {
            pools.put(storageKey(region, identityPoolId), pool);
        }
        return identityId;
    }

    /**
     * The storage key of each login, by the provider name it is linked under. A user pool keyed by its documented
     * name and by the issuer of a Floci token is one provider, so two such logins are one login when they name one
     * user, and a second user of a provider otherwise, which an identity does not hold.
     */
    private Map<String, String> loginKeys(IdentityPool pool, Map<String, String> logins) {
        Map<String, String> loginKeys = new LinkedHashMap<>();
        logins.forEach((provider, token) -> {
            String named = configuredProviderName(pool, provider);
            String loginKey = loginStorageKey(named, token, pool.getDeveloperProviderName());
            String other = loginKeys.putIfAbsent(named, loginKey);
            if (other != null && !other.equals(loginKey)) {
                throw cannotLink();
            }
        });
        return loginKeys;
    }

    /** The identities that hold the logins. A login none holds adds none. */
    private static Set<String> ownersOf(IdentityPool pool, Map<String, String> loginKeys) {
        return loginKeys.values().stream().map(pool.getDeveloperIdentities()::get).filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private static void refuseSecondUsers(IdentityPool pool, Map<String, String> loginKeys, String identityId) {
        for (Map.Entry<String, String> login : loginKeys.entrySet()) {
            String held = login.getKey() + ":";
            boolean holdsAnotherUser = pool.getDeveloperIdentities().entrySet().stream()
                    .anyMatch(entry -> entry.getValue().equals(identityId)
                            && withoutMark(entry.getKey()).startsWith(held)
                            && !entry.getKey().equals(login.getValue()));
            if (holdsAnotherUser) {
                throw cannotLink();
            }
        }
    }

    // Links each login to the identity, which that modifies; whether it changed what the pool holds.
    private boolean link(IdentityPool pool, Map<String, String> loginKeys, String identityId, String region) {
        Map<String, String> linked = pool.getDeveloperIdentities();
        if (loginKeys.values().stream().allMatch(loginKey -> identityId.equals(linked.get(loginKey)))) {
            return false;
        }
        PooledIdentity identity = findIdentity(identityId, region).orElseThrow();
        loginKeys.values().forEach(loginKey -> linked.put(loginKey, identityId));
        Set<String> logins = new LinkedHashSet<>(identity.logins());
        logins.addAll(loginKeys.keySet());
        identities.put(storageKey(region, identityId), identity.withLogins(List.copyOf(logins), now()));
        return true;
    }

    private String mintIdentity(String identityPoolId, String region) {
        String identityId = region + ":" + UUID.randomUUID();
        Instant now = now();
        identities.put(storageKey(region, identityId),
                new PooledIdentity(identityId, identityPoolId, now, now, List.of()));
        return identityId;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    // ──────────────────────────── Identities ────────────────────────────

    public synchronized PooledIdentity describeIdentity(String identityId, String region) {
        return findIdentity(identityId, region).orElseThrow(() -> new AwsException("ResourceNotFoundException",
                "Identity '" + identityId + "' not found.", 400));
    }

    /** One page of the pool's identities, the newest first, without the disabled ones when {@code hideDisabled}. */
    public synchronized IdentityPage listIdentities(String identityPoolId, int maxResults, String nextToken,
                                                    boolean hideDisabled, String region) {
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        String scope = storageKey(region, identityPoolId);
        PooledIdentity last = nextToken == null ? null : lastListed(scope, nextToken);
        Map<String, PooledIdentity> held = new HashMap<>();
        storedIdentities(identityPoolId, region).forEach(identity -> held.put(identity.identityId(), identity));
        linkedIdentities(pool, identityId -> !held.containsKey(identityId))
                .forEach(identity -> held.put(identity.identityId(), identity));
        List<PooledIdentity> remaining = held.values().stream()
                .filter(identity -> !hideDisabled || !identity.disabled())
                .filter(identity -> last == null || NEWEST_FIRST.compare(identity, last) > 0)
                .sorted(NEWEST_FIRST)
                .toList();
        Slice<PooledIdentity> page = slice(remaining, maxResults, scope,
                end -> end.creationDate().toEpochMilli() + "|" + end.identityId());
        return new IdentityPage(page.items(), page.nextToken());
    }

    /** The first {@code maxResults} of what is left to list, and the token of the rest, or null when that is all. */
    private <T> Slice<T> slice(List<T> remaining, int maxResults, String scope, Function<T, String> cursor) {
        if (remaining.size() <= maxResults) {
            return new Slice<>(remaining, null);
        }
        return new Slice<>(remaining.subList(0, maxResults),
                identityMarkers.issue(scope, cursor.apply(remaining.get(maxResults - 1))));
    }

    /** The position the page before ended on, which holds even once that identity is deleted. */
    private PooledIdentity lastListed(String scope, String nextToken) {
        String cursor = identityMarkers.cursorOf(scope, nextToken);
        if (cursor == null) {
            throw invalidNextToken(nextToken);
        }
        int separator = cursor.indexOf('|');
        Instant creationDate = Instant.ofEpochMilli(Long.parseLong(cursor.substring(0, separator)));
        return new PooledIdentity(cursor.substring(separator + 1), null, creationDate, creationDate, List.of());
    }

    /** Deletes the identities and their links to logins. An id no identity has is passed over, as on AWS. */
    public synchronized void deleteIdentities(List<String> identityIds, String region) {
        if (new HashSet<>(identityIds).size() < identityIds.size()) {
            throw new AwsException("InvalidParameterException", "List of identityIds contains duplicates.", 400);
        }
        for (String identityId : identityIds) {
            findIdentity(identityId, region).ifPresent(identity -> {
                String poolKey = storageKey(region, identity.identityPoolId());
                pools.get(poolKey)
                        .filter(pool -> pool.getDeveloperIdentities().values().removeIf(identityId::equals))
                        .ifPresent(pool -> pools.put(poolKey, pool));
                identities.delete(storageKey(region, identityId));
            });
        }
    }

    private static AwsException invalidNextToken(String nextToken) {
        return new AwsException("InvalidParameterException", "Invalid NextToken: " + nextToken, 400);
    }

    // ──────────────────────────── Links between logins and identities ────────────────────────────

    /**
     * The developer users of an identity, or the identity of a developer user, one of which the caller names. Given
     * both, they must belong together.
     */
    public synchronized DeveloperUsers lookupDeveloperIdentity(String identityPoolId, String identityId,
                                                               String developerUserIdentifier, int maxResults,
                                                               String nextToken, String region) {
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        PooledIdentity identity = identityId == null ? null : describeIdentity(identityId, region);
        if (identity != null && !identityPoolId.equals(identity.identityPoolId())) {
            throw noAccessToIdentity();
        }
        if (identityId == null && developerUserIdentifier == null) {
            throw new AwsException("InvalidParameterException",
                    "Please specify either an identity id or developer user identifier", 400);
        }
        String owner = identityId;
        List<String> users;
        if (developerUserIdentifier == null) {
            users = developerUsersOf(pool, identity);
        } else {
            owner = developerIdentity(pool, developerUserIdentifier);
            if (identityId != null && !identityId.equals(owner)) {
                throw new AwsException("ResourceConflictException",
                        "The provided user identifier and identity id do not match.", 400);
            }
            users = owner == null ? List.of() : List.of(developerUserIdentifier);
        }
        if (users.isEmpty()) {
            throw noAccessToIdentity();
        }
        String scope = storageKey(region, identityPoolId) + "/" + owner;
        String last = nextToken == null ? null : identityMarkers.cursorOf(scope, nextToken);
        if (nextToken != null && last == null) {
            throw invalidNextToken(nextToken);
        }
        List<String> remaining = users.stream()
                .filter(user -> last == null || user.compareTo(last) > 0)
                .sorted()
                .toList();
        Slice<String> page = slice(remaining, maxResults, scope, Function.identity());
        return new DeveloperUsers(owner, page.items(), page.nextToken());
    }

    /**
     * Moves every login of the destination user's identity to the source user's and disables the identity they leave.
     * AWS keeps the identity of the source, though its API reference reads the other way round.
     */
    public synchronized String mergeDeveloperIdentities(String identityPoolId, String developerProviderName,
                                                        String sourceUserIdentifier,
                                                        String destinationUserIdentifier, String region) {
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        refuseOtherDeveloperProvider(pool, developerProviderName);
        String kept = requireDeveloperIdentity(pool, sourceUserIdentifier);
        String left = requireDeveloperIdentity(pool, destinationUserIdentifier);
        if (kept.equals(left)) {
            return kept;
        }
        refuseMerge(pool, kept, List.of(left), Map.of(), region);
        merge(pool, kept, left, region);
        pools.put(storageKey(region, identityPoolId), pool);
        return kept;
    }

    /**
     * Refuses to give {@code kept} the logins of the {@code left} identities, and the {@code presented} ones that are
     * linked next, when it cannot hold them all.
     */
    private void refuseMerge(IdentityPool pool, String kept, Collection<String> left, Map<String, String> presented,
                             String region) {
        Map<String, String> logins = loginsOf(pool, describeIdentity(kept, region));
        for (String identityId : left) {
            Map<String, String> moved = loginsOf(pool, describeIdentity(identityId, region));
            if (moved.values().stream().anyMatch(provider -> !provider.equals(pool.getDeveloperProviderName())
                    && logins.containsValue(provider))) {
                throw cannotMerge();
            }
            logins.putAll(moved);
        }
        presented.forEach((provider, loginKey) -> logins.putIfAbsent(loginKey, provider));
        if (logins.size() > MAX_LINKED_LOGINS) {
            throw new AwsException("InvalidParameterException",
                    "The number of linked logins is limited to " + MAX_LINKED_LOGINS + ".", 400);
        }
    }

    /** Moves the logins of one identity to another and disables the one they leave. The caller stores the pool. */
    private void merge(IdentityPool pool, String kept, String left, String region) {
        PooledIdentity keptIdentity = describeIdentity(kept, region);
        PooledIdentity leftIdentity = describeIdentity(left, region);
        Map<String, String> leftLogins = loginsOf(pool, leftIdentity);
        Instant now = now();
        // The provider of the merged user is named again, even one the identity already has.
        List<String> logins = new ArrayList<>(keptIdentity.logins());
        logins.addAll(leftIdentity.logins());
        leftLogins.keySet().forEach(loginKey -> pool.getDeveloperIdentities().put(loginKey, kept));
        identities.put(storageKey(region, kept), keptIdentity.withLogins(logins, now));
        identities.put(storageKey(region, left), leftIdentity.mergedAway(region, now));
    }

    /** Unlinks one developer user from its identity. One that no identity of the pool has is passed over, as on AWS. */
    public synchronized void unlinkDeveloperIdentity(String identityId, String identityPoolId,
                                                     String developerProviderName, String developerUserIdentifier,
                                                     String region) {
        PooledIdentity identity = describeIdentity(identityId, region);
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        refuseOtherDeveloperProvider(pool, developerProviderName);
        if (!identityPoolId.equals(identity.identityPoolId())) {
            throw forbiddenIdentity(identityId);
        }
        String owner = developerIdentity(pool, developerUserIdentifier);
        if (owner == null) {
            return;
        }
        if (!owner.equals(identityId)) {
            throw new AwsException("ResourceConflictException", "The developer user identifier '"
                    + developerUserIdentifier + "' is already linked to another identity.", 400);
        }
        pool.getDeveloperIdentities().remove(developerLoginKey(pool, developerUserIdentifier));
        // A merged identity names the provider once for each user merged into it, and a linked one once for them all.
        int left = developerUsersOf(pool, identity).size();
        List<String> logins = new ArrayList<>(identity.logins());
        while (logins.stream().filter(developerProviderName::equals).count() > left) {
            logins.remove(developerProviderName);
        }
        storeUnlinked(pool, identity, logins, region);
    }

    /**
     * Unlinks the logins of {@code providersToRemove} from an identity, for a caller who presents one of its logins
     * with a public provider. A provider the identity has no login of is passed over, as on AWS.
     */
    public void unlinkIdentity(String identityId, Map<String, String> logins, List<String> providersToRemove,
                               String region) {
        unlinkIdentity(identityId, logins, standingsWith(identityId, logins, region), providersToRemove, region);
    }

    private synchronized void unlinkIdentity(String identityId, Map<String, String> logins,
                                             Map<String, CheckedLogin> standings, List<String> providersToRemove,
                                             String region) {
        PooledIdentity identity = describeIdentity(identityId, region);
        IdentityPool pool = describeIdentityPool(identity.identityPoolId(), region);
        if (identity.logins().isEmpty()) {
            throw new AwsException("NotAuthorizedException", "Cannot unlink unauthenticated user.", 400);
        }
        Map<String, String> presented = new TreeMap<>(logins);
        refuseLogins(pool, presented, standings);
        if (presented.isEmpty()) {
            throw forbiddenIdentity(identityId);
        }
        Map<String, String> linked = pool.getDeveloperIdentities();
        Set<String> owners = ownersOf(pool, loginKeys(pool, presented));
        if (!owners.contains(identityId)) {
            throw loginsDontMatch();
        }
        if (presented.keySet().stream().allMatch(provider -> provider.equals(pool.getDeveloperProviderName()))) {
            throw noPublicProvider();
        }
        if (owners.stream().anyMatch(owner -> !owner.equals(identityId))) {
            throw new AwsException("ResourceConflictException", "A login presented for identity '" + identityId
                    + "' is already linked to another identity.", 400);
        }
        // A developer user identifier is no secret, so one next to a public login proves nothing.
        presented.keySet().removeIf(provider -> provider.equals(pool.getDeveloperProviderName()));
        if (loginKeys(pool, presented).values().stream().map(linked::get).noneMatch(identityId::equals)) {
            throw loginsDontMatch();
        }
        Set<String> removed = new HashSet<>();
        providersToRemove.forEach(provider -> removed.add(configuredProviderName(pool, provider)));
        // Only UnlinkDeveloperIdentity, which needs AWS credentials, unlinks a developer user.
        removed.remove(pool.getDeveloperProviderName());
        List<String> kept = identity.logins().stream()
                .filter(provider -> !removed.contains(configuredProviderName(pool, provider))).toList();
        boolean unlinked = false;
        for (Map.Entry<String, String> login : loginsOf(pool, identity).entrySet()) {
            if (removed.contains(login.getValue())) {
                linked.remove(login.getKey());
                unlinked = true;
            }
        }
        if (unlinked || kept.size() < identity.logins().size()) {
            storeUnlinked(pool, identity, kept, region);
        }
    }

    /** Stores what an unlink left, an identity with no login being disabled. */
    private void storeUnlinked(IdentityPool pool, PooledIdentity identity, List<String> logins, String region) {
        identities.put(storageKey(region, identity.identityId()),
                logins.isEmpty() ? identity.unlinked(now()) : identity.withLogins(logins, now()));
        pools.put(storageKey(region, pool.getIdentityPoolId()), pool);
    }

    /**
     * The logins linked to an identity: the provider of each, by its key. The identity names the providers its logins
     * were linked under, which the pool may have dropped or spelled another way since.
     */
    private Map<String, String> loginsOf(IdentityPool pool, PooledIdentity identity) {
        Set<String> providers = providersOf(pool);
        providers.addAll(identity.logins());
        Map<String, String> logins = new LinkedHashMap<>();
        pool.getDeveloperIdentities().forEach((loginKey, owner) -> {
            if (owner.equals(identity.identityId())) {
                logins.put(loginKey, configuredProviderName(pool, providerOf(providers, loginKey)));
            }
        });
        return logins;
    }

    private List<String> developerUsersOf(IdentityPool pool, PooledIdentity identity) {
        String developerProviderName = pool.getDeveloperProviderName();
        return loginsOf(pool, identity).entrySet().stream()
                .filter(login -> login.getValue().equals(developerProviderName))
                .map(login -> login.getKey().substring(developerProviderName.length() + 1))
                .toList();
    }

    /** The identity a developer user of the pool is linked to, or null. */
    private static String developerIdentity(IdentityPool pool, String developerUserIdentifier) {
        return pool.getDeveloperIdentities().get(developerLoginKey(pool, developerUserIdentifier));
    }

    private static String developerLoginKey(IdentityPool pool, String developerUserIdentifier) {
        return pool.getDeveloperProviderName() + ":" + developerUserIdentifier;
    }

    private static String requireDeveloperIdentity(IdentityPool pool, String developerUserIdentifier) {
        String identityId = developerIdentity(pool, developerUserIdentifier);
        if (identityId == null) {
            throw new AwsException("ResourceNotFoundException", "User '" + developerUserIdentifier + "' not found.",
                    400);
        }
        return identityId;
    }

    private static void refuseOtherDeveloperProvider(IdentityPool pool, String developerProviderName) {
        if (!developerProviderName.equals(pool.getDeveloperProviderName())) {
            throw new AwsException("InvalidParameterException",
                    "This identity pool does not support the specified developer provider.", 400);
        }
    }

    private static AwsException cannotMerge() {
        return new AwsException("ResourceConflictException", "Cannot merge these identities.", 400);
    }

    private static AwsException cannotLink() {
        return new AwsException("ResourceConflictException", "Cannot link these logins.", 400);
    }

    private static AwsException loginsDontMatch() {
        return new AwsException("NotAuthorizedException", LOGINS_DONT_MATCH, 400);
    }

    private static AwsException unauthenticatedAccessRefused() {
        return new AwsException("NotAuthorizedException",
                "Unauthenticated access is not supported for this identity pool.", 400);
    }

    private static AwsException noAccessToIdentity() {
        return new AwsException("NotAuthorizedException", "You do not have access to this identity", 400);
    }

    private static AwsException forbiddenIdentity(String identityId) {
        return new AwsException("NotAuthorizedException", "Access to Identity '" + identityId + "' is forbidden.",
                400);
    }

    private static AwsException noPublicProvider() {
        return new AwsException("InvalidParameterException", "Please provide a valid public provider", 400);
    }

    /** Refuses logins whose tokens their providers do not stand behind, or whose providers the pool does not take. */
    private void refuseLogins(IdentityPool pool, Map<String, String> logins, Map<String, CheckedLogin> standings) {
        logins.forEach((provider, token) -> refusePresentedToken(pool, provider, token, standings));
        logins.forEach((provider, token) -> refuseUntrustedProvider(pool, provider, token));
        logins.forEach((provider, token) -> refuseInactiveToken(pool, provider, token));
    }

    private Optional<PooledIdentity> findIdentity(String identityId, String region) {
        return identities.get(storageKey(region, identityId))
                .or(() -> pools.scan(key -> key.startsWith(storageKey(region, ""))).stream()
                        .filter(pool -> pool.getDeveloperIdentities().containsValue(identityId))
                        .findFirst().map(pool -> linkedIdentities(pool, identityId::equals).getFirst()));
    }

    private List<PooledIdentity> storedIdentities(String identityPoolId, String region) {
        return identities.scan(key -> key.startsWith(storageKey(region, ""))).stream()
                .filter(identity -> identityPoolId.equals(identity.identityPoolId())).toList();
    }

    /**
     * The {@code wanted} identities the pool's logins are linked to, for those an earlier Floci kept no more of, read
     * in one pass over the logins. When one was made is not known, so it takes the pool's own date.
     */
    private static List<PooledIdentity> linkedIdentities(IdentityPool pool, Predicate<String> wanted) {
        Set<String> providers = providersOf(pool);
        Map<String, Set<String>> logins = new HashMap<>();
        pool.getDeveloperIdentities().forEach((loginKey, identityId) -> {
            if (wanted.test(identityId)) {
                logins.computeIfAbsent(identityId, id -> new LinkedHashSet<>()).add(providerOf(providers, loginKey));
            }
        });
        Instant date = pool.getCreatedAt() == null ? Instant.EPOCH : pool.getCreatedAt().truncatedTo(ChronoUnit.MILLIS);
        return logins.entrySet().stream()
                .map(linked -> new PooledIdentity(linked.getKey(), pool.getIdentityPoolId(), date, date,
                        List.copyOf(linked.getValue())))
                .toList();
    }

    /** Stores the identities an earlier Floci only linked, while the pool still names the providers of their logins. */
    private void keepLinkedIdentities(IdentityPool pool, String region) {
        linkedIdentities(pool, identityId -> identities.get(storageKey(region, identityId)).isEmpty())
                .forEach(identity -> identities.put(storageKey(region, identity.identityId()), identity));
    }

    /** The names of the login providers the pool has now. */
    private static Set<String> providersOf(IdentityPool pool) {
        Set<String> providers = new HashSet<>(pool.getSupportedLoginProviders().keySet());
        providers.addAll(openIdConnectProviderUrls(pool));
        providers.addAll(pool.getSamlProviderArns());
        pool.getCognitoIdentityProviders().forEach(provider -> providers.add(provider.getProviderName()));
        if (pool.getDeveloperProviderName() != null) {
            providers.add(pool.getDeveloperProviderName());
        }
        return providers;
    }

    /** The provider of a login key, {@code <provider>:<user>}, either half of which may hold a colon. */
    private static String providerOf(Set<String> providers, String loginKey) {
        String login = withoutMark(loginKey);
        return providers.stream().filter(provider -> login.startsWith(provider + ":"))
                .max(Comparator.comparingInt(String::length))
                .orElseGet(() -> {
                    int host = login.matches("https?://.*") ? login.indexOf("://") + 3 : 0;
                    return login.substring(0, login.indexOf(':', host));
                });
    }

    private static String withoutMark(String loginKey) {
        return loginKey.startsWith(NAMES_NO_USER) ? loginKey.substring(NAMES_NO_USER.length()) : loginKey;
    }

    /**
     * A login of a provider that issues OpenID Connect identity tokens, any user pool or one of the pool's OpenID
     * Connect providers, must be one, issued by that provider, and not expired. The issuer is read first, from the
     * claims alone: a token naming another issuer is refused for that whatever else is wrong with it. A user pool's
     * token must carry the signature of the user pool that issued it, and an {@code aud}, which an access token does
     * not carry.
     */
    private void refusePresentedToken(IdentityPool pool, String provider, String token,
                                      Map<String, CheckedLogin> standings) {
        Optional<String> userPoolId = namedUserPoolId(provider);
        if (isSamlProvider(provider)) {
            if (isConfiguredLoginProvider(pool, provider) && claims(provider, token) == null) {
                throw new AwsException("NotAuthorizedException", "Invalid login token. Not a valid SAML assertion.",
                        400);
            }
            return;
        }
        if (userPoolId.isEmpty() && !openIdConnectProviderUrls(pool).contains(provider)) {
            // Without a user of its own in it, the token itself is the login, which no other token can claim to be.
            if (isConfiguredLoginProvider(pool, provider) && subjectOf(provider, token) != null) {
                refuseUnverified(pool, provider, standings.get(provider));
            }
            return;
        }
        JsonNode claims = readableClaims(token);
        String issuer = claims == null ? null : JsonNodes.asText(claims.path("iss"), null);
        if (issuer != null) {
            // A Floci user pool signs its tokens with its own issuer, the one a client reads its keys from.
            boolean sameIssuer = userPoolId.isPresent()
                    ? issuer.equals(userPools.getIssuer(userPoolId.get()))
                    : withoutScheme(issuer).equals(provider);
            if (!sameIssuer) {
                throw new AwsException("NotAuthorizedException",
                        "Invalid login token. Issuer doesn't match providerName", 400);
            }
        }
        if (claims == null || !signed(token)) {
            throw new AwsException("NotAuthorizedException",
                    "Invalid login token. Not a valid OpenId Connect identity token.", 400);
        }
        if (userPoolId.isPresent()) {
            if (!userPoolId.equals(userPools.verifiedIssuingPoolId(token))) {
                throw new AwsException("NotAuthorizedException",
                        "Invalid login token. Token signature invalid.", 400);
            }
            if (JsonNodes.asText(claims.path("aud"), "").isBlank()) {
                throw new AwsException("NotAuthorizedException",
                        "Invalid login token. Missing a required claim: aud", 400);
            }
        }
        JsonNode expiry = claims.path("exp");
        long now = Instant.now().getEpochSecond();
        if (expiry.isNumber() && now >= expiry.longValue()) {
            throw new AwsException("NotAuthorizedException",
                    "Invalid login token. Token expired: " + now + " >= " + expiry.longValue(), 400);
        }
        if (userPoolId.isEmpty()) {
            refuseUnverified(pool, provider, standings.get(provider));
        }
    }

    /** Refuses a login that is not {@code TRUSTED}, or whose provider the pool has changed since it was checked. */
    private void refuseUnverified(IdentityPool pool, String provider, CheckedLogin checked) {
        if (!federatedLogins.checked()) {
            return;
        }
        String configured = registeredProviderArn(pool, provider)
                .orElseGet(() -> pool.getSupportedLoginProviders().get(provider));
        Standing standing = checked != null && checked.configured().equals(configured) ? checked.standing()
                : Standing.WRONG_AUDIENCE;
        if (standing == Standing.TRUSTED) {
            return;
        }
        throw new AwsException("NotAuthorizedException", standing == Standing.WRONG_AUDIENCE
                ? "Invalid login token. Incorrect token audience."
                : "Invalid login token. Token signature invalid.", 400);
    }

    private Map<String, CheckedLogin> standingsWith(String identityId, Map<String, String> logins, String region) {
        String identityPoolId = describeIdentity(identityId, region).identityPoolId();
        return standings(describeIdentityPool(identityPoolId, region), logins);
    }

    /**
     * How each login with a provider other than a user pool stands. Read before the service's lock is taken, as it may
     * ask the provider for its keys.
     */
    private Map<String, CheckedLogin> standings(IdentityPool pool, Map<String, String> logins) {
        if (logins == null || !federatedLogins.checked()) {
            return Map.of();
        }
        Map<String, CheckedLogin> standings = new HashMap<>();
        logins.forEach((provider, token) -> {
            Optional<String> registered = registeredProviderArn(pool, provider);
            String clientId = pool.getSupportedLoginProviders().get(provider);
            if (namedUserPoolId(provider).isPresent()) {
                return;
            }
            if (registered.isPresent()) {
                standings.put(provider, new CheckedLogin(registered.get(),
                        federatedLogins.withRegisteredProvider(registered.get(), token)));
            } else if (clientId != null && subjectOf(provider, token) != null) {
                standings.put(provider, new CheckedLogin(clientId,
                        federatedLogins.withPublicProvider(provider, clientId, token)));
            }
        });
        return standings;
    }

    private static Optional<String> registeredProviderArn(IdentityPool pool, String provider) {
        return pool.getOpenIdConnectProviderArns().stream()
                .filter(arn -> openIdConnectProviderUrl(arn).filter(provider::equals).isPresent()).findFirst();
    }

    /** How a login stood, and what the pool had for its provider then: the provider's ARN or the app's client id. */
    private record CheckedLogin(String configured, Standing standing) {
    }

    /**
     * The pool must be configured with the provider of every login, and a user pool login with the app client its
     * token was issued to, its {@code aud}.
     */
    private void refuseUntrustedProvider(IdentityPool pool, String provider, String token) {
        if (provider.equals(pool.getDeveloperProviderName()) || isConfiguredLoginProvider(pool, provider)) {
            if (namedUserPoolId(provider).isPresent() && appClientEntries(pool, provider, token).isEmpty()) {
                throw new AwsException("NotAuthorizedException",
                        "Token is not from a supported provider of this identity pool.", 400);
            }
            return;
        }
        boolean configuresNoProvider = pool.getSupportedLoginProviders().isEmpty()
                && pool.getCognitoIdentityProviders().isEmpty()
                && pool.getOpenIdConnectProviderArns().isEmpty()
                && pool.getSamlProviderArns().isEmpty()
                && (pool.getDeveloperProviderName() == null || pool.getDeveloperProviderName().isBlank());
        throw new AwsException("NotAuthorizedException", configuresNoProvider
                ? "Identity pool - " + pool.getIdentityPoolId() + " does not have identity providers configured."
                : "Token is not from a supported provider of this identity pool.", 400);
    }

    // A user pool provider entry with ServerSideTokenCheck on takes a token only while its user pool stands behind it,
    // the entry of the user pool and of the app client the token names.
    private void refuseInactiveToken(IdentityPool pool, String provider, String token) {
        Optional<String> userPoolId = namedUserPoolId(provider);
        if (userPoolId.isEmpty()) {
            return;
        }
        boolean checked = appClientEntries(pool, provider, token).stream()
                .anyMatch(CognitoIdentityProvider::isServerSideTokenCheck);
        if (checked && userPools.identityTokenIsInactive(userPoolId.get(), token)) {
            throw new AwsException("NotAuthorizedException", "Token is inactive", 400);
        }
    }

    // The pool's provider entries of the user pool a provider name names whose app client is the token's aud; an
    // entry naming no client takes any.
    private List<CognitoIdentityProvider> appClientEntries(IdentityPool pool, String provider, String token) {
        Optional<String> userPoolId = namedUserPoolId(provider);
        JsonNode claims = readableClaims(token);
        String audience = claims == null ? null : JsonNodes.asText(claims.path("aud"), null);
        return pool.getCognitoIdentityProviders().stream()
                .filter(entry -> userPoolId.equals(namedUserPoolId(entry.getProviderName())))
                .filter(entry -> entry.getClientId() == null || entry.getClientId().isBlank()
                        || entry.getClientId().equals(audience))
                .toList();
    }

    /**
     * The user pool a provider name names: {@code cognito-idp.<region>.<DNS suffix>/<user pool id>}, the form AWS
     * documents, with the DNS suffix of the region's partition, or the issuer of a Floci user pool without its
     * scheme, the {@code iss} its tokens carry.
     */
    private Optional<String> namedUserPoolId(String provider) {
        if (provider == null) {
            return Optional.empty();
        }
        Matcher documented = USER_POOL_PROVIDER.matcher(provider);
        if (documented.matches() && documented.group(2).equals(dnsSuffix(documented.group(1)))) {
            return Optional.of(documented.group(3));
        }
        String userPoolId = provider.substring(provider.lastIndexOf('/') + 1);
        return !userPoolId.isEmpty() && withoutScheme(userPools.getIssuer(userPoolId)).equals(provider)
                ? Optional.of(userPoolId) : Optional.empty();
    }

    /**
     * The name a login is linked under: for a user pool, the provider name the pool is configured with, so a login
     * keyed by the Floci issuer and one keyed by the documented name are one login; any other name as it is.
     */
    private String configuredProviderName(IdentityPool pool, String provider) {
        Optional<String> userPoolId = namedUserPoolId(provider);
        if (userPoolId.isEmpty()) {
            return provider;
        }
        return pool.getCognitoIdentityProviders().stream()
                .map(CognitoIdentityProvider::getProviderName)
                .filter(name -> userPoolId.equals(namedUserPoolId(name)))
                .findFirst()
                .orElse(provider);
    }

    private String dnsSuffix(String region) {
        return AwsPartitions.find(regionResolver.partitionForRegion(region))
                .map(AwsPartition::dnsSuffix)
                .orElseGet(() -> AwsRegions.dnsSuffixFor(region));
    }

    private static String withoutScheme(String url) {
        int scheme = url.indexOf("://");
        return scheme < 0 ? url : url.substring(scheme + 3);
    }

    // ──────────────────────────── OpenID tokens ────────────────────────────

    /**
     * {@code GetOpenIdToken}, the basic (classic) flow: a token for the identity, or for the one that holds the login
     * presented with a guest's id. A login no identity holds is linked to the identity.
     */
    public OpenIdToken getOpenIdToken(String identityId, Map<String, String> logins, String region) {
        return getOpenIdToken(identityId, logins, standingsWith(identityId, logins, region), region);
    }

    private synchronized OpenIdToken getOpenIdToken(String identityId, Map<String, String> logins,
                                                    Map<String, CheckedLogin> standings, String region) {
        PooledIdentity identity = describeIdentity(identityId, region);
        IdentityPool pool = describeIdentityPool(identity.identityPoolId(), region);
        if (Boolean.FALSE.equals(pool.getAllowClassicFlow())) {
            throw new AwsException("InvalidParameterException",
                    "Basic (classic) flow is not enabled, please use enhanced flow.", 400);
        }
        if (pool.getRoleMappings() != null && !pool.getRoleMappings().isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "Basic (classic) flow is not supported with RoleMappings, please use enhanced flow.", 400);
        }
        Map<String, String> presented = new TreeMap<>(logins == null ? Map.of() : logins);
        String resolved = authenticate(pool, identity, presented, standings, region);
        if (ensureSigningKeys(pool)) {
            pools.put(storageKey(region, pool.getIdentityPoolId()), pool);
        }
        return new OpenIdToken(resolved, buildOpenIdToken(pool, resolved, authentication(pool, presented), Map.of(),
                PUBLIC_TOKEN_DURATION_SECONDS, region));
    }

    /**
     * The identity that the caller of a public operation is, by the id and the logins presented. A guest's id with a
     * login another identity holds is that identity, which takes the guest over. An identity with logins has to be
     * shown one of them, and takes over the holders of the others.
     */
    private String authenticate(IdentityPool pool, PooledIdentity identity, Map<String, String> presented,
                                Map<String, CheckedLogin> standings, String region) {
        String identityId = identity.identityId();
        if (presented.isEmpty()) {
            if (!identity.logins().isEmpty()) {
                throw forbiddenIdentity(identityId);
            }
            if (!pool.isAllowUnauthenticatedIdentities()) {
                throw unauthenticatedAccessRefused();
            }
            return identityId;
        }
        presented.forEach((provider, token) -> refuseOwnToken(provider, token, region));
        if (pool.getDeveloperProviderName() != null && presented.containsKey(pool.getDeveloperProviderName())) {
            throw noPublicProvider();
        }
        presented.forEach((provider, token) -> refusePresentedToken(pool, provider, token, standings));
        if (!presented.keySet().stream().allMatch(provider -> isConfiguredLoginProvider(pool, provider))) {
            throw loginsDontMatch();
        }
        presented.forEach((provider, token) -> refuseUntrustedProvider(pool, provider, token));
        presented.forEach((provider, token) -> refuseInactiveToken(pool, provider, token));
        // A login only its provider can confirm, which Floci does not ask, opens no role.
        if (federatedLogins.checked()
                && presented.entrySet().stream()
                        .anyMatch(login -> subjectOf(login.getKey(), login.getValue()) == null)) {
            throw new AwsException("NotAuthorizedException",
                    "Invalid login token. Not a valid OpenId Connect identity token.", 400);
        }

        Map<String, String> loginKeys = loginKeys(pool, presented);
        Set<String> owners = ownersOf(pool, loginKeys);
        boolean guest = identity.logins().isEmpty();
        if (!guest && !identity.disabled() && !owners.contains(identityId)
                || identity.disabled() && owners.isEmpty()) {
            throw loginsDontMatch();
        }
        String kept = identityId;
        if (guest || identity.disabled()) {
            if (owners.size() > 1) {
                throw cannotMerge();
            }
            kept = owners.isEmpty() ? identityId : owners.iterator().next();
        }
        Set<String> absorbed = new LinkedHashSet<>(owners);
        if (guest) {
            absorbed.add(identityId);
        }
        absorbed.remove(kept);
        refuseMerge(pool, kept, absorbed, loginKeys, region);
        for (String owner : owners) {
            refuseSecondUsers(pool, loginKeys, owner);
        }
        for (String left : absorbed) {
            merge(pool, kept, left, region);
        }
        if (link(pool, loginKeys, kept, region) || !absorbed.isEmpty()) {
            pools.put(storageKey(region, pool.getIdentityPoolId()), pool);
        }
        return kept;
    }

    // A token of an identity pool's own is no login, under whatever name it is sent.
    private void refuseOwnToken(String provider, String token, String region) {
        String issuer = issuerForRegion(region);
        JsonNode claims = readableClaims(token);
        if (provider.equals(withoutScheme(issuer))
                || claims != null && issuer.equals(JsonNodes.asText(claims.path("iss"), null))) {
            throw new AwsException("NotAuthorizedException", "Invalid login token. Can't pass in a Cognito token.",
                    400);
        }
    }

    // ──────────────────────────── Credentials ────────────────────────────

    /**
     * {@code GetCredentialsForIdentity}, the enhanced flow: a session of the role the pool gives the identity, or the
     * one that holds the logins, as {@link #getOpenIdToken} resolves it. An identity whose token the pool issued, a
     * developer's user or a guest, presents that token as its one login instead.
     */
    public IdentityCredentials getCredentialsForIdentity(String identityId, Map<String, String> logins,
                                                         String customRoleArn, String region) {
        RoleGrant grant = grantRole(identityId, logins, customRoleArn, standingsWith(identityId, logins, region),
                region);
        // STS opens the session outside this service's lock, and only of a role in the pool's account.
        return Optional.ofNullable(grant.roleArn()).filter(AwsArnUtils::isArn)
                .filter(role -> AwsArnUtils.parse(role).accountId().equals(regionResolver.getAccountId()))
                .flatMap(role -> sessions.open(role, grant.token(), grant.guest()))
                .map(session -> new IdentityCredentials(grant.identityId(), session))
                .orElseThrow(() -> new AwsException("InvalidIdentityPoolConfigurationException",
                        "Invalid identity pool configuration. Check assigned IAM roles for this pool.", 400));
    }

    /** The role an identity gets, null where its pool has none for it, and the token STS opens its session with. */
    private record RoleGrant(String identityId, String roleArn, String token, boolean guest) {
    }

    private synchronized RoleGrant grantRole(String identityId, Map<String, String> logins, String customRoleArn,
                                             Map<String, CheckedLogin> standings, String region) {
        PooledIdentity identity = describeIdentity(identityId, region);
        IdentityPool pool = describeIdentityPool(identity.identityPoolId(), region);
        Map<String, String> presented = new TreeMap<>(logins == null ? Map.of() : logins);
        String own = presented.size() == 1 ? presented.get(withoutScheme(issuerForRegion(region))) : null;
        if (own != null) {
            return redeem(pool, identityId, own, customRoleArn, region);
        }
        String resolved = authenticate(pool, identity, presented, standings, region);
        boolean guest = presented.isEmpty();
        String role = guest ? guestRole(pool, customRoleArn) : mappedRole(pool, presented, customRoleArn);
        if (ensureSigningKeys(pool)) {
            pools.put(storageKey(region, pool.getIdentityPoolId()), pool);
        }
        return new RoleGrant(resolved, role, buildOpenIdToken(pool, resolved, authentication(pool, presented),
                principalTags(pool, presented), PUBLIC_TOKEN_DURATION_SECONDS, region), guest);
    }

    /** The role of the identity that presents {@code token}, which its pool has to have issued to it. */
    private RoleGrant redeem(IdentityPool pool, String identityId, String token, String customRoleArn,
                             String region) {
        AwsException notOwn = new AwsException("NotAuthorizedException",
                "Invalid login token. Not a Cognito token.", 400);
        if (customRoleArn != null || pool.getSigningPublicKey() == null || pool.getSigningPublicKey().isBlank()) {
            throw notOwn;
        }
        WebIdentityToken verified;
        try {
            verified = tokenVerifier.verify(token, parsePublicKey(pool.getSigningPublicKey()),
                    issuerForRegion(region), pool.getIdentityPoolId());
        } catch (WebIdentityTokenVerifier.ExpiredTokenException e) {
            throw new AwsException("NotAuthorizedException", "Invalid login token. Token is expired.", 400);
        } catch (WebIdentityTokenVerifier.InvalidTokenException e) {
            LOG.debugv("Refusing the token presented for identity {0}: {1}", identityId, e.getMessage());
            throw notOwn;
        }
        if (!identityId.equals(verified.subject())) {
            throw notOwn;
        }
        boolean guest = !RoleMappings.values(verified.claims().path("amr")).contains(AUTHENTICATED);
        if (guest && !pool.isAllowUnauthenticatedIdentities()) {
            throw unauthenticatedAccessRefused();
        }
        return new RoleGrant(identityId, pool.getRoles().get(guest ? UNAUTHENTICATED : AUTHENTICATED), token, guest);
    }

    private static String guestRole(IdentityPool pool, String customRoleArn) {
        if (customRoleArn != null) {
            throw noCustomRole();
        }
        return pool.getRoles().get(UNAUTHENTICATED);
    }

    /**
     * The role of signed-in users: what the first login with a role mapping gets by it, else what a SAML assertion
     * gives, else the pool's own.
     */
    private String mappedRole(IdentityPool pool, Map<String, String> presented, String customRoleArn) {
        String authenticated = pool.getRoles().get(AUTHENTICATED);
        for (Map.Entry<String, String> login : presented.entrySet()) {
            Optional<JsonNode> mapping = roleMapping(pool, login.getKey(), login.getValue());
            if (mapping.isPresent()) {
                return RoleMappings.roleFor(mapping.get(), claimsOf(login.getKey(), login.getValue()),
                        login.getKey(), customRoleArn, authenticated);
            }
        }
        for (Map.Entry<String, String> login : presented.entrySet()) {
            if (isSamlProvider(login.getKey())) {
                return assertedRole(login.getKey(), login.getValue(), customRoleArn, authenticated);
            }
        }
        if (customRoleArn != null) {
            throw noCustomRole();
        }
        return authenticated;
    }

    /**
     * The role a SAML assertion gives: "These are the roles that the user can assume. [...] If you receive multiple
     * roles in the SAML assertion, populate the optional customRoleArn parameter when you call
     * getCredentialsForIdentity. The user assumes this customRoleArn if the role matches one in the claim in the SAML
     * assertion" (Cognito Developer Guide). The guide does not say what several without that parameter give, so they
     * get the pool's role, as a user whose assertion names none does.
     */
    private String assertedRole(String provider, String assertion, String customRoleArn, String authenticated) {
        List<String> roles = federatedLogins.samlLogin(provider, assertion).map(SamlLogin::roles).orElse(List.of());
        if (customRoleArn == null) {
            return roles.size() == 1 ? roles.getFirst() : authenticated;
        }
        if (!roles.contains(customRoleArn)) {
            throw new AwsException("NotAuthorizedException",
                    "CustomRoleARN: " + customRoleArn + " is not present in the SAML assertion", 400);
        }
        return customRoleArn;
    }

    /**
     * The mapping of a login: a user pool's is kept under {@code <provider name>:<app client id>}, that of an OpenID
     * Connect provider under its ARN, and any other under the name its logins are keyed by.
     */
    private Optional<JsonNode> roleMapping(IdentityPool pool, String provider, String token) {
        JsonNode mappings = pool.getRoleMappings();
        if (mappings == null) {
            return Optional.empty();
        }
        String client = namedUserPoolId(provider).isPresent()
                ? ":" + JsonNodes.asText(claimsOf(provider, token).path("aud"), "") : "";
        return mappings.properties().stream()
                .filter(mapping -> mapping.getKey().endsWith(client) && isConfiguredAs(pool, provider,
                        mapping.getKey().substring(0, mapping.getKey().length() - client.length())))
                .map(Map.Entry::getValue).findFirst();
    }

    /**
     * Whether {@code configured}, the name a role mapping or an attribute map is kept under, is that of the provider a
     * login is keyed by: the same user pool, however either names it, the ARN of an OpenID Connect provider, or the
     * same name.
     */
    private boolean isConfiguredAs(IdentityPool pool, String provider, String configured) {
        Optional<String> userPoolId = namedUserPoolId(provider);
        return userPoolId.isPresent() ? userPoolId.equals(namedUserPoolId(configured))
                : configured.equals(registeredProviderArn(pool, provider).orElse(provider));
    }

    /** The session tags the logins' claims set, by the attribute maps the pool has for their providers. */
    private Map<String, String> principalTags(IdentityPool pool, Map<String, String> presented) {
        Map<String, String> tags = new TreeMap<>();
        presented.forEach((provider, token) -> attributeMap(pool, provider).ifPresent(attributes -> {
            Map<String, String> claimsByTag = attributes.isUseDefaults() ? DEFAULT_PRINCIPAL_TAGS
                    : attributes.getPrincipalTags();
            claimsByTag.forEach((tag, claim) -> {
                List<String> values = RoleMappings.values(claimsOf(provider, token).path(claim));
                // A session tag is one value.
                if (values.size() == 1) {
                    tags.putIfAbsent(tag, values.getFirst());
                }
            });
        }));
        return tags;
    }

    private Optional<PrincipalTagAttributeMap> attributeMap(IdentityPool pool, String provider) {
        return pool.getPrincipalTagAttributeMaps().values().stream()
                .filter(attributes -> isConfiguredAs(pool, provider, attributes.getIdentityProviderName()))
                .findFirst();
    }

    private JsonNode claimsOf(String provider, String token) {
        JsonNode claims = claims(provider, token);
        return claims == null ? MissingNode.getInstance() : claims;
    }

    private static AwsException noCustomRole() {
        return new AwsException("InvalidParameterException",
                "Only SAML providers and providers with RoleMappings support custom role ARN.", 400);
    }

    /**
     * Refuses the credentials an identity pool gave where they call this service's own operations, whatever their role
     * allows: only the ones that take no credentials serve an identity.
     */
    public void refuseIdentityCredentials(String accessKeyId) {
        boolean ofAnIdentity = accessKeyId != null && sessions.providerOf(accessKeyId)
                .filter(provider -> AwsRegions.KNOWN_IDS.stream()
                        .anyMatch(region -> withoutScheme(issuerForRegion(region)).equals(provider)))
                .isPresent();
        if (ofAnIdentity) {
            throw new AwsException("AccessDeniedException",
                    "These credentials are not valid for accessing this resource", 400);
        }
    }

    /** The {@code amr} of a public caller's token: whether it signed in, and with what. */
    private List<String> authentication(IdentityPool pool, Map<String, String> presented) {
        if (presented.isEmpty()) {
            return List.of(UNAUTHENTICATED);
        }
        Set<String> authentication = new LinkedHashSet<>();
        authentication.add(AUTHENTICATED);
        presented.forEach((provider, token) -> {
            String named = configuredProviderName(pool, provider);
            authentication.add(named);
            // What AWS names the user of another public provider by is not documented, so only the provider is named.
            if (namedUserPoolId(named).isPresent()) {
                authentication.add(named + ":CognitoSignIn:" + subjectOf(provider, token));
            }
        });
        return List.copyOf(authentication);
    }

    public synchronized OpenIdToken getOpenIdTokenForDeveloperIdentity(
            String identityPoolId,
            String requestedIdentityId,
            Map<String, String> logins,
            Map<String, String> principalTags,
            Long tokenDuration,
            String region) {
        IdentityPool pool = describeIdentityPool(identityPoolId, region);
        if (logins == null || logins.isEmpty()) {
            throw new AwsException("InvalidParameterException", "Logins is required and must not be empty.", 400);
        }
        if (logins.size() > MAX_LOGINS) {
            throw new AwsException("InvalidParameterException",
                    "Logins cannot contain more than " + MAX_LOGINS + " entries.", 400);
        }
        for (Map.Entry<String, String> entry : logins.entrySet()) {
            String providerKey = entry.getKey();
            String loginValue = entry.getValue();
            if (providerKey == null || providerKey.isEmpty() || providerKey.length() > MAX_LOGIN_PROVIDER_LENGTH) {
                throw new AwsException("InvalidParameterException",
                        "Login provider name must be between 1 and " + MAX_LOGIN_PROVIDER_LENGTH + " characters.", 400);
            }
            if (loginValue == null || loginValue.isEmpty() || loginValue.length() > MAX_LOGIN_TOKEN_LENGTH) {
                throw new AwsException("InvalidParameterException",
                        "Login token must be between 1 and " + MAX_LOGIN_TOKEN_LENGTH + " characters.", 400);
            }
        }
        if (principalTags != null) {
            if (principalTags.size() > MAX_PRINCIPAL_TAGS) {
                throw new AwsException("InvalidParameterException",
                        "PrincipalTags cannot contain more than " + MAX_PRINCIPAL_TAGS + " entries.", 400);
            }
            for (Map.Entry<String, String> entry : principalTags.entrySet()) {
                String tagKey = entry.getKey();
                String tagValue = entry.getValue();
                if (tagKey == null || tagKey.isEmpty() || tagKey.length() > MAX_PRINCIPAL_TAG_KEY_LENGTH) {
                    throw new AwsException("InvalidParameterException",
                            "PrincipalTags key must be between 1 and " + MAX_PRINCIPAL_TAG_KEY_LENGTH
                                    + " characters.", 400);
                }
                if (tagValue == null || tagValue.isEmpty() || tagValue.length() > MAX_PRINCIPAL_TAG_VALUE_LENGTH) {
                    throw new AwsException("InvalidParameterException",
                            "PrincipalTags value must be between 1 and " + MAX_PRINCIPAL_TAG_VALUE_LENGTH
                                    + " characters.", 400);
                }
            }
        }
        String developerProviderName = pool.getDeveloperProviderName();
        if (developerProviderName == null || developerProviderName.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "IdentityPool '" + identityPoolId + "' does not have a DeveloperProviderName configured.", 400);
        }
        String developerUserIdentifier = logins.get(developerProviderName);
        if (developerUserIdentifier == null || developerUserIdentifier.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "Logins must contain a non-empty entry for DeveloperProviderName '"
                            + developerProviderName + "'.", 400);
        }
        for (String providerKey : logins.keySet()) {
            if (!developerProviderName.equals(providerKey) && !isConfiguredLoginProvider(pool, providerKey)) {
                throw new AwsException("InvalidParameterException",
                        "Invalid login token. Provider '" + providerKey
                                + "' is not configured for identity pool '" + identityPoolId + "'.", 400);
            }
        }
        long duration = tokenDuration == null ? DEFAULT_TOKEN_DURATION_SECONDS : tokenDuration;
        if (duration < MIN_TOKEN_DURATION_SECONDS || duration > MAX_TOKEN_DURATION_SECONDS) {
            throw new AwsException("InvalidParameterException",
                    "TokenDuration must be between " + MIN_TOKEN_DURATION_SECONDS
                            + " and " + MAX_TOKEN_DURATION_SECONDS + ".", 400);
        }
        if (requestedIdentityId != null
                && (requestedIdentityId.isEmpty() || requestedIdentityId.length() > 55
                        || !IDENTITY_ID.matcher(requestedIdentityId).matches())) {
            throw new AwsException("InvalidParameterException",
                    "Invalid IdentityId: " + requestedIdentityId, 400);
        }

        Map<String, String> developerIdentities = pool.getDeveloperIdentities();
        String developerKey = developerProviderName + ":" + developerUserIdentifier;
        String existingIdentityId = developerIdentities.get(developerKey);
        String identityId;
        boolean poolModified = false;
        if (requestedIdentityId != null) {
            PooledIdentity requested = findIdentity(requestedIdentityId, region)
                    .filter(identity -> identityPoolId.equals(identity.identityPoolId()))
                    .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                            "Identity '" + requestedIdentityId + "' not found.", 400));
            if (requested.disabled()) {
                // A disabled identity takes no login, so its name leads to the identity the user has now.
                if (existingIdentityId == null) {
                    throw loginsDontMatch();
                }
                identityId = existingIdentityId;
            } else {
                if (existingIdentityId != null && !existingIdentityId.equals(requestedIdentityId)) {
                    throw new AwsException("DeveloperUserAlreadyRegisteredException",
                            "Developer user identifier '" + developerUserIdentifier
                                    + "' is already registered with another identity.", 400);
                }
                identityId = requestedIdentityId;
            }
        } else {
            identityId = existingIdentityId;
        }

        Map<String, String> loginKeys = loginKeys(pool, logins);
        for (Map.Entry<String, String> login : loginKeys.entrySet()) {
            String mapped = developerIdentities.get(login.getValue());
            if (mapped != null && !mapped.equals(identityId)) {
                if (login.getKey().equals(developerProviderName)) {
                    throw new AwsException("DeveloperUserAlreadyRegisteredException",
                            "Login '" + login.getKey() + "' is already registered with another identity.", 400);
                }
                throw new AwsException("ResourceConflictException",
                        "Login '" + login.getKey() + "' is already linked to another identity.", 400);
            }
        }

        if (identityId != null) {
            refuseMerge(pool, identityId, List.of(), loginKeys, region);
        }
        if (ensureSigningKeys(pool)) {
            poolModified = true;
        }
        if (identityId == null) {
            identityId = mintIdentity(identityPoolId, region);
        }
        if (link(pool, loginKeys, identityId, region)) {
            poolModified = true;
        }
        if (poolModified) {
            pools.put(storageKey(region, identityPoolId), pool);
        }

        String token = buildOpenIdToken(pool, identityId, List.of(AUTHENTICATED, developerProviderName,
                developerProviderName + ":" + identityPoolId + ":" + developerUserIdentifier),
                principalTags, duration, region);
        return new OpenIdToken(identityId, token);
    }

    public List<SigningKeyView> listSigningKeys() {
        List<IdentityPool> allPools;
        if (pools instanceof AccountAwareStorageBackend<IdentityPool> aware) {
            allPools = aware.scanAllAccountEntries(k -> true).stream()
                    .map(entry -> entry.value())
                    .toList();
        } else {
            allPools = pools.scan(k -> true);
        }
        List<SigningKeyView> result = new ArrayList<>();
        for (IdentityPool pool : allPools) {
            if (pool.getSigningPublicKey() != null && !pool.getSigningPublicKey().isBlank()
                    && pool.getSigningKeyId() != null && !pool.getSigningKeyId().isBlank()) {
                result.add(new SigningKeyView(pool.getIdentityPoolId(), pool.getSigningKeyId(),
                        parsePublicKey(pool.getSigningPublicKey())));
            }
        }
        for (RetiredKey key : validRetiredKeys()) {
            result.add(new SigningKeyView(key.identityPoolId(), key.keyId(), parsePublicKey(key.publicKey())));
        }
        return result;
    }

    /** The keys of deleted pools whose tokens may still be valid. */
    private List<RetiredKey> validRetiredKeys() {
        List<RetiredKey> keys = retiredKeys instanceof AccountAwareStorageBackend<RetiredKey> aware
                ? aware.scanAllAccounts() : retiredKeys.scan(key -> true);
        return keys.stream().filter(key -> now().isBefore(key.lastTokenExpiry())).toList();
    }

    // A token outlives the pool that signed it: AWS STS still takes it until it expires.
    private void retireSigningKey(IdentityPool pool, String region) {
        String regionPrefix = region + "::";
        for (RetiredKey key : retiredKeys.scan(name -> name.startsWith(regionPrefix))) {
            if (!now().isBefore(key.lastTokenExpiry())) {
                retiredKeys.delete(storageKey(region, key.identityPoolId()));
            }
        }
        if (pool.getSigningPublicKey() != null && !pool.getSigningPublicKey().isBlank()) {
            retiredKeys.put(storageKey(region, pool.getIdentityPoolId()), new RetiredKey(pool.getIdentityPoolId(),
                    pool.getSigningKeyId(), pool.getSigningPublicKey(),
                    now().plusSeconds(MAX_TOKEN_DURATION_SECONDS)));
        }
    }

    @Override
    public Optional<PoolKey> findSigningKey(String issuer, String identityPoolId) {
        if (!IDENTITY_POOL_ID.matcher(identityPoolId).matches()
                || !issuerForRegion(regionOf(identityPoolId)).equals(issuer)) {
            return Optional.empty();
        }
        String key = storageKey(regionOf(identityPoolId), identityPoolId);
        return inAnyAccount(pools, key, pool -> true)
                .map(pool -> poolKey(identityPoolId, pool.accountId(), pool.value().getSigningPublicKey()))
                .or(() -> inAnyAccount(retiredKeys, key, retired -> now().isBefore(retired.lastTokenExpiry()))
                        .map(retired -> poolKey(identityPoolId, retired.accountId(), retired.value().publicKey())));
    }

    private PoolKey poolKey(String identityPoolId, String accountId, String publicKey) {
        return new PoolKey(identityPoolId, accountId, withoutScheme(issuerForRegion(LISTED_ISSUER_REGION)),
                publicKey == null || publicKey.isBlank() ? null : parsePublicKey(publicKey));
    }

    private <V> Optional<AccountAwareStorageBackend.AccountEntry<V>> inAnyAccount(
            StorageBackend<String, V> store, String key, Predicate<V> accept) {
        return AccountAwareStorageBackend.entryInAnyAccount(store, regionResolver.getDefaultAccountId(), key, accept);
    }

    // A pool id is its Region, a colon and a UUID.
    private static String regionOf(String identityPoolId) {
        return identityPoolId.substring(0, identityPoolId.indexOf(':'));
    }

    public static String issuerForRegion(String region) {
        String dnsSuffix = AwsRegions.dnsSuffixFor(region);
        if (GLOBAL_ISSUER_REGIONS.contains(region)) {
            return "https://cognito-identity." + dnsSuffix;
        }
        return "https://cognito-identity." + region + "." + dnsSuffix;
    }

    public RSAPublicKey parsePublicKey(String encodedPublicKey) {
        try {
            byte[] keyBytes = Base64.getDecoder().decode(encodedPublicKey);
            return (RSAPublicKey) KeyFactory.getInstance("RSA")
                    .generatePublic(new X509EncodedKeySpec(keyBytes));
        } catch (Exception e) {
            throw new RuntimeException("Failed to decode Cognito Identity RSA public key", e);
        }
    }

    // ──────────────────────────── Tags ────────────────────────────

    public Map<String, String> listTagsForResource(String resourceArn, String region) {
        return findByArn(resourceArn, region).getIdentityPoolTags();
    }

    /**
     * Gives the pool a new map, one tag call at a time, so a reader holds one whole set and no call loses another's.
     */
    public synchronized void tagResource(String resourceArn, Map<String, String> tags, String region) {
        if (tags == null || tags.isEmpty()) {
            throw new AwsException("InvalidParameterException", "Tags is required.", 400);
        }
        IdentityPool pool = findByArn(resourceArn, region);
        Map<String, String> updated = new LinkedHashMap<>(pool.getIdentityPoolTags());
        updated.putAll(tags);
        pool.setIdentityPoolTags(updated);
        pools.put(storageKey(pool), pool);
    }

    /** As {@link #tagResource}, a new map one call at a time. */
    public synchronized void untagResource(String resourceArn, List<String> tagKeys, String region) {
        if (tagKeys == null || tagKeys.isEmpty()) {
            throw new AwsException("InvalidParameterException", "TagKeys is required.", 400);
        }
        IdentityPool pool = findByArn(resourceArn, region);
        Map<String, String> updated = new LinkedHashMap<>(pool.getIdentityPoolTags());
        tagKeys.forEach(updated::remove);
        pool.setIdentityPoolTags(updated);
        pools.put(storageKey(pool), pool);
    }

    @Override
    public String namespace() {
        return "cognito-identity";
    }

    /** A request names an identity pool by the id Cognito minted, which its ARN ends in: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The tags of the identity pool whose ARN is {@code arn}, in the request's account, where the handlers read: an ARN
     * of another account names none. Read in place under the Region the ARN names and the pool's id, as the tag
     * handlers read it, a pool stored before storage was account-aware included, and matched on the whole ARN. Tag
     * calls give the pool a new map, so the read is of one whole set.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "cognito-identity")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.accountId().equals(regionResolver.getAccountId())
                || !parsed.resource().startsWith(ARN_RESOURCE_PREFIX)) {
            return Map.of();
        }
        Map<String, String> tags = AccountAwareStorageBackend.readInAccount(pools, parsed.accountId(),
                        storageKey(parsed.region(), parsed.resource().substring(ARN_RESOURCE_PREFIX.length())))
                .filter(pool -> arn.equals(pool.getArn()))
                .map(IdentityPool::getIdentityPoolTags)
                .orElse(Map.of());
        return new LinkedHashMap<>(tags);
    }

    // ──────────────────────────── Helpers ────────────────────────────

    /** One page of {@code ListIdentityPools} results plus the token for the page after it. */
    public record Page(List<IdentityPool> identityPools, String nextToken) {}

    private record Slice<T>(List<T> items, String nextToken) {}

    public record IdentityPage(List<PooledIdentity> identities, String nextToken) {}

    /** One page of {@code LookupDeveloperIdentity}: an identity and the developer users linked to it. */
    public record DeveloperUsers(String identityId, List<String> developerUserIdentifiers, String nextToken) {}

    /** Result of the {@code GetOpenIdToken} operations: the resolved identity id and signed OIDC JWT. */
    public record OpenIdToken(String identityId, String token) {}

    /** An identity's session of the role its pool gives it. */
    public record IdentityCredentials(String identityId, IdentityPoolSessions.Session session) {
    }

    public record SigningKeyView(String identityPoolId, String keyId, RSAPublicKey publicKey) {}

    private boolean isConfiguredLoginProvider(IdentityPool pool, String providerKey) {
        if (pool.getSupportedLoginProviders().containsKey(providerKey)) {
            return true;
        }
        Optional<String> userPoolId = namedUserPoolId(providerKey);
        for (CognitoIdentityProvider provider : pool.getCognitoIdentityProviders()) {
            if (providerKey.equals(provider.getProviderName())
                    || userPoolId.isPresent() && userPoolId.equals(namedUserPoolId(provider.getProviderName()))) {
                return true;
            }
        }
        return openIdConnectProviderUrls(pool).contains(providerKey)
                || pool.getSamlProviderArns().contains(providerKey);
    }

    // The provider URLs of the pool's OpenID Connect provider ARNs, the names their logins are keyed by.
    private static List<String> openIdConnectProviderUrls(IdentityPool pool) {
        return pool.getOpenIdConnectProviderArns().stream()
                .flatMap(arn -> openIdConnectProviderUrl(arn).stream()).toList();
    }

    private static Optional<String> openIdConnectProviderUrl(String providerArn) {
        if (!AwsArnUtils.isArn(providerArn)) {
            return Optional.empty();
        }
        String resource = AwsArnUtils.parse(providerArn).resource();
        return resource.startsWith(OIDC_PROVIDER_PREFIX)
                ? Optional.of(resource.substring(OIDC_PROVIDER_PREFIX.length())) : Optional.empty();
    }

    private String loginStorageKey(String providerName, String loginValue, String developerProviderName) {
        if (providerName.equals(developerProviderName)) {
            return providerName + ":" + loginValue;
        }
        String subject = subjectOf(providerName, loginValue);
        if (subject != null) {
            return providerName + ":" + subject;
        }
        return (federatedLogins.checked() ? NAMES_NO_USER : "") + providerName + ":" + loginValue;
    }

    /** The user a login names, null for a token that names none. */
    private String subjectOf(String provider, String token) {
        JsonNode payload = claims(provider, token);
        String sub = payload == null ? null : JsonNodes.asText(payload.path("sub"), null);
        return sub != null && !sub.isBlank() ? sub : null;
    }

    /** What a login says of its user: a verified SAML assertion's attributes, or a token's claims as they are. */
    private JsonNode claims(String provider, String token) {
        return isSamlProvider(provider)
                ? federatedLogins.samlLogin(provider, token).map(SamlLogin::claims).orElse(null)
                : readableClaims(token);
    }

    /** Whether a login is keyed by the ARN of a SAML provider, as the logins of one are. */
    private static boolean isSamlProvider(String provider) {
        return AwsArnUtils.isArnFor(provider, "iam", "saml-provider");
    }

    // The claim set of a compact JWS, read without its signature; null for a value that is not one.
    private JsonNode readableClaims(String token) {
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty()) {
            return null;
        }
        try {
            JsonNode payload = objectMapper.readTree(Base64Url.decode(parts[1]));
            return payload != null && payload.isObject() ? payload : null;
        } catch (IllegalArgumentException | JacksonException ignored) {
            // An opaque provider token has no claim set.
            return null;
        }
    }

    // Whether a compact JWS carries a signature: an alg other than none, and a signature part.
    private boolean signed(String token) {
        String[] parts = token.split("\\.", -1);
        try {
            JsonNode header = objectMapper.readTree(Base64Url.decode(parts[0]));
            String alg = header != null && header.isObject() ? JsonNodes.asText(header.path("alg"), null) : null;
            return alg != null && !alg.isBlank() && !"none".equalsIgnoreCase(alg) && !parts[2].isEmpty();
        } catch (IllegalArgumentException | JacksonException e) {
            return false;
        }
    }

    private boolean ensureSigningKeys(IdentityPool pool) {
        if (pool.getSigningKeyId() != null && !pool.getSigningKeyId().isBlank()
                && pool.getSigningPublicKey() != null && !pool.getSigningPublicKey().isBlank()
                && pool.getSigningPrivateKey() != null && !pool.getSigningPrivateKey().isBlank()) {
            return false;
        }
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair keyPair = generator.generateKeyPair();
            pool.setSigningKeyId(pool.getIdentityPoolId() + ":1");
            pool.setSigningPublicKey(Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded()));
            pool.setSigningPrivateKey(Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded()));
            return true;
        } catch (Exception e) {
            throw new RuntimeException("Failed to generate Cognito Identity RSA signing keypair", e);
        }
    }

    private String buildOpenIdToken(IdentityPool pool, String identityId, List<String> authentication,
                                    Map<String, String> principalTags, long durationSeconds, String region) {
        long iat = Instant.now().getEpochSecond();
        long exp = iat + durationSeconds;

        ObjectNode header = objectMapper.createObjectNode();
        header.put("alg", "RS512");
        header.put("typ", "JWT");
        header.put("kid", pool.getSigningKeyId());

        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("sub", identityId);
        payload.put("aud", pool.getIdentityPoolId());
        ArrayNode amr = payload.putArray("amr");
        authentication.forEach(amr::add);
        payload.put("iss", issuerForRegion(region));
        payload.put("exp", exp);
        payload.put("iat", iat);
        if (principalTags != null && !principalTags.isEmpty()) {
            ObjectNode awsTags = payload.putObject(AWS_TAGS_CLAIM);
            ObjectNode principalTagsNode = awsTags.putObject("principal_tags");
            for (Map.Entry<String, String> entry : principalTags.entrySet()) {
                principalTagsNode.putArray(entry.getKey()).add(entry.getValue());
            }
        }

        try {
            byte[] privateKeyBytes = Base64.getDecoder().decode(pool.getSigningPrivateKey());
            PrivateKey privateKey = KeyFactory.getInstance("RSA")
                    .generatePrivate(new PKCS8EncodedKeySpec(privateKeyBytes));
            return CompactJws.sign(
                    objectMapper.writeValueAsBytes(header),
                    objectMapper.writeValueAsBytes(payload),
                    privateKey,
                    "SHA512withRSA");
        } catch (Exception e) {
            throw new RuntimeException("Failed to sign Cognito Identity OpenID token", e);
        }
    }

    private void validatePoolConfiguration(IdentityPool spec) {
        String name = spec.getIdentityPoolName();
        if (name == null || name.isBlank() || name.length() > 128 || !IDENTITY_POOL_NAME.matcher(name).matches()) {
            throw new AwsException("InvalidParameterException",
                    "IdentityPoolName must be 1-128 characters matching [\\w\\s+=,.@-]+.", 400);
        }
        String developerProviderName = spec.getDeveloperProviderName();
        if (developerProviderName != null
                && (developerProviderName.length() > 128
                    || !DEVELOPER_PROVIDER_NAME.matcher(developerProviderName).matches())) {
            throw new AwsException("InvalidParameterException",
                    "DeveloperProviderName must be 1-128 characters matching [\\w._-]+.", 400);
        }
    }

    private void validateRoleMappings(JsonNode roleMappings) {
        if (roleMappings == null || !roleMappings.isObject()) {
            return;
        }
        roleMappings.properties().iterator().forEachRemaining(entry -> {
            JsonNode mapping = entry.getValue();
            String type = JsonNodes.asText(mapping.path("Type"), null);
            if (type == null || !ROLE_MAPPING_TYPES.contains(type)) {
                throw new AwsException("InvalidParameterException",
                        "RoleMapping Type for '" + entry.getKey() + "' must be one of Token, Rules.", 400);
            }
            if ("Rules".equals(type)) {
                JsonNode rules = mapping.path("RulesConfiguration").path("Rules");
                if (!rules.isArray() || rules.isEmpty()) {
                    throw new AwsException("InvalidParameterException",
                            "RuleConfiguration is required for Rules", 400);
                }
            }
            // "If you specify Token or Rules as the Type, AmbiguousRoleResolution is required."
            if (JsonNodes.asText(mapping.path("AmbiguousRoleResolution"), "").isEmpty()) {
                throw new AwsException("InvalidParameterException",
                        "AmbiguousRoleResolution must be specified for " + type, 400);
            }
        });
    }

    private void requireIdentityPoolId(String identityPoolId) {
        if (identityPoolId == null || identityPoolId.isBlank()) {
            throw new AwsException("InvalidParameterException", "IdentityPoolId is required.", 400);
        }
    }

    private IdentityPool findByArn(String resourceArn, String region) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceArn);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", "Invalid ResourceArn: " + resourceArn, 400);
        }
        if (!"cognito-identity".equals(arn.service()) || !arn.resource().startsWith(ARN_RESOURCE_PREFIX)) {
            throw new AwsException("InvalidParameterException", "Invalid ResourceArn: " + resourceArn, 400);
        }
        String identityPoolId = arn.resource().substring(ARN_RESOURCE_PREFIX.length());
        String arnRegion = arn.region().isEmpty() ? region : arn.region();
        return pools.get(storageKey(arnRegion, identityPoolId))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "IdentityPool '" + identityPoolId + "' not found.", 400));
    }

    private int parseToken(String nextToken) {
        if (nextToken == null || nextToken.isBlank()) {
            return 0;
        }
        try {
            int offset = Integer.parseInt(nextToken);
            if (offset < 0) {
                throw new NumberFormatException(nextToken);
            }
            return offset;
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterException", "Invalid NextToken: " + nextToken, 400);
        }
    }

    private String storageKey(String region, String identityPoolId) {
        return region + "::" + identityPoolId;
    }

    private String storageKey(IdentityPool pool) {
        return storageKey(AwsArnUtils.parse(pool.getArn()).region(), pool.getIdentityPoolId());
    }
}
