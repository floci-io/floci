package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.config.EmulatorConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.Socket;
import java.util.List;
import java.util.Optional;

import static io.floci.aws.testing.InlineMocks.inlineMock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SpectrumInterceptorTest {

    private SpectrumCatalog catalog;
    private SpectrumMaterializer materializer;
    private SpectrumInterceptor interceptor;

    @BeforeEach
    void setUp() {
        catalog = mock(SpectrumCatalog.class);
        materializer = inlineMock(SpectrumMaterializer.class);
        interceptor = new SpectrumInterceptor(catalog, new SpectrumStatementParser(), new SpectrumQueryClassifier(),
                null, inlineMock(SpectrumS3Reader.class), materializer);
    }

    @Test
    void storesExternalSchemaAndTableDdl() {
        SpectrumInterceptor.Decision schema = interceptor.intercept(
                "CREATE EXTERNAL SCHEMA analytics FROM DATA CATALOG DATABASE 'dev' IAM_ROLE 'role'",
                "000000000000", "dev", null);
        SpectrumInterceptor.Decision table = interceptor.intercept(
                "CREATE EXTERNAL TABLE analytics.events (id INTEGER) STORED AS TEXTFILE LOCATION 's3://b/events/'",
                "000000000000", "dev", null);

        assertInstanceOf(SpectrumInterceptor.Decision.Handled.class, schema);
        assertInstanceOf(SpectrumInterceptor.Decision.Handled.class, table);
    }

    @Test
    void forwardsLocalQueryAndRewritesCatalogResolvedExternalQuery() {
        SpectrumExternalTable table = new SpectrumExternalTable("000000000000", "dev", "analytics", "events",
                List.of(new SpectrumColumn("id", SpectrumColumn.Type.INTEGER)), "s3://b/events/", ',', '"', '\\', "\\N", 0);
        SpectrumExternalSchema schema = new SpectrumExternalSchema("000000000000", "dev", "analytics",
                "s3://b/root/", null);
        SpectrumMaterializer.Materialization materialization = new SpectrumMaterializer.Materialization(
                "spectrum_tmp_x", table.columns());
        when(catalog.table("000000000000", "dev", "analytics", "events")).thenReturn(Optional.of(table));
        when(catalog.schema("000000000000", "dev", "analytics")).thenReturn(Optional.of(schema));
        when(materializer.nextIdentifier()).thenReturn("spectrum_tmp_x");
        when(materializer.materialize(any(), any(), any(), any(), eq("spectrum_tmp_x"))).thenReturn(materialization);

        assertInstanceOf(SpectrumInterceptor.Decision.Forward.class,
                interceptor.intercept("SELECT * FROM local.events", "000000000000", "dev", null));
        SpectrumInterceptor.Decision decision = interceptor.intercept(
                "SELECT * FROM analytics.events", "000000000000", "dev", null);
        SpectrumInterceptor.Decision.Rewritten rewritten = assertInstanceOf(
                SpectrumInterceptor.Decision.Rewritten.class, decision);
        assertEquals("SELECT * FROM \"spectrum_tmp_x\"", rewritten.sql());
    }

    @Test
    void forwardsQueriesWithEscapeStrings() {
        for (String sql : List.of("SELECT E'a\\';b';", "SELECT * FROM local.events WHERE name = E'a\\'b'")) {
            assertInstanceOf(SpectrumInterceptor.Decision.Forward.class,
                    interceptor.intercept(sql, "000000000000", "dev", null));
        }
    }

    @Test
    void delegatesCleanupToMaterializer() {
        Socket backend = mock(Socket.class);
        SpectrumMaterializer.Materialization materialization = new SpectrumMaterializer.Materialization(
                "spectrum_tmp_x", List.of());
        interceptor.cleanup(backend, materialization);
        verify(materializer).cleanup(backend, materialization);
    }

    @Test
    void aLegacyCatalogTableIsRefusedWhileLakeFormationIsEnforced() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().redshift().spectrumLakeFormationEnforcement()).thenReturn(true);
        SpectrumInterceptor enforcing = new SpectrumInterceptor(catalog, new SpectrumStatementParser(),
                new SpectrumQueryClassifier(), null, inlineMock(SpectrumS3Reader.class), materializer, null, config);
        SpectrumExternalTable table = new SpectrumExternalTable("000000000000", "dev", "analytics", "events",
                List.of(new SpectrumColumn("id", SpectrumColumn.Type.INTEGER)), "s3://b/events/", ',', '"', '\\', "\\N", 0);
        SpectrumExternalSchema schema = new SpectrumExternalSchema("000000000000", "dev", "analytics",
                "s3://b/root/", null);
        when(catalog.table("000000000000", "dev", "analytics", "events")).thenReturn(Optional.of(table));
        when(catalog.schema("000000000000", "dev", "analytics")).thenReturn(Optional.of(schema));
        when(materializer.nextIdentifier()).thenReturn("spectrum_tmp_x");

        SpectrumSqlException refused = assertThrows(SpectrumSqlException.class,
                () -> enforcing.intercept("SELECT * FROM analytics.events", "000000000000", "dev", null));

        assertEquals("42501", refused.sqlState());
        verify(materializer, never()).materialize(any(), any(), any(), any(), any());
    }
}
