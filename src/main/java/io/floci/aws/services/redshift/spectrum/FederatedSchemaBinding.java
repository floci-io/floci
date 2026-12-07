package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.AwsArnUtils;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * An external schema over an RDS or Aurora database, read through a federated query. It is kept apart from
 * {@link ExternalSchemaBinding} because it has no Glue database. {@code federatedSchema} is the source schema on
 * PostgreSQL and null on MySQL, which has none.
 */
@RegisterForReflection
public record FederatedSchemaBinding(String accountId, String clusterKey, String databaseName, String schemaName,
                                     FederatedEngine engine, String federatedDatabase, String federatedSchema,
                                     String uri, int port, String iamRoleArn, String secretArn)
        implements SchemaBinding {
    public FederatedSchemaBinding {
        SchemaBinding.require(accountId, "accountId");
        SchemaBinding.require(clusterKey, "clusterKey");
        SchemaBinding.require(databaseName, "databaseName");
        SchemaBinding.require(schemaName, "schemaName");
        if (engine == null) {
            throw new IllegalArgumentException("engine is required");
        }
        SchemaBinding.require(federatedDatabase, "federatedDatabase");
        if (engine == FederatedEngine.POSTGRES) {
            SchemaBinding.require(federatedSchema, "federatedSchema");
        } else if (federatedSchema != null) {
            throw new IllegalArgumentException("federatedSchema applies only to PostgreSQL");
        }
        SchemaBinding.require(uri, "uri");
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port must be between 1 and 65535");
        }
        SchemaBinding.require(iamRoleArn, "iamRoleArn");
        if (!isSecretArn(secretArn)) {
            throw new IllegalArgumentException("secretArn must be the ARN of a Secrets Manager secret");
        }
    }

    public FederatedSchemaBinding withDatabaseName(String newDatabaseName) {
        return new FederatedSchemaBinding(accountId, clusterKey, newDatabaseName, schemaName, engine,
                federatedDatabase, federatedSchema, uri, port, iamRoleArn, secretArn);
    }

    /** {@code arn:<partition>:secretsmanager:<region>:<account>:secret:<name>}, in any partition. */
    static boolean isSecretArn(String value) {
        return AwsArnUtils.resourceIfArnFor(value, "secretsmanager")
                .filter(resource -> resource.startsWith("secret:") && resource.length() > "secret:".length())
                .isPresent();
    }
}
