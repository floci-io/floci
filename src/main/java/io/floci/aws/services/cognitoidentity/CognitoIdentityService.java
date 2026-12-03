package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.CompactJws;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cognitoidentity.model.CognitoIdentityProvider;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import io.floci.aws.services.cognitoidentity.model.PrincipalTagAttributeMap;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Amazon Cognito Identity (federated identity pools) management plane.
 *
 * <p>Pool ids follow the AWS format {@code <region>:<uuid>} and pool ARNs the documented
 * {@code arn:aws:cognito-identity:<region>:<account>:identitypool/<poolId>} form, so a caller
 * that parses either gets the same structure it would from AWS.
 */
@ApplicationScoped
public class CognitoIdentityService implements StoredResourceArns {

    private static final Logger LOG = Logger.getLogger(CognitoIdentityService.class);

    private static final Pattern IDENTITY_POOL_NAME = Pattern.compile("[\\w\\s+=,.@-]+");
    private static final Pattern DEVELOPER_PROVIDER_NAME = Pattern.compile("[\\w._-]+");
    private static final Pattern IDENTITY_ID = Pattern.compile("[\\w-]+:[0-9a-f-]+");
    private static final Set<String> ROLE_TYPES = Set.of("authenticated", "unauthenticated");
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
    private static final String ARN_RESOURCE_PREFIX = "identitypool/";
    private static final String AWS_TAGS_CLAIM = "https://aws.amazon.com/tags";
    private static final int MAX_LIST_RESULTS = 60;
    private static final int MAX_LOGINS = 10;
    private static final int MAX_LOGIN_PROVIDER_LENGTH = 128;
    private static final int MAX_LOGIN_TOKEN_LENGTH = 50000;
    private static final int MAX_PRINCIPAL_TAGS = 50;
    private static final int MAX_PRINCIPAL_TAG_KEY_LENGTH = 128;
    private static final int MAX_PRINCIPAL_TAG_VALUE_LENGTH = 256;
    private static final long MIN_TOKEN_DURATION_SECONDS = 1L;
    private static final long MAX_TOKEN_DURATION_SECONDS = 86400L;
    private static final long DEFAULT_TOKEN_DURATION_SECONDS = 900L;

    private final StorageBackend<String, IdentityPool> pools;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public CognitoIdentityService(StorageFactory storageFactory, RegionResolver regionResolver,
                                  ObjectMapper objectMapper) {
        this.pools = storageFactory.create("cognitoidentity", "cognitoidentity-pools.json",
                new TypeReference<Map<String, IdentityPool>>() {});
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    // ──────────────────────────── Identity pools ────────────────────────────

    public IdentityPool createIdentityPool(IdentityPool spec, String region) {
        validatePoolConfiguration(spec);

        String identityPoolId = region + ":" + UUID.randomUUID();
        spec.setIdentityPoolId(identityPoolId);
        spec.setArn(regionResolver.buildArn("cognito-identity", region, ARN_RESOURCE_PREFIX + identityPoolId));
        spec.setAccountId(regionResolver.getAccountId());
        spec.setCreatedAt(Instant.now());

        pools.put(storageKey(region, identityPoolId), spec);
        LOG.infov("Created Cognito identity pool: {0}", identityPoolId);
        return spec;
    }

    public IdentityPool describeIdentityPool(String identityPoolId, String region) {
        requireIdentityPoolId(identityPoolId);
        return pools.get(storageKey(region, identityPoolId))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "IdentityPool '" + identityPoolId + "' not found.", 404));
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
        describeIdentityPool(identityPoolId, region);
        pools.delete(storageKey(region, identityPoolId));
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
        attributeMap.setPrincipalTags(principalTags != null ? new LinkedHashMap<>(principalTags) : new LinkedHashMap<>());

