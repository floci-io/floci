package io.floci.aws.services.wafv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.wafv2.model.ApiKey;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The API keys of the CAPTCHA JavaScript API. WAF keeps one key for a set of token domains, so asking for the same
 * domains again, in any order, answers the key they already have. A key is random bytes that end in their own digest,
 * so an altered key is told apart from one that was deleted.
 */
@ApplicationScoped
public class WafV2ApiKeyService {

    private static final int MAX_TOKEN_DOMAINS = 5;
    /** WAF refuses a single domain of 253 characters, the longest the model allows, for the size of the key. */
    private static final int MAX_DOMAIN_CHARACTERS = 252;
    private static final int KEY_BYTES = 512;
    private static final int DIGEST_BYTES = 32;
    /** What follows the Base64 text of every key. */
    private static final String KEY_SUFFIX = "_0_1";

    private final StorageBackend<String, ApiKey> keyStore;
    private final WafV2Service wafV2Service;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    @Inject
    public WafV2ApiKeyService(StorageFactory storageFactory, WafV2Service wafV2Service, RegionResolver regionResolver,
                              Clock clock) {
        this.keyStore = storageFactory.create("wafv2", "wafv2-api-keys.json",
                new TypeReference<Map<String, ApiKey>>() {});
        this.wafV2Service = wafV2Service;
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    public synchronized ApiKey create(String scope, List<String> tokenDomains) {
        List<String> domains = List.copyOf(new TreeSet<>(tokenDomains));
        if (domains.size() > MAX_TOKEN_DOMAINS) {
            throw limitExceeded("NUM_TOKEN_DOMAINS_IN_API_KEY");
        }
        for (String domain : domains) {
            if (domain.contains("/") || domain.contains("..") || domain.startsWith(".") || domain.endsWith(".")) {
                throw invalidFormat("TOKEN_DOMAIN", domain);
            }
        }
        if (domains.stream().mapToInt(String::length).sum() > MAX_DOMAIN_CHARACTERS) {
            throw limitExceeded("API_KEY_KMS_DATA_BYTES_LENGTH");
        }
        return list(scope).stream()
                .filter(existing -> existing.tokenDomains().equals(domains))
                .findFirst()
                .orElseGet(() -> {
                    ApiKey created = new ApiKey(newKey(), domains, clock.instant());
                    keyStore.put(prefix(scope) + created.key(), created);
                    return created;
                });
    }

    public ApiKey get(String scope, String key) {
        requireWellFormed(key);
        return keyStore.get(prefix(scope) + key).orElseThrow(WafV2Service::nonexistentItem);
    }

    public synchronized void delete(String scope, String key) {
        get(scope, key);
        keyStore.delete(prefix(scope) + key);
    }

    /** The keys of {@code scope} in the request's Region, oldest first. */
    public List<ApiKey> list(String scope) {
        String prefix = prefix(scope);
        return keyStore.scan(k -> k.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(WafV2ApiKeyService::cursor))
                .toList();
    }

    /** Where a listed key stands: by its creation time, then the key itself. */
    static String cursor(ApiKey apiKey) {
        return "%019d:%s".formatted(apiKey.createdAt().toEpochMilli(), Digests.sha256Hex(apiKey.key()));
    }

    /**
     * The URL of the CAPTCHA script for the account and Region. AWS's own host serves it, for a label that stays the
     * same from call to call; Floci serves no CAPTCHA script.
     */
    public String applicationIntegrationUrl(String scope) {
        String region = wafV2Service.homeRegion(scope, regionResolver.getRegion());
        String label = Digests.sha256Hex(regionResolver.getAccountId() + ":" + region).substring(0, 12);
        return "https://" + label + "." + region + ".captcha-sdk.awswaf.com/" + label + "/";
    }

    /** The error for a value WAF cannot read; {@code field} is null where WAF names none. */
    static AwsException invalidFormat(String field, String parameter) {
        return invalid(field, parameter, "The parameter contains formatting that is not valid.");
    }

    private static AwsException invalid(String field, String parameter, String reason) {
        return WafV2Service.invalidParameter(field, parameter, reason,
                "Error reason: " + reason + ", field: " + field + ", parameter: " + parameter);
    }

    private String prefix(String scope) {
        return wafV2Service.homeRegion(scope, regionResolver.getRegion()) + "::" + scope + ":";
    }

    private String newKey() {
        byte[] body = new byte[KEY_BYTES - DIGEST_BYTES];
        random.nextBytes(body);
        byte[] key = Arrays.copyOf(body, KEY_BYTES);
        System.arraycopy(Digests.sha256(body), 0, key, body.length, DIGEST_BYTES);
        return Base64.getEncoder().encodeToString(key) + KEY_SUFFIX;
    }

    /** Refuses text that has not the form of a key, and, as AWS does in other words, a key that was altered. */
    private static void requireWellFormed(String key) {
        if (!key.endsWith(KEY_SUFFIX)) {
            throw invalidFormat(null, key);
        }
        String encoded = key.substring(0, key.length() - KEY_SUFFIX.length());
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException notBase64) {
            throw invalidFormat(null, key);
        }
        int bodyLength = KEY_BYTES - DIGEST_BYTES;
        if (decoded.length != KEY_BYTES) {
            throw invalidFormat(null, key);
        }
        if (!Base64.getEncoder().encodeToString(decoded).equals(encoded)
                || !MessageDigest.isEqual(Digests.sha256(Arrays.copyOf(decoded, bodyLength)),
                        Arrays.copyOfRange(decoded, bodyLength, KEY_BYTES))) {
            throw invalid(null, key, "Your request in not valid.");
        }
    }

    private static AwsException limitExceeded(String limit) {
        return new AwsException("WAFLimitsExceededException",
                "AWS WAF couldn\u2019t perform the operation because you exceeded your resource limit " + limit, 400);
    }
}
