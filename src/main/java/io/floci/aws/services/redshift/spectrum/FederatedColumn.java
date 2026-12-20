package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.PostgresWire;

/**
 * A source column of a federated table mapped to its Amazon Redshift type. {@code selectExpression} is the
 * source-dialect expression that reads the column, and {@code readAsText} is true when that expression
 * converts the value to text on the source rather than reading it natively.
 */
record FederatedColumn(String name, String redshiftType, String selectExpression, boolean readAsText,
                       boolean nullable) {

    String columnDefinition() {
        return PostgresWire.quoteIdentifier(name) + " " + redshiftType;
    }
}
