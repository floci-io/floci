package io.floci.aws.services.opensearch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.CompactJws;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.opensearch.model.AdvancedSecurityOptions;
import io.floci.aws.services.opensearch.model.Domain;
import org.bouncycastle.crypto.generators.OpenBSDBCrypt;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The OpenSearch Security plugin as a domain with fine-grained access control runs it, when
 * {@code floci.services.opensearch.fine-grained-access-control.enabled} opts in: which domains it applies to, what
 * Floci keeps for it at creation, the files its container starts from, and the tokens the domain's SigV4 front hands
 * it.
 *
 * <p>The container's first start writes the plugin's security index from three files Floci places before it starts.
 * {@code config.yml} authenticates a request by a token the domain's SigV4 front signs, naming the IAM identity that
 * signed the request, and, for a domain with an internal master user, by HTTP basic against the internal user
 * database. {@code internal_users.yml} holds the internal master user, if any, and {@code roles_mapping.yml} maps the
 * master, a user name, an IAM user ARN or an IAM role ARN, to {@code all_access} and {@code security_manager}, as AWS
 * maps a master user. Later starts find the index and leave it as the domain's own users, roles and role mappings have
 * made it. HTTP stays plain, as the domain's endpoint is.
 */
final class OpenSearchSecurityPlugin {

    /** Where an image since 2.0 reads the plugin's configuration from when it first writes the security index. */
    static final String CONFIG_DIRECTORY = "/usr/share/opensearch/config/opensearch-security";

    /** Where a 1.x image reads it from: a directory of the plugin's own, which holds the image's demo configuration. */
    static final String CONFIG_DIRECTORY_1X = "/usr/share/opensearch/plugins/opensearch-security/securityconfig";

    /** The plugin's health check, which answers without credentials once the security index is read. */
    static final String HEALTH_PATH = "/_plugins/_security/health";

    // The cost the plugin's own hash tool uses.
    private static final int BCRYPT_COST = 12;
    private static final int SALT_BYTES = 16;
    // HS256 wants a key of at least 256 bits.
    private static final int SIGNING_KEY_BYTES = 32;
    // A token is minted for each request it goes with, so it needs to live only as long as that request takes to reach
    // the node.
    private static final Duration TOKEN_LIFETIME = Duration.ofMinutes(5);
    private static final byte[] TOKEN_HEADER = "{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8);

    private OpenSearchSecurityPlugin() {
    }

    /**
     * Whether a domain asks for the plugin: fine-grained access control is opted in, and the domain is an OpenSearch
     * one whose {@code AdvancedSecurityOptions} enable it, with an internal master user or, without the internal user
     * database, an IAM master ARN. Elasticsearch's OSS images carry no Security plugin.
     */
    static boolean requested(Domain domain, EmulatorConfig config) {
        if (!config.services().opensearch().fineGrainedAccessControl().enabled() || !isOpenSearch(domain)) {
            return false;
        }
        AdvancedSecurityOptions options = domain.getAdvancedSecurityOptions();
        if (options == null || !options.isEnabled() || options.getMasterUserOptions() == null) {
            return false;
        }
        return options.isInternalUserDatabaseEnabled()
                ? hasText(options.getMasterUserOptions().getMasterUserName())
                : hasText(options.getMasterUserOptions().getMasterUserArn());
    }

    /**
     * Whether a domain's container starts with the plugin: the domain was created, under the opt-in, with what the
     * plugin first starts from, an internal master user and its password's hash, or an IAM master ARN and the key its
     * front signs with. It reads only what the domain kept at creation, so the domain keeps the plugin whatever a
     * later {@code UpdateDomainConfig} says, and when the opt-in is turned off later, as AWS doesn't let fine-grained
     * access control be disabled once enabled. A domain created without the opt-in kept nothing, and runs without the
     * plugin.
     */
    static boolean appliesTo(Domain domain) {
        return isOpenSearch(domain)
                && (hasText(domain.getSecurityPluginMasterUser()) && hasText(domain.getMasterUserPasswordHash())
                        || hasText(domain.getSecurityPluginMasterArn())
                                && hasText(domain.getSecurityPluginSigningKey()));
    }

    /**
     * Whether a domain answers on a SigV4 front: its plugin was first written with the key the front signs its tokens
     * with. A domain created before Floci kept such a key runs the plugin with HTTP basic only.
     */
    static boolean hasFront(Domain domain) {
        return appliesTo(domain) && hasText(domain.getSecurityPluginSigningKey());
    }

    /** {@code password}'s bcrypt hash, in the {@code $2y$} form the plugin's own hash tool writes. */
    static String hashPassword(String password) {
        byte[] salt = new byte[SALT_BYTES];
        new SecureRandom().nextBytes(salt);
        return OpenBSDBCrypt.generate("2y", password.toCharArray(), salt, BCRYPT_COST);
    }

