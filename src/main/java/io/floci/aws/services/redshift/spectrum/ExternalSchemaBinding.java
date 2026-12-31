package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.redshift.proxy.RedshiftRoleAccess;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * An external schema over a Glue database.
 *
 * @param iamRoleArn the role, or comma-separated chain of roles, that reads the data
 * @param catalogRoleArn the role or chain that reads the Data Catalog; null when the schema names none, which leaves it
 *                       to {@code iamRoleArn}, and for a schema stored before it was kept
 */
@RegisterForReflection
public record ExternalSchemaBinding(String accountId, String clusterKey, String databaseName,
                                   String schemaName, String glueDatabase, String iamRoleArn, String catalogRoleArn)
        implements SchemaBinding {
    public ExternalSchemaBinding {
        SchemaBinding.require(accountId, "accountId");
        SchemaBinding.require(clusterKey, "clusterKey");
        SchemaBinding.require(databaseName, "databaseName");
        SchemaBinding.require(schemaName, "schemaName");
        SchemaBinding.require(glueDatabase, "glueDatabase");
        SchemaBinding.require(iamRoleArn, "iamRoleArn");
    }

    /** A schema that names no {@code CATALOG_ROLE}. */
    public ExternalSchemaBinding(String accountId, String clusterKey, String databaseName, String schemaName,
                                 String glueDatabase, String iamRoleArn) {
        this(accountId, clusterKey, databaseName, schemaName, glueDatabase, iamRoleArn, null);
    }

    public ExternalSchemaBinding withDatabaseName(String newDatabaseName) {
        return new ExternalSchemaBinding(accountId, clusterKey, newDatabaseName, schemaName, glueDatabase, iamRoleArn,
                catalogRoleArn);
    }

    /** The role, or chain of roles, the Data Catalog is read as. */
    public String catalogAccessRoleArn() {
        return catalogRoleArn != null ? catalogRoleArn : iamRoleArn;
    }

    /** The account whose Data Catalog holds the Glue database: that of the last role the catalog is read as. */
    public String catalogAccountId() {
        String lastRole = RedshiftRoleAccess.RoleChain.terminalRoleArn(catalogAccessRoleArn());
        if (!AwsArnUtils.isArn(lastRole)) {
            return accountId;
        }
        String roleAccount = AwsArnUtils.parse(lastRole).accountId();
        return roleAccount.isBlank() ? accountId : roleAccount;
    }
}
