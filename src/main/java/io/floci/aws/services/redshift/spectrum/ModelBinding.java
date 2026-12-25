package io.floci.aws.services.redshift.spectrum;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * A Redshift ML BYOM remote-inference model created with {@code CREATE MODEL ... FUNCTION ... SAGEMAKER ...}.
 * The backend holds a plpgsql stub function of the same signature and a row in {@code SVV_ML_MODEL_INFO}; this
 * binding keeps the endpoint, role, and batch settings PostgreSQL has no place for.
 */
@RegisterForReflection
public record ModelBinding(String accountId, String clusterKey, String databaseName, String schemaName,
                           String modelName, String functionName, List<String> argumentTypes, String returnType,
                           String endpointName, String endpointModelName, String iamRoleArn, int maxBatchRows,
                           String owner, String createdAt) implements SchemaBinding {

    public ModelBinding {
        SchemaBinding.require(accountId, "accountId");
        SchemaBinding.require(clusterKey, "clusterKey");
        SchemaBinding.require(databaseName, "databaseName");
        SchemaBinding.require(schemaName, "schemaName");
        SchemaBinding.require(modelName, "modelName");
        SchemaBinding.require(functionName, "functionName");
        SchemaBinding.require(returnType, "returnType");
        SchemaBinding.require(endpointName, "endpointName");
        SchemaBinding.require(iamRoleArn, "iamRoleArn");
        SchemaBinding.require(owner, "owner");
        SchemaBinding.require(createdAt, "createdAt");
        if (maxBatchRows < 1) {
            throw new IllegalArgumentException("maxBatchRows must be at least 1");
        }
        argumentTypes = List.copyOf(argumentTypes);
    }

    @Override
    public String bindingName() {
        return modelKey(schemaName, modelName);
    }

    /** Signature key matching {@link ExternalFunctionBinding#nameOf} for the model's prediction function. */
    public String functionSignatureKey() {
        return ExternalFunctionBinding.nameOf(schemaName, functionName, argumentTypes);
    }

    /** Length-prefixed key so quoted names containing dots or delimiters cannot collide. */
    public static String modelKey(String schemaName, String modelName) {
        return part(schemaName) + part(modelName);
    }

    private static String part(String value) {
        return value.length() + ":" + value + ";";
    }

    public ModelBinding withDatabaseName(String newDatabaseName) {
        return new ModelBinding(accountId, clusterKey, newDatabaseName, schemaName, modelName, functionName,
                argumentTypes, returnType, endpointName, endpointModelName, iamRoleArn, maxBatchRows, owner,
                createdAt);
    }
}
