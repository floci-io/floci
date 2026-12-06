package io.floci.aws.services.opensearch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.opensearch.model.AdvancedSecurityOptions;
import io.floci.aws.services.opensearch.model.Domain;
import org.bouncycastle.crypto.generators.OpenBSDBCrypt;

import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The OpenSearch Security plugin as a domain with fine-grained access control runs it, when
 * {@code floci.services.opensearch.fine-grained-access-control.enabled} opts in: which domains it applies to, what
 * Floci keeps for it at creation, and the files its container starts from.
 *
 * <p>The container's first start writes the plugin's security index from three files Floci places before it starts.
 * {@code config.yml} authenticates a request by HTTP basic against the internal user database.
 * {@code internal_users.yml} holds only the master user, and {@code roles_mapping.yml} maps it to {@code all_access}
 * and {@code security_manager}, as AWS maps a master user. Later starts find the index and leave it as the domain's
 * own users, roles and role mappings have made it. HTTP stays plain, as the domain's endpoint is.
 */
final class OpenSearchSecurityPlugin {

    /** Where the image reads the plugin's configuration from when it first writes the security index. */
    static final String CONFIG_DIRECTORY = "/usr/share/opensearch/config/opensearch-security";

    /** The plugin's health check, which answers without credentials once the security index is read. */
    static final String HEALTH_PATH = "/_plugins/_security/health";

    // The cost the plugin's own hash tool uses.
    private static final int BCRYPT_COST = 12;
    private static final int SALT_BYTES = 16;

    private OpenSearchSecurityPlugin() {
    }

    /**
     * Whether a domain asks for the plugin: fine-grained access control is opted in, and the domain is an OpenSearch
     * one whose {@code AdvancedSecurityOptions} enable it with an internal master user. Elasticsearch's OSS images
     * carry no Security plugin.
     */
    static boolean requested(Domain domain, EmulatorConfig config) {
        if (!config.services().opensearch().fineGrainedAccessControl().enabled()) {
            return false;
        }
        String engineVersion = domain.getEngineVersion();
        AdvancedSecurityOptions options = domain.getAdvancedSecurityOptions();
        return engineVersion != null && engineVersion.startsWith("OpenSearch_")
                && options != null && options.isEnabled() && options.isInternalUserDatabaseEnabled()
                && options.getMasterUserOptions() != null
                && hasText(options.getMasterUserOptions().getMasterUserName());
    }

    /**
     * Whether a domain's container starts with the plugin: the domain was created, under the opt-in, with what the
     * plugin first starts from. It reads only what the domain kept at creation, so the domain keeps the plugin
     * whatever a later {@code UpdateDomainConfig} says, and when the opt-in is turned off later, as AWS doesn't let
     * fine-grained access control be disabled once enabled. A domain created without the opt-in kept nothing, and
     * runs without the plugin.
     */
    static boolean appliesTo(Domain domain) {
        return domain.getEngineVersion() != null && domain.getEngineVersion().startsWith("OpenSearch_")
                && hasText(domain.getSecurityPluginMasterUser()) && hasText(domain.getMasterUserPasswordHash());
    }

    /** {@code password}'s bcrypt hash, in the {@code $2y$} form the plugin's own hash tool writes. */
    static String hashPassword(String password) {
        byte[] salt = new byte[SALT_BYTES];
        new SecureRandom().nextBytes(salt);
        return OpenBSDBCrypt.generate("2y", password.toCharArray(), salt, BCRYPT_COST);
    }

    /** The files the container's first start writes the security index from, by file name. */
    static Map<String, byte[]> configFiles(Domain domain) {
        String masterUser = domain.getSecurityPluginMasterUser();
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("config.yml", yaml(securityConfig()));
        files.put("internal_users.yml", yaml(internalUsers(masterUser, domain.getMasterUserPasswordHash())));
        files.put("roles_mapping.yml", yaml(rolesMapping(masterUser)));
        return files;
    }

    private static Map<String, Object> securityConfig() {
        Map<String, Object> basic = new LinkedHashMap<>();
        basic.put("http_enabled", true);
        basic.put("transport_enabled", true);
        basic.put("order", 0);
        basic.put("http_authenticator", Map.of("type", "basic", "challenge", true));
        basic.put("authentication_backend", Map.of("type", "intern"));
        return document("config", "config", Map.of("dynamic", Map.of(
                "http", Map.of("anonymous_auth_enabled", false),
                "authc", Map.of("basic_internal_auth_domain", basic))));
    }

    private static Map<String, Object> internalUsers(String masterUser, String passwordHash) {
        return document("internalusers", masterUser, Map.of("hash", passwordHash, "reserved", false));
    }

    private static Map<String, Object> rolesMapping(String masterUser) {
        Map<String, Object> mapping = Map.of("reserved", false, "users", List.of(masterUser));
        Map<String, Object> roles = document("rolesmapping", "all_access", mapping);
        roles.put("security_manager", mapping);
        return roles;
    }

    // A configuration file of the plugin's version 2 format: its _meta, then one entry.
    private static Map<String, Object> document(String type, String key, Object value) {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("_meta", Map.of("type", type, "config_version", 2));
        document.put(key, value);
        return document;
    }

    private static byte[] yaml(Map<String, Object> document) {
        return JacksonConfig.yamlMapperBuilder().build().writeValueAsBytes(document);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
