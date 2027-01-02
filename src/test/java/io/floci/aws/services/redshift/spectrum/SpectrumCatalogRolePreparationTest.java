package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SpectrumCatalogRolePreparationTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/R";
    private static final String CATALOG_ROLE =
            "arn:aws:iam::000000000000:role/C,arn:aws:iam::111122223333:role/Catalog";
    private static final String CREATE = "CREATE EXTERNAL SCHEMA shared FROM DATA CATALOG DATABASE 'analytics' "
            + "IAM_ROLE '" + ROLE + "' CATALOG_ROLE '" + CATALOG_ROLE + "'";
    private static final SpectrumSession SESSION = new SpectrumSession("000000000000", "000000000000:c", "dev",
            List.of(ROLE), false);

    private final ExternalCatalogRegistry registry =
            new ExternalCatalogRegistry(AccountAwareStorageBackend.inMemory("000000000000"));
    private final GlueService glue = mock(GlueService.class);
    private final BackendSql backend = mock(BackendSql.class);
    private final SpectrumQueryPreparation preparation = new SpectrumQueryPreparation(registry,
            mock(ExternalTableMaterializer.class), new ExternalStatementParser(), UncheckedGlueCatalog.of(glue),
            mock(ExternalMetadataWriter.class), new ExternalCatalogLocks());

    @BeforeEach
    void setUp() {
        when(backend.permitsCachePublication()).thenReturn(true);
    }

    @Test
    void createSchemaStoresItsCatalogRole() {
        when(glue.getDatabase("analytics")).thenReturn(new Database());

        assertTrue(preparation.prepare(CREATE, SESSION, backend));

        assertEquals(new ExternalSchemaBinding("000000000000", "000000000000:c", "dev", "shared", "analytics", ROLE,
                CATALOG_ROLE), stored().orElseThrow());
    }

    @Test
    void createSchemaWithACatalogRoleNeedsTheDatabaseToExist() {
        when(glue.getDatabase("analytics")).thenThrow(new AwsException("EntityNotFoundException", "gone", 400));

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare(CREATE, SESSION, backend));

        assertEquals("42P01", error.sqlState());
        assertTrue(stored().isEmpty());
    }

    @Test
    void aDataRoleChainIntoAnotherAccountNeedsTheDatabaseToExistThere() {
        when(glue.getDatabase("analytics")).thenThrow(new AwsException("EntityNotFoundException", "gone", 400));
        String chained = "CREATE EXTERNAL SCHEMA shared FROM DATA CATALOG DATABASE 'analytics' IAM_ROLE '"
                + CATALOG_ROLE + "'";

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare(chained, SESSION, backend));

        assertEquals("42P01", error.sqlState());
        assertTrue(error.getMessage().contains("111122223333"), error.getMessage());
        assertTrue(stored().isEmpty());
    }

    @Test
    void createSchemaMayCreateTheDatabaseTheCatalogRoleReads() {
        when(glue.getDatabase("analytics")).thenThrow(new AwsException("EntityNotFoundException", "gone", 400));

        assertTrue(preparation.prepare(CREATE + " CREATE EXTERNAL DATABASE IF NOT EXISTS", SESSION, backend));

        verify(glue).createDatabase(any(Database.class));
        assertTrue(stored().isPresent());
    }

    @Test
    void createSchemaRefusesARoleChainWithASpace() {
        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> preparation.prepare(CREATE.replace("role/C,", "role/C, "), SESSION, backend));

        assertEquals("42501", error.sqlState());
        verifyNoInteractions(glue);
        assertTrue(stored().isEmpty());
    }

    private Optional<ExternalSchemaBinding> stored() {
        return registry.find("000000000000", "000000000000:c", "dev", "shared");
    }
}