        pool.getPrincipalTagAttributeMaps().put(identityProviderName, attributeMap);
        pools.put(storageKey(region, identityPoolId), pool);
        return attributeMap;
    }

    /**
     * A provider with no attribute map is not an error in AWS. The read returns the provider
     * with an empty map, so an unset provider yields defaults rather than a not-found.
     */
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
        PrincipalTagAttributeMap empty = new PrincipalTagAttributeMap();
        empty.setIdentityProviderName(identityProviderName);
        return empty;
    }

    // ──────────────────────── Developer OpenID tokens ────────────────────────

    public synchronized DeveloperOpenIdToken getOpenIdTokenForDeveloperIdentity(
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
            if (!developerIdentities.containsValue(requestedIdentityId)) {
                throw new AwsException("ResourceNotFoundException",
                        "Identity '" + requestedIdentityId + "' not found.", 404);
            }
            if (existingIdentityId != null && !existingIdentityId.equals(requestedIdentityId)) {
                throw new AwsException("DeveloperUserAlreadyRegisteredException",
                        "Developer user identifier '" + developerUserIdentifier
                                + "' is already registered with another identity.", 400);
            }
            identityId = requestedIdentityId;
        } else {
            identityId = existingIdentityId;
            if (identityId == null) {
                identityId = region + ":" + UUID.randomUUID();
            }
        }

        Map<String, String> loginKeys = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : logins.entrySet()) {
            String loginKey = loginStorageKey(entry.getKey(), entry.getValue(), developerProviderName);
            loginKeys.put(entry.getKey(), loginKey);
            String mapped = developerIdentities.get(loginKey);
            if (mapped != null && !mapped.equals(identityId)) {
                if (entry.getKey().equals(developerProviderName)) {
                    throw new AwsException("DeveloperUserAlreadyRegisteredException",
                            "Login '" + entry.getKey() + "' is already registered with another identity.", 400);
                }
                throw new AwsException("ResourceConflictException",
                        "Login '" + entry.getKey() + "' is already linked to another identity.", 400);
            }
        }

        if (ensureSigningKeys(pool)) {
            poolModified = true;
        }
        for (String loginKey : loginKeys.values()) {
            if (!identityId.equals(developerIdentities.get(loginKey))) {
                developerIdentities.put(loginKey, identityId);
                poolModified = true;
            }
        }
        if (poolModified) {
            pools.put(storageKey(region, identityPoolId), pool);
        }

        String token = buildOpenIdToken(pool, identityId, developerProviderName, developerUserIdentifier,
                principalTags, duration, region);
        return new DeveloperOpenIdToken(identityId, token);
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
                result.add(new SigningKeyView(pool.getSigningKeyId(), parsePublicKey(pool.getSigningPublicKey())));
            }
        }
        return result;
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

    /** Result of {@code GetOpenIdTokenForDeveloperIdentity}: the resolved identity id and signed OIDC JWT. */
    public record DeveloperOpenIdToken(String identityId, String token) {}

    public record SigningKeyView(String keyId, RSAPublicKey publicKey) {}

    private boolean isConfiguredLoginProvider(IdentityPool pool, String providerKey) {
        if (pool.getSupportedLoginProviders().containsKey(providerKey)) {
            return true;
        }
        for (CognitoIdentityProvider provider : pool.getCognitoIdentityProviders()) {
            if (providerKey.equals(provider.getProviderName())) {
                return true;
            }
        }
        for (String oidcArn : pool.getOpenIdConnectProviderArns()) {
            if (!AwsArnUtils.isArn(oidcArn)) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(oidcArn);
            if (parsed.resource().startsWith("oidc-provider/")) {
                String providerUrl = parsed.resource().substring("oidc-provider/".length());
                if (providerKey.equals(providerUrl)) {
                    return true;
                }
            }
        }
        return pool.getSamlProviderArns().contains(providerKey);
    }

    private String loginStorageKey(String providerName, String loginValue, String developerProviderName) {
        if (providerName.equals(developerProviderName)) {
            return providerName + ":" + loginValue;
        }
        String subject = extractJwtSubject(loginValue);
        return providerName + ":" + (subject != null ? subject : loginValue);
    }

    private String extractJwtSubject(String token) {
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty()) {
            return null;
        }
        try {
            JsonNode payload = objectMapper.readTree(Base64Url.decode(parts[1]));
            if (payload != null && payload.isObject()) {
                String sub = JsonNodes.asText(payload.path("sub"), null);
                if (sub != null && !sub.isBlank()) {
                    return sub;
                }
            }
        } catch (IllegalArgumentException | JacksonException ignored) {
            // Non-JWT provider tokens (such as opaque or SAML values) fall back to the raw token.
        }
        return null;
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

    private String buildOpenIdToken(IdentityPool pool, String identityId, String developerProviderName,
                                    String developerUserIdentifier, Map<String, String> principalTags,
                                    long durationSeconds, String region) {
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
        amr.add("authenticated");
        amr.add(developerProviderName);
        amr.add(developerProviderName + ":" + pool.getIdentityPoolId() + ":" + developerUserIdentifier);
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
                            "RoleMapping '" + entry.getKey() + "' of type Rules requires RulesConfiguration.Rules.",
                            400);
                }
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
                        "IdentityPool '" + identityPoolId + "' not found.", 404));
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
