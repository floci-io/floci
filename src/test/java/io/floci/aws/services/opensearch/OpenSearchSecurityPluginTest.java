package io.floci.aws.services.opensearch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.opensearch.model.AdvancedSecurityOptions;
import io.floci.aws.services.opensearch.model.Domain;
import org.bouncycastle.crypto.generators.OpenBSDBCrypt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OpenSearchSecurityPluginTest {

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
    void onlyAnOptedInOpenSearchDomainWithAnInternalMasterUserAsksForThePlugin() {
        assertTrue(OpenSearchSecurityPlugin.requested(fineGrainedDomain(), config));

        Domain elasticsearch = fineGrainedDomain();
        elasticsearch.setEngineVersion("Elasticsearch_7.10");
        Domain disabled = fineGrainedDomain();
        disabled.getAdvancedSecurityOptions().setEnabled(false);
        Domain iamMaster = fineGrainedDomain();
        iamMaster.getAdvancedSecurityOptions().setInternalUserDatabaseEnabled(false);
        Domain unnamedMaster = fineGrainedDomain();
        unnamedMaster.getAdvancedSecurityOptions().getMasterUserOptions().setMasterUserName(" ");
        Domain noOptions = fineGrainedDomain();
        noOptions.setAdvancedSecurityOptions(null);
        for (Domain domain : List.of(elasticsearch, disabled, iamMaster, unnamedMaster, noOptions)) {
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
    void theFirstStartAuthenticatesOnlyTheInternalUsersWithTheMasterUserMappedAsAwsMapsIt() {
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
