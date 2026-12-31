package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ExternalSchemaBindingTest {

    private static final String CLUSTER_ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/R";
    private static final String OTHER_ROLE = "arn:aws:iam::111122223333:role/Other";

    @Test
    void aSchemaStoredBeforeCatalogRolesReadsAsHavingNone() {
        ExternalSchemaBinding stored = JacksonConfig.jsonMapper().readValue("""
                {"accountId":"000000000000","clusterKey":"000000000000:c","databaseName":"dev","schemaName":"lake",
                 "glueDatabase":"sales","iamRoleArn":"arn:aws:iam::000000000000:role/R"}""",
                ExternalSchemaBinding.class);

        assertEquals(binding(ROLE, null), stored);
        assertNull(stored.catalogRoleArn());
    }

    @Test
    void theCatalogRoleSurvivesStorageAndARename() {
        ExternalSchemaBinding binding = binding(ROLE, ROLE + "," + OTHER_ROLE);
        String json = JacksonConfig.jsonMapper().writeValueAsString(binding);

        assertEquals(binding, JacksonConfig.jsonMapper().readValue(json, ExternalSchemaBinding.class));
        assertEquals(binding.catalogRoleArn(), binding.withDatabaseName("renamed").catalogRoleArn());
    }

    @Test
    void theCatalogIsTheOneOfTheLastRoleThatReadsIt() {
        assertEquals(CLUSTER_ACCOUNT, binding(ROLE, null).catalogAccountId());
        assertEquals("111122223333", binding(ROLE + "," + OTHER_ROLE, null).catalogAccountId());
        assertEquals("111122223333", binding(ROLE, ROLE + "," + OTHER_ROLE).catalogAccountId());
        assertEquals(CLUSTER_ACCOUNT, binding(ROLE + "," + OTHER_ROLE, ROLE).catalogAccountId());
    }

    @Test
    void aStoredRoleThatIsNotAnArnLeavesTheClustersCatalog() {
        assertEquals(CLUSTER_ACCOUNT, binding("role", null).catalogAccountId());
    }

    private static ExternalSchemaBinding binding(String iamRole, String catalogRole) {
        return new ExternalSchemaBinding(CLUSTER_ACCOUNT, CLUSTER_ACCOUNT + ":c", "dev", "lake", "sales", iamRole,
                catalogRole);
    }
}
