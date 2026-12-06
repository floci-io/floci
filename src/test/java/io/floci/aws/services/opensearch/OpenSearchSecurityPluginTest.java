package io.floci.aws.services.opensearch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.opensearch.model.AdvancedSecurityOptions;
import io.floci.aws.services.opensearch.model.Domain;
import org.bouncycastle.crypto.generators.OpenBSDBCrypt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OpenSearchSecurityPluginTest {

    private static final String USER_ARN = "arn:aws:iam::123456789012:user/ops/alice";
    private static final String ROLE_ARN = "arn:aws:iam::123456789012:role/service/LambdaRole";
    private static final String KEY = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef"
            .getBytes(StandardCharsets.US_ASCII));

    private EmulatorConfig config;
    private EmulatorConfig.OpenSearchServiceConfig.FineGrainedAccessControlConfig fineGrainedAccessControl;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.OpenSearchServiceConfig opensearch = mock(EmulatorConfig.OpenSearchServiceConfig.class);
        fineGrainedAccessControl = mock(EmulatorConfig.OpenSearchServiceConfig.FineGrainedAccessControlConfig.class);
        when(config.services()).thenReturn(services);
        when(services.opensearch()).thenReturn(opensearch);
        when(opensearch.fineGrainedAccessControl()).thenReturn(fineGrainedAccessControl);
        when(fineGrainedAccessControl.enabled()).thenReturn(true);
    }

    @Test
    void onlyAnOptedInOpenSearchDomainWithAMasterUserOrAMasterArnAsksForThePlugin() {
        assertTrue(OpenSearchSecurityPlugin.requested(fineGrainedDomain(), config));
        assertTrue(OpenSearchSecurityPlugin.requested(iamMasterDomain(ROLE_ARN), config));

        Domain elasticsearch = fineGrainedDomain();
        elasticsearch.setEngineVersion("Elasticsearch_7.10");
        Domain disabled = fineGrainedDomain();
        disabled.getAdvancedSecurityOptions().setEnabled(false);
        Domain nameWithoutUserDatabase = fineGrainedDomain();
        nameWithoutUserDatabase.getAdvancedSecurityOptions().setInternalUserDatabaseEnabled(false);
        Domain unnamedMaster = fineGrainedDomain();
        unnamedMaster.getAdvancedSecurityOptions().getMasterUserOptions().setMasterUserName(" ");
        Domain arnWithUserDatabase = iamMasterDomain(ROLE_ARN);
        arnWithUserDatabase.getAdvancedSecurityOptions().setInternalUserDatabaseEnabled(true);
        Domain noOptions = fineGrainedDomain();
        noOptions.setAdvancedSecurityOptions(null);
        for (Domain domain : List.of(elasticsearch, disabled, nameWithoutUserDatabase, unnamedMaster,
                arnWithUserDatabase, noOptions)) {
            assertFalse(OpenSearchSecurityPlugin.requested(domain, config));
        }

        when(fineGrainedAccessControl.enabled()).thenReturn(false);
        assertFalse(OpenSearchSecurityPlugin.requested(fineGrainedDomain(), config), "the opt-in is off");
    }

    @Test
    void aDomainCreatedWithoutTheMasterPasswordHashKeepsRunningWithoutThePlugin() {
        Domain domain = fineGrainedDomain();
        assertTrue(OpenSearchSecurityPlugin.appliesTo(domain));

        domain.setMasterUserPasswordHash(null);
        assertFalse(OpenSearchSecurityPlugin.appliesTo(domain));
        Domain masterless = fineGrainedDomain();
        masterless.setSecurityPluginMasterUser(null);
        assertFalse(OpenSearchSecurityPlugin.appliesTo(masterless));
    }

    @Test
    void anIamMasterDomainRunsThePluginOnlyWithTheKeyItsFrontSignsWith() {
        Domain domain = iamMasterDomain(ROLE_ARN);
        assertTrue(OpenSearchSecurityPlugin.appliesTo(domain));
        assertTrue(OpenSearchSecurityPlugin.hasFront(domain));

        domain.setSecurityPluginSigningKey(null);
        assertFalse(OpenSearchSecurityPlugin.appliesTo(domain), "no user database and no token: nothing to log in");
    }

    @Test
    void onlyADomainKeptWithASigningKeyHasAFront() {
        Domain withoutKey = fineGrainedDomain();
        assertFalse(OpenSearchSecurityPlugin.hasFront(withoutKey), "kept before Floci kept a key: HTTP basic only");

        Domain withKey = fineGrainedDomain();
        withKey.setSecurityPluginSigningKey(KEY);
        assertTrue(OpenSearchSecurityPlugin.hasFront(withKey));

        Domain elasticsearch = iamMasterDomain(ROLE_ARN);
        elasticsearch.setEngineVersion("Elasticsearch_7.10");
        assertFalse(OpenSearchSecurityPlugin.hasFront(elasticsearch));
    }

    @Test
    void aNewSigningKeyIsHs256Sized() {
        byte[] key = Base64.getDecoder().decode(OpenSearchSecurityPlugin.newSigningKey());

        assertEquals(32, key.length);
        assertNotEquals(OpenSearchSecurityPlugin.newSigningKey(), OpenSearchSecurityPlugin.newSigningKey());
    }

    @Test
    void aRoleSessionsTokenNamesTheRoleAsUserAndBackendRoleAndIsSignedWithTheDomainsKey() throws Exception {
        Instant now = Instant.parse("2026-12-06T10:00:00Z");
        CallerArns session = new CallerArns("arn:aws:sts::123456789012:assumed-role/LambdaRole/fn", ROLE_ARN,
                CallerArns.TYPE_ASSUMED_ROLE, "AROAEXAMPLE:fn", null, false, Map.of());

        String token = OpenSearchSecurityPlugin.token(KEY, session, now);

        String[] parts = token.split("\\.");
        assertEquals(3, parts.length);
        ObjectMapper json = JacksonConfig.jsonMapper();
        JsonNode header = json.readTree(Base64.getUrlDecoder().decode(parts[0]));
        assertEquals("HS256", header.path("alg").asString());
        assertEquals("JWT", header.path("typ").asString());
        JsonNode claims = json.readTree(Base64.getUrlDecoder().decode(parts[1]));
        assertEquals(ROLE_ARN, claims.path("sub").asString());
        assertEquals(ROLE_ARN, claims.path("roles").path(0).asString());
        assertEquals(1, claims.path("roles").size());
        assertEquals(now.getEpochSecond(), claims.path("iat").asLong());
        assertEquals(now.getEpochSecond() + 300, claims.path("exp").asLong());
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII),
                "HmacSHA256"));
        assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(
                mac.doFinal((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII))), parts[2]);
    }

    @Test
    void anIamUsersTokenNamesTheUserAloneWithNoBackendRole() {
        CallerArns user = new CallerArns(USER_ARN, USER_ARN, CallerArns.TYPE_USER, "AIDAEXAMPLE", "alice", false,
                Map.of());

        String token = OpenSearchSecurityPlugin.token(KEY, user, Instant.parse("2026-12-06T10:00:00Z"));

        JsonNode claims = JacksonConfig.jsonMapper().readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
        assertEquals(USER_ARN, claims.path("sub").asString());
        assertTrue(claims.path("roles").isMissingNode());
    }

    @Test
    void aDomainKeepsThePluginWhateverALaterUpdateOrTheOptInSays() {
        Domain domain = fineGrainedDomain();
        // An update that leaves MasterUserOptions out, or disables what AWS doesn't let be disabled.
        domain.getAdvancedSecurityOptions().setMasterUserOptions(null);
        domain.getAdvancedSecurityOptions().setEnabled(false);
        // And the opt-in turned off after the domain was created.
        when(fineGrainedAccessControl.enabled()).thenReturn(false);

        assertTrue(OpenSearchSecurityPlugin.appliesTo(domain));
        assertTrue(new String(OpenSearchSecurityPlugin.configFiles(domain).get("internal_users.yml"),
                StandardCharsets.UTF_8).contains("master: admin"));
    }

    @Test
    void theMasterPasswordIsKeptAsTheBcryptHashThePluginChecks() {
        String hash = OpenSearchSecurityPlugin.hashPassword("Master-Pass1!");

        assertTrue(hash.startsWith("$2y$12$"), hash);
        assertTrue(OpenBSDBCrypt.checkPassword(hash, "Master-Pass1!".toCharArray()));
        assertFalse(OpenBSDBCrypt.checkPassword(hash, "master-pass1!".toCharArray()));
        assertNotEquals(hash, OpenSearchSecurityPlugin.hashPassword("Master-Pass1!"), "each hash has its own salt");
        // AWS takes master passwords of up to 128 characters; bcrypt reads the first 72 bytes, as the plugin does.
        String longest = "Aa1!".repeat(32);
        assertTrue(OpenBSDBCrypt.checkPassword(OpenSearchSecurityPlugin.hashPassword(longest), longest.toCharArray()));
    }

    @Test
    void aDomainKeptWithoutASigningKeyAuthenticatesOnlyTheInternalUsersWithTheMasterUserMappedAsAwsMapsIt() {
        Map<String, byte[]> files = OpenSearchSecurityPlugin.configFiles(fineGrainedDomain());
        ObjectMapper yaml = JacksonConfig.yamlMapperBuilder().build();

        assertEquals(List.of("config.yml", "internal_users.yml", "roles_mapping.yml"), List.copyOf(files.keySet()));
        JsonNode config = yaml.readTree(files.get("config.yml"));
        assertEquals("config", config.path("_meta").path("type").asString());
        assertEquals(2, config.path("_meta").path("config_version").asInt());
        JsonNode dynamic = config.path("config").path("dynamic");
        assertFalse(dynamic.path("http").path("anonymous_auth_enabled").asBoolean(true));
        assertEquals(List.of("basic_internal_auth_domain"), List.copyOf(dynamic.path("authc").propertyNames()));
        JsonNode basic = dynamic.path("authc").path("basic_internal_auth_domain");
        assertEquals(0, basic.path("order").asInt());
        assertEquals("basic", basic.path("http_authenticator").path("type").asString());
        assertTrue(basic.path("http_authenticator").path("challenge").asBoolean(false));
        assertEquals("intern", basic.path("authentication_backend").path("type").asString());

        JsonNode users = yaml.readTree(files.get("internal_users.yml"));
        assertEquals(List.of("_meta", "master: admin"), List.copyOf(users.propertyNames()));
        assertEquals("internalusers", users.path("_meta").path("type").asString());
        assertEquals("$2y$12$hash", users.path("master: admin").path("hash").asString());

        JsonNode mappings = yaml.readTree(files.get("roles_mapping.yml"));
        assertEquals(List.of("_meta", "all_access", "security_manager"), List.copyOf(mappings.propertyNames()));
        for (String role : List.of("all_access", "security_manager")) {
            assertEquals("master: admin", mappings.path(role).path("users").path(0).asString());
            assertEquals(1, mappings.path(role).path("users").size());
        }
    }

    @Test
    void aDomainWithASigningKeyTakesTheFrontsTokensFirstAndHttpBasicAfter() {
        Domain domain = fineGrainedDomain();
        domain.setSecurityPluginSigningKey(KEY);
        Map<String, byte[]> files = OpenSearchSecurityPlugin.configFiles(domain);
        ObjectMapper yaml = JacksonConfig.yamlMapperBuilder().build();

        JsonNode authc = yaml.readTree(files.get("config.yml")).path("config").path("dynamic").path("authc");
        assertEquals(List.of("jwt_auth_domain", "basic_internal_auth_domain"), List.copyOf(authc.propertyNames()));
        JsonNode jwt = authc.path("jwt_auth_domain");
        assertEquals(0, jwt.path("order").asInt());
        assertTrue(jwt.path("http_enabled").asBoolean(false));
        assertFalse(jwt.path("http_authenticator").path("challenge").asBoolean(true),
                "a request without a token goes on to HTTP basic");
        assertEquals("jwt", jwt.path("http_authenticator").path("type").asString());
        JsonNode jwtConfig = jwt.path("http_authenticator").path("config");
        assertEquals(KEY, jwtConfig.path("signing_key").asString());
        assertEquals("Authorization", jwtConfig.path("jwt_header").asString());
        assertEquals("sub", jwtConfig.path("subject_key").asString());
        assertEquals("roles", jwtConfig.path("roles_key").asString());
        assertEquals("noop", jwt.path("authentication_backend").path("type").asString());
        assertEquals(1, authc.path("basic_internal_auth_domain").path("order").asInt());
        assertEquals("master: admin", yaml.readTree(files.get("roles_mapping.yml")).path("all_access").path("users")
                .path(0).asString());
    }

    @Test
    void anIamRoleMasterIsMappedAsABackendRoleAndAnIamUserMasterAsAUser() {
        ObjectMapper yaml = JacksonConfig.yamlMapperBuilder().build();
        Map<String, byte[]> roleFiles = OpenSearchSecurityPlugin.configFiles(iamMasterDomain(ROLE_ARN));

        JsonNode authc = yaml.readTree(roleFiles.get("config.yml")).path("config").path("dynamic").path("authc");
        assertEquals(List.of("jwt_auth_domain"), List.copyOf(authc.propertyNames()), "no user database to log in to");
        assertEquals(List.of("_meta"), List.copyOf(yaml.readTree(roleFiles.get("internal_users.yml")).propertyNames()));
        JsonNode roleMappings = yaml.readTree(roleFiles.get("roles_mapping.yml"));
        for (String role : List.of("all_access", "security_manager")) {
            assertEquals(ROLE_ARN, roleMappings.path(role).path("backend_roles").path(0).asString());
            assertEquals(1, roleMappings.path(role).path("backend_roles").size());
            assertTrue(roleMappings.path(role).path("users").isMissingNode());
        }

        JsonNode userMappings = yaml.readTree(OpenSearchSecurityPlugin.configFiles(iamMasterDomain(USER_ARN))
                .get("roles_mapping.yml"));
        for (String role : List.of("all_access", "security_manager")) {
            assertEquals(USER_ARN, userMappings.path(role).path("users").path(0).asString());
            assertTrue(userMappings.path(role).path("backend_roles").isMissingNode());
        }
    }

    // An OpenSearch domain with fine-grained access control and an IAM master, created while it was opted in.
    private static Domain iamMasterDomain(String masterArn) {
        AdvancedSecurityOptions.MasterUserOptions master = new AdvancedSecurityOptions.MasterUserOptions();
        master.setMasterUserArn(masterArn);
        AdvancedSecurityOptions options = new AdvancedSecurityOptions();
        options.setEnabled(true);
        options.setInternalUserDatabaseEnabled(false);
        options.setMasterUserOptions(master);
        Domain domain = new Domain();
        domain.setDomainName("secured");
        domain.setEngineVersion("OpenSearch_2.19");
        domain.setAdvancedSecurityOptions(options);
        domain.setSecurityPluginMasterArn(masterArn);
        domain.setSecurityPluginSigningKey(KEY);
        return domain;
    }

    // A master user name YAML would misread unquoted, which the files must carry as written.
    private static Domain fineGrainedDomain() {
        AdvancedSecurityOptions.MasterUserOptions master = new AdvancedSecurityOptions.MasterUserOptions();
        master.setMasterUserName("master: admin");
        AdvancedSecurityOptions options = new AdvancedSecurityOptions();
        options.setEnabled(true);
        options.setInternalUserDatabaseEnabled(true);
        options.setMasterUserOptions(master);
        Domain domain = new Domain();
        domain.setDomainName("secured");
        domain.setEngineVersion("OpenSearch_2.19");
        domain.setAdvancedSecurityOptions(options);
        domain.setSecurityPluginMasterUser("master: admin");
        domain.setMasterUserPasswordHash("$2y$12$hash");
        return domain;
    }
}
