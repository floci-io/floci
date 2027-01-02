package io.floci.aws.services.redshift;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedshiftAuditSqlTest {
    @Test
    void recognizesOnlyStandaloneTruncateStatements() {
        assertTrue(RedshiftAuditSql.isStandaloneTruncate("TRUNCATE TABLE ordinary_table"));
        assertTrue(RedshiftAuditSql.isStandaloneTruncate("/* outer /* nested */ comment */ truncate #stage; -- tail"));
        assertTrue(RedshiftAuditSql.isStandaloneTruncate("TRUNCATE TABLE \"name;with;semicolons\""));
        assertFalse(RedshiftAuditSql.isStandaloneTruncate("SELECT 'TRUNCATE TABLE stage'"));
        assertFalse(RedshiftAuditSql.isStandaloneTruncate("TRUNCATE TABLE stage; SELECT 1"));
        assertFalse(RedshiftAuditSql.isStandaloneTruncate("/* TRUNCATE TABLE stage */"));
    }
}