    /** A new key for a domain's front to sign its tokens with, base64, as the plugin's configuration takes it. */
    static String newSigningKey() {
        byte[] key = new byte[SIGNING_KEY_BYTES];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    /**
     * The token the domain's front hands the plugin for a request {@code caller} signed, as AWS maps an IAM identity:
     * the user is the principal's ARN, an IAM user's, or for a role's session the role's, and a role's ARN is also
     * its backend role.
     */
    static String token(String signingKey, CallerArns caller, Instant now) {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", caller.principalArn());
        if (CallerArns.TYPE_ASSUMED_ROLE.equals(caller.principalType())) {
            claims.put("roles", List.of(caller.principalArn()));
        }
        claims.put("iat", now.getEpochSecond());
        claims.put("exp", now.plus(TOKEN_LIFETIME).getEpochSecond());
        // The plugin verifies with the key its configuration holds base64, decoded.
        return CompactJws.signWithSecret(TOKEN_HEADER, JacksonConfig.jsonMapper().writeValueAsBytes(claims),
                Base64.getDecoder().decode(signingKey), "HmacSHA256");
    }

    /** The files the container's first start writes the security index from, by file name. */
    static Map<String, byte[]> configFiles(Domain domain) {
        String masterUser = domain.getSecurityPluginMasterUser();
        boolean internal = hasText(masterUser) && hasText(domain.getMasterUserPasswordHash());
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("config.yml", yaml(securityConfig(domain.getSecurityPluginSigningKey(), internal)));
        files.put("internal_users.yml", yaml(internal
                ? document("internalusers", masterUser, Map.of("hash", domain.getMasterUserPasswordHash(),
                        "reserved", false))
                : document("internalusers")));
        files.put("roles_mapping.yml", yaml(rolesMapping(domain, internal)));
        return files;
    }

    private static Map<String, Object> securityConfig(String signingKey, boolean internal) {
        Map<String, Object> domains = new LinkedHashMap<>();
        if (hasText(signingKey)) {
            Map<String, Object> jwt = new LinkedHashMap<>();
            jwt.put("http_enabled", true);
            jwt.put("transport_enabled", false);
            jwt.put("order", 0);
            // No challenge: a request without a token goes on to HTTP basic.
            jwt.put("http_authenticator", Map.of("type", "jwt", "challenge", false, "config", Map.of(
                    "signing_key", signingKey,
                    "jwt_header", "Authorization",
                    "subject_key", "sub",
                    "roles_key", "roles")));
            jwt.put("authentication_backend", Map.of("type", "noop"));
            domains.put("jwt_auth_domain", jwt);
        }
        if (internal) {
            Map<String, Object> basic = new LinkedHashMap<>();
            basic.put("http_enabled", true);
            basic.put("transport_enabled", true);
            basic.put("order", domains.size());
            basic.put("http_authenticator", Map.of("type", "basic", "challenge", true));
            basic.put("authentication_backend", Map.of("type", "intern"));
            domains.put("basic_internal_auth_domain", basic);
        }
        return document("config", "config", Map.of("dynamic", Map.of(
                "http", Map.of("anonymous_auth_enabled", false),
                "authc", domains)));
    }

    // The master as AWS maps one: an internal user or an IAM user by name, an IAM role as a backend role.
    private static Map<String, Object> rolesMapping(Domain domain, boolean internal) {
        Map<String, Object> mapping = new LinkedHashMap<>();
        mapping.put("reserved", false);
        String masterArn = domain.getSecurityPluginMasterArn();
        if (internal) {
            mapping.put("users", List.of(domain.getSecurityPluginMasterUser()));
        } else if (isRoleArn(masterArn)) {
            mapping.put("backend_roles", List.of(masterArn));
        } else {
            mapping.put("users", List.of(masterArn));
        }
        Map<String, Object> roles = document("rolesmapping", "all_access", mapping);
        roles.put("security_manager", mapping);
        return roles;
    }

    private static boolean isRoleArn(String arn) {
        try {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            return "iam".equals(parsed.service()) && parsed.resource().startsWith("role/");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // A configuration file of the plugin's version 2 format: its _meta, then one entry.
    private static Map<String, Object> document(String type, String key, Object value) {
        Map<String, Object> document = document(type);
        document.put(key, value);
        return document;
    }

    private static Map<String, Object> document(String type) {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("_meta", Map.of("type", type, "config_version", 2));
        return document;
    }

    private static byte[] yaml(Map<String, Object> document) {
        return JacksonConfig.yamlMapperBuilder().build().writeValueAsBytes(document);
    }

    private static boolean isOpenSearch(Domain domain) {
        return domain.getEngineVersion() != null && domain.getEngineVersion().startsWith("OpenSearch_");
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
