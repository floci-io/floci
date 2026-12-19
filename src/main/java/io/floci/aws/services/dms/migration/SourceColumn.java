package io.floci.aws.services.dms.migration;

/**
 * A column of a source table.
 *
 * @param sourceType         the source engine's name for the column's type, which decides how its value is read:
 *                           PostgreSQL's base {@code typname}, or MySQL's {@code DATA_TYPE}
 * @param primaryKeyPosition the column's 1-based place in the primary key, or 0 when it is not part of it
 */
public record SourceColumn(String name, String sourceType, DmsDataType type, boolean nullable,
                           int primaryKeyPosition) {
}
