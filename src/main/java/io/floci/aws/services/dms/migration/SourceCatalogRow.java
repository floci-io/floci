package io.floci.aws.services.dms.migration;

/** A row of a source engine's catalog query: one column of a table or view. */
interface SourceCatalogRow {

    String schema();

    String table();

    /** {@code true} when the column belongs to a view rather than a table. */
    boolean view();

    /** The column's 1-based place in its table's primary key, or 0 when it is not part of it. */
    int primaryKeyPosition();
}
