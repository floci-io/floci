package io.floci.aws.services.redshift;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.Snapshot;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.DockerAvailability;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static io.floci.aws.services.redshift.RedshiftAggregateFunctionsDockerNightlyIntegrationTest.column;
import static io.floci.aws.services.redshift.RedshiftConnections.waitForConnection;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RedshiftInterceptorDockerNightlyIntegrationTest {

    private static final String REDSHIFT_TRUST_POLICY = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Principal":{"Service":"redshift.amazonaws.com"},"Action":"sts:AssumeRole"}]}
            """;

    private static final String SHARED_CLUSTER_ID = "it-interceptor-shared";

    @Inject
    RedshiftService service;

    @Inject
    RedshiftSnapshotScheduler snapshotScheduler;

    @Inject
    S3Service s3;

    @Inject
    IamService iamService;

    private Cluster sharedCluster;
    private String sharedClusterId;

    @BeforeAll
    void createSharedCluster() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker daemon must be available for Redshift interceptor integration tests");
        sharedClusterId = SHARED_CLUSTER_ID;
        sharedCluster = service.createCluster(SHARED_CLUSTER_ID, "dc2.large", "admin", "Secret123");
    }

    @AfterAll
    void deleteSharedCluster() {
        if (sharedClusterId != null) {
            service.deleteCluster(sharedClusterId);
            // Drops the automated snapshot dumps taken from the deleted cluster.
            snapshotScheduler.tick(Instant.now());
        }
    }

    private static String jdbcUrl(Cluster cluster) {
        // Use 127.0.0.1 explicitly instead of c.getEndpoint().getAddress() to avoid UnknownHostException
        // in CI environments where floci.emulator.hostname is set to host.docker.internal.
        return "jdbc:postgresql://127.0.0.1:" + cluster.getEndpoint().getPort() + "/dev";
    }

    private static String namedPreparedJdbcUrl(Cluster cluster) {
        return jdbcUrl(cluster) + "?prepareThreshold=1";
    }

    /**
     * Catalog-based column discovery for {@code FORMAT AS JSON 'auto'} without an explicit column
     * list only runs over the Simple Query protocol (see {@code docs/services/redshift.md}), so
     * tests exercising that discovery must force it explicitly: pgjdbc's default query mode is
     * Extended even for a plain {@link java.sql.Statement}.
     */
    private static String simpleQueryJdbcUrl(Cluster cluster) {
        return jdbcUrl(cluster) + "?preferQueryMode=simple";
    }

    @Test
    void preparedDdlCopyAndUnloadUseDefaultExtendedQuery() throws Exception {
        Cluster cluster = sharedCluster;
        String bucket = "redshift-extended";
        s3.createBucket(bucket, "us-east-1");
        s3.putObject(bucket, "copy/data.txt",
                "1|alice\n2|bob\n".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());

        try (Connection connection = waitForConnection(cluster, "admin", "Secret123");
                PreparedStatement ddl = connection.prepareStatement(
                        "CREATE TABLE ext_sales (id int ENCODE az64, name text) "
                                + "DISTSTYLE KEY DISTKEY (id)");
                PreparedStatement copy = connection.prepareStatement(
                        "COPY ext_sales FROM 's3://redshift-extended/copy/data.txt'");
                PreparedStatement unload = connection.prepareStatement(
                        "UNLOAD ('select id, name from ext_sales order by id') "
                                + "TO 's3://redshift-extended/unload/' ALLOWOVERWRITE")) {
            ddl.execute();
            copy.execute();
            unload.execute();
            try (ResultSet rows = connection.createStatement().executeQuery(
                    "SELECT count(*) FROM ext_sales")) {
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
            }
        }

        List<S3Object> objects = s3.listObjects(bucket, "unload/", null, 100);
        assertEquals(1, objects.size());
        assertEquals("1|alice\n2|bob\n", new String(
                s3.getObject(bucket, objects.get(0).getKey()).getData(), StandardCharsets.UTF_8));
    }

    @Test
    void copyWithIamRoleSucceedsWhenEnforceAuthIsOffEvenWithoutAPolicy() throws Exception {
        String clusterId = "it-copy-iam-role-no-enforce";
        String bucket = "redshift-iam-role-no-enforce";
        s3.createBucket(bucket, "us-east-1");
        s3.putObject(bucket, "people/p1.txt",
                "1|alice\n".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());
        iamService.createRole("CopyRoleNoPolicy", "/", REDSHIFT_TRUST_POLICY, null, 0, null);
        Cluster cluster = service.createCluster(clusterId, "dc2.large", "admin", "Secret123", null, List.of(),
                List.of("arn:aws:iam::000000000000:role/CopyRoleNoPolicy"));
        try {
            try (Connection connection = waitForConnection(cluster, "admin", "Secret123");
                    Statement ddl = connection.createStatement()) {
                ddl.execute("CREATE TABLE people (id int, name text)");
                try (PreparedStatement copy = connection.prepareStatement(
                        "COPY people FROM 's3://" + bucket + "/people/p1.txt' "
                                + "IAM_ROLE 'arn:aws:iam::000000000000:role/CopyRoleNoPolicy'")) {
                    copy.execute();
                }
                try (ResultSet rows = ddl.executeQuery("SELECT count(*) FROM people")) {
                    assertTrue(rows.next());
                    assertEquals(1, rows.getInt(1));
                }
            }
        } finally {
            service.deleteCluster(clusterId);
        }
    }

    @Test
    void copyAcceptsRegionKeyCredentialsAndNullHandlingOptions() throws Exception {
        String bucket = "redshift-copy-options";
        s3.createBucket(bucket, "us-east-1");
        s3.putObject(bucket, "people/p1.txt",
                "1|alice\n2|\n3|   \n".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());

        try (Connection connection = waitForConnection(sharedCluster, "admin", "Secret123");
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE copy_opts_people (id int, name text)");
            statement.execute("COPY copy_opts_people FROM 's3://" + bucket + "/people/p1.txt' "
                    + "ACCESS_KEY_ID 'test' SECRET_ACCESS_KEY 'test' REGION 'us-east-1' "
                    + "EMPTYASNULL BLANKSASNULL");
            try (ResultSet rows = statement.executeQuery(
                    "SELECT count(*) FROM copy_opts_people WHERE name IS NULL")) {
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
            }
        }
    }

    @Test
    void copyTruncateColumnsCutsOverlongValuesOverSimpleQuery() throws Exception {
        String bucket = "redshift-copy-truncate";
        s3.createBucket(bucket, "us-east-1");
        s3.putObject(bucket, "t.txt",
                "1|abcdef\n".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());

        try (Connection connection = waitForConnection(
                simpleQueryJdbcUrl(sharedCluster), "admin", "Secret123");
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE copy_trunc (id int, name varchar(3))");
            statement.execute("COPY copy_trunc FROM 's3://" + bucket + "/t.txt' TRUNCATECOLUMNS");
            try (ResultSet rows = statement.executeQuery("SELECT name FROM copy_trunc")) {
                assertTrue(rows.next());
                assertEquals("abc", rows.getString(1));
            }
        }
    }

    @Test
    void copyTruncateColumnsOverExtendedQueryTruncatesData() throws Exception {
        String bucket = "redshift-copy-truncate-ext";
        s3.createBucket(bucket, "us-east-1");
        s3.putObject(bucket, "t.txt",
                "1|abcdef\n".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());

        try (Connection connection = waitForConnection(sharedCluster, "admin", "Secret123");
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE copy_trunc_ext (id int, name varchar(3))");
            statement.execute("COPY copy_trunc_ext FROM 's3://" + bucket + "/t.txt' TRUNCATECOLUMNS");
            try (ResultSet rs = statement.executeQuery("SELECT name FROM copy_trunc_ext")) {
                assertTrue(rs.next());
                assertEquals("abc", rs.getString(1));
            }
        }
    }

    @Test
    void truncateCommitsExplicitTransactionInBothWireQueryModes() throws Exception {
        for (String url : List.of(simpleQueryJdbcUrl(sharedCluster), jdbcUrl(sharedCluster),
                namedPreparedJdbcUrl(sharedCluster))) {
            try (Connection connection = waitForConnection(url, "admin", "Secret123");
                    Statement statement = connection.createStatement()) {
                statement.execute("CREATE TEMP TABLE truncate_changes (id int)");
                statement.execute("CREATE TEMP TABLE truncate_staging (id int)");
                statement.execute("INSERT INTO truncate_staging VALUES (9)");
                statement.execute("BEGIN");
                statement.execute("INSERT INTO truncate_changes VALUES (1)");
                assertFalse(statement.execute("TRUNCATE TABLE truncate_staging"));
                assertFalse(statement.getMoreResults());
                assertEquals(-1, statement.getUpdateCount(), "No second command result must leak to the client");
                statement.execute("ROLLBACK");
                try (ResultSet rows = statement.executeQuery("SELECT count(*) FROM truncate_changes")) {
                    assertTrue(rows.next());
                    assertEquals(1, rows.getInt(1));
                }
                try (ResultSet rows = statement.executeQuery("SELECT count(*) FROM truncate_staging")) {
                    assertTrue(rows.next());
                    assertEquals(0, rows.getInt(1));
                }
                statement.execute("BEGIN");
                statement.execute("INSERT INTO truncate_changes VALUES (2)");
                assertThrows(SQLException.class, () -> statement.execute("TRUNCATE TABLE missing_truncate_target"));
                statement.execute("ROLLBACK");
                try (ResultSet rows = statement.executeQuery("SELECT count(*) FROM truncate_changes")) {
                    assertTrue(rows.next());
                    assertEquals(1, rows.getInt(1));
                }

                statement.execute("INSERT INTO truncate_staging VALUES (7)");
                assertFalse(statement.execute("TRUNCATE TABLE truncate_staging"));
                assertFalse(statement.getMoreResults());
                assertEquals(-1, statement.getUpdateCount());

                statement.execute("CREATE TABLE #truncate_temp (id int)");
                try (PreparedStatement truncate = connection.prepareStatement("/* prefix */ TRUNCATE TABLE #truncate_temp")) {
                    for (int n = 0; n < 2; n++) {
                        statement.execute("INSERT INTO #truncate_temp VALUES (8)");
                        statement.execute("BEGIN");
                        statement.execute("INSERT INTO truncate_changes VALUES (3)");
                        assertFalse(truncate.execute());
                        assertFalse(truncate.getMoreResults());
                        assertEquals(-1, truncate.getUpdateCount());
                        statement.execute("ROLLBACK");
                        try (ResultSet rows = statement.executeQuery("SELECT count(*) FROM truncate_changes")) {
                            assertTrue(rows.next());
                            assertEquals(n + 2, rows.getInt(1));
                        }
                        try (ResultSet rows = statement.executeQuery("SELECT count(*) FROM #truncate_temp")) {
                            assertTrue(rows.next());
                            assertEquals(0, rows.getInt(1));
                        }
                    }
                }
            }
        }
    }

    @Test
    void unloadAppliesExtensionAndAcceptsRegion() throws Exception {
        String bucket = "redshift-unload-extension";
        s3.createBucket(bucket, "us-east-1");

        try (Connection connection = waitForConnection(sharedCluster, "admin", "Secret123");
                Statement statement = connection.createStatement()) {
            statement.execute("UNLOAD ('select 1') TO 's3://" + bucket + "/ext/' "
                    + "REGION 'us-east-1' EXTENSION '.csv' ALLOWOVERWRITE");
        }

        List<S3Object> objects = s3.listObjects(bucket, "ext/", null, 100);
        assertEquals(1, objects.size());
        assertEquals("ext/0000_part_00.csv", objects.get(0).getKey());
    }

    @Test
    void unloadCleanPathRemovesOnlyObjectsUnderThePrefix() throws Exception {
        String bucket = "redshift-unload-cleanpath";
        s3.createBucket(bucket, "us-east-1");
        s3.putObject(bucket, "clean/old.txt", "old\n".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());
        s3.putObject(bucket, "clean2/keep.txt", "keep\n".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());

        try (Connection connection = waitForConnection(sharedCluster, "admin", "Secret123");
                Statement statement = connection.createStatement()) {
            statement.execute("UNLOAD ('select 1') TO 's3://" + bucket + "/clean/' CLEANPATH");
        }

        List<S3Object> cleaned = s3.listObjects(bucket, "clean/", null, 100);
        assertEquals(1, cleaned.size());
        assertEquals("clean/0000_part_00", cleaned.get(0).getKey());
        assertTrue(s3.objectExists(bucket, "clean2/keep.txt"));
    }

    @Test
    void unloadEscapeEscapesTheDelimiterInData() throws Exception {
        String bucket = "redshift-unload-escape";
        s3.createBucket(bucket, "us-east-1");

        try (Connection connection = waitForConnection(sharedCluster, "admin", "Secret123");
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE unload_escape (v text)");
            statement.execute("INSERT INTO unload_escape VALUES ('a|b')");
            statement.execute("UNLOAD ('select v from unload_escape') TO 's3://" + bucket
                    + "/esc/' ESCAPE ALLOWOVERWRITE");
        }

        List<S3Object> objects = s3.listObjects(bucket, "esc/", null, 100);
        assertEquals(1, objects.size());
        assertEquals("a\\|b\n", new String(
                s3.getObject(bucket, objects.get(0).getKey()).getData(), StandardCharsets.UTF_8));
    }

    @Test
    void namedPreparedCopyAndUnloadCanBeExecutedTwice() throws Exception {
        Cluster cluster = sharedCluster;
        String bucket = "redshift-extended-named";
        s3.createBucket(bucket, "us-east-1");
        s3.putObject(bucket, "copy/data.txt", "7|seven\n".getBytes(StandardCharsets.UTF_8),
                "text/plain", Map.of());

        try (Connection connection = waitForConnection(
                namedPreparedJdbcUrl(cluster), "admin", "Secret123")) {
            connection.createStatement().execute("CREATE TABLE named_sales (id int, name text)");
            try (PreparedStatement copy = connection.prepareStatement(
                    "COPY named_sales FROM 's3://redshift-extended-named/copy/data.txt'")) {
                copy.execute();
                copy.execute();
            }
            try (PreparedStatement unload = connection.prepareStatement(
                    "UNLOAD ('select id, name from named_sales order by id') "
                            + "TO 's3://redshift-extended-named/unload/' ALLOWOVERWRITE")) {
                unload.execute();
                unload.execute();
            }
            try (ResultSet rows = connection.createStatement().executeQuery(
                    "SELECT count(*) FROM named_sales")) {
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
            }
        }

        List<S3Object> objects = s3.listObjects(bucket, "unload/", null, 100);
        assertEquals(1, objects.size());
        assertEquals("7|seven\n7|seven\n", new String(
                s3.getObject(bucket, objects.get(0).getKey()).getData(), StandardCharsets.UTF_8));
    }

    @Test
    void rewritesCreateTableDdlOverSimpleQueryProtocol() throws SQLException {
        Cluster cluster = sharedCluster;

        try (Connection conn = waitForConnection(cluster, "admin", "Secret123");
            Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE sales (id int ENCODE az64, d date) DISTSTYLE KEY DISTKEY (id) COMPOUND SORTKEY (d);");
            st.execute("INSERT INTO sales VALUES (1, '2026-01-01');");
            try (ResultSet rs = st.executeQuery("SELECT count(*) FROM sales")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
            }
        }
    }

    @Test
    void rewritesAlterTableDdlOverSimpleQueryProtocol() throws SQLException {
        Cluster cluster = sharedCluster;

        try (Connection conn = waitForConnection(cluster, "admin", "Secret123");
            Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (id int)");
            st.execute("ALTER TABLE t ADD COLUMN note varchar(20) ENCODE lzo;");
            st.execute("INSERT INTO t VALUES (1, 'test-note');");
            try (ResultSet rs = st.executeQuery("SELECT id, note FROM t WHERE id = 1")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
                assertEquals("test-note", rs.getString(2));
            }
        }
    }

    @Test
    void copyFromS3SingleObjectLoadsRows() throws Exception {
        Cluster cluster = sharedCluster;

        String bucket = "redshift-copy-it";
        s3.createBucket(bucket, "us-east-1");
        s3.putObject(bucket, "people/p1.txt",
                "1|alice\n2|bob\n".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());

        try (Connection c = waitForConnection(cluster, "admin", "Secret123")) {
            c.createStatement().execute("CREATE TABLE people (id int, name text)");
            c.createStatement().execute("COPY people FROM 's3://redshift-copy-it/people/p1.txt'");
            try (ResultSet rs = c.createStatement().executeQuery("SELECT count(*) FROM people")) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
            }
        }
    }

    @Test
    void copyFromS3PrefixConcatenatesObjects() throws Exception {
        Cluster cluster = sharedCluster;

        String bucket = "redshift-copy-it-prefix";
        s3.createBucket(bucket, "us-east-1");
        s3.putObject(bucket, "d/a", "1|a\n".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());
        s3.putObject(bucket, "d/b", "2|b\n".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());

        try (Connection c = waitForConnection(cluster, "admin", "Secret123");
                Statement st = c.createStatement()) {
            st.execute("CREATE TABLE prefix_t (id int, v text)");
            st.execute("COPY prefix_t FROM 's3://redshift-copy-it-prefix/d/'");
            try (ResultSet rs = st.executeQuery("SELECT count(*) FROM prefix_t")) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
            }
        }
    }

    @Test
    void copyFromS3GzipObjectLoadsRows() throws Exception {
        Cluster cluster = sharedCluster;

        String bucket = "redshift-copy-it-gzip";
        s3.createBucket(bucket, "us-east-1");
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(raw)) {
            gz.write("10|x\n11|y\n".getBytes(StandardCharsets.UTF_8));
        }
        s3.putObject(bucket, "g/data.gz", raw.toByteArray(), "application/gzip", Map.of());

        try (Connection c = waitForConnection(cluster, "admin", "Secret123")) {
            c.createStatement().execute("CREATE TABLE g (id int, v text)");
            c.createStatement().execute("COPY g FROM 's3://redshift-copy-it-gzip/g/data.gz' GZIP");
            try (ResultSet rs = c.createStatement().executeQuery("SELECT count(*) FROM g")) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
            }
        }
    }

    @Test
    void copyFromMissingObjectSurfacesASqlError() throws Exception {
        Cluster cluster = sharedCluster;

        String bucket = "redshift-copy-it-missing";
        s3.createBucket(bucket, "us-east-1");

        try (Connection c = waitForConnection(cluster, "admin", "Secret123")) {
            c.createStatement().execute("CREATE TABLE t2 (id int)");
            SQLException ex = assertThrows(
                    SQLException.class,
                    () -> c.createStatement().execute("COPY t2 FROM 's3://redshift-copy-it-missing/does/not/exist'"));
            assertTrue(
                    ex.getMessage().toLowerCase().contains("not found"), ex.getMessage());
        }
    }

    @Test
    void copyFromMissingObjectInTransactionAbortsTransaction() throws Exception {
        Cluster cluster = sharedCluster;

        String bucket = "redshift-copy-it-tx";
        s3.createBucket(bucket, "us-east-1");

        try (Connection c = waitForConnection(cluster, "admin", "Secret123")) {
            assertTimeoutPreemptively(Duration.ofSeconds(15), () -> {
                c.createStatement().execute("CREATE TABLE tx_test (id int)");
                c.setAutoCommit(false);
                Statement st = c.createStatement();
                st.execute("INSERT INTO tx_test VALUES (1)");
                assertThrows(
                        SQLException.class,
                        () -> st.execute("COPY tx_test FROM 's3://redshift-copy-it-tx/does/not/exist'"));
                // The backend must now be in the aborted transaction state ('E').
                // Subsequent statements in this transaction block must fail.
                assertThrows(
                        SQLException.class,
                        () -> st.execute("INSERT INTO tx_test VALUES (2)"));
                c.rollback();
                c.setAutoCommit(true);
                try (ResultSet rs = c.createStatement().executeQuery("SELECT count(*) FROM tx_test")) {
                    assertTrue(rs.next());
                    assertEquals(0, rs.getInt(1));
                }
            });
        }
    }

    @Test
    void unloadToS3PrefixWritesRowsAsObjects() throws Exception {
        Cluster cluster = sharedCluster;

        String bucket = "redshift-unload-it";
        s3.createBucket(bucket, "us-east-1");

        try (Connection c = waitForConnection(cluster, "admin", "Secret123")) {
            c.createStatement().execute("CREATE TABLE u_src (id int, name text)");
            c.createStatement().execute("INSERT INTO u_src VALUES (1, 'alice'), (2, 'bob')");
            c.createStatement().execute(
                    "UNLOAD ('select id, name from u_src order by id') TO 's3://redshift-unload-it/out/'");
        }

        List<S3Object> objs =
                s3.listObjects(bucket, "out/", null, 100);
        assertTrue(objs.size() >= 1, "UNLOAD must write at least one object");
        StringBuilder all = new StringBuilder();
        objs.stream()
                .sorted(Comparator.comparing(S3Object::getKey))
                // listObjects returns metadata-only entries; fetch each body with getObject.
                .forEach(o -> all.append(new String(
                        s3.getObject(bucket, o.getKey()).getData(), StandardCharsets.UTF_8)));
        assertEquals("1|alice\n2|bob\n", all.toString());
    }

    @Test
    void unloadGzipWritesCompressedObject() throws Exception {
        Cluster cluster = sharedCluster;
        String bucket = "redshift-unload-it-gzip";
        s3.createBucket(bucket, "us-east-1");

        try (Connection c = waitForConnection(cluster, "admin", "Secret123")) {
            c.createStatement().execute("CREATE TABLE g_src (id int)");
            c.createStatement().execute("INSERT INTO g_src VALUES (7), (8)");
            c.createStatement().execute("UNLOAD ('select id from g_src order by id') TO 's3://redshift-unload-it-gzip/g/' GZIP");
        }

        List<S3Object> objs = s3.listObjects(bucket, "g/", null, 100);
        assertEquals(1, objs.size());
        assertTrue(objs.get(0).getKey().endsWith(".gz"), objs.get(0).getKey());
        byte[] data = s3.getObject(bucket, objs.get(0).getKey()).getData();
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(data))) {
            in.transferTo(raw);
        }
        assertEquals("7\n8\n", raw.toString(StandardCharsets.UTF_8));
    }

    @Test
    void unloadWithManifestWritesAManifestObject() throws Exception {
        Cluster cluster = sharedCluster;
        String bucket = "redshift-unload-it-manifest";
        s3.createBucket(bucket, "us-east-1");

        try (Connection c = waitForConnection(cluster, "admin", "Secret123")) {
            c.createStatement().execute("CREATE TABLE m_src (id int)");
            c.createStatement().execute("INSERT INTO m_src VALUES (1)");
            c.createStatement().execute("UNLOAD ('select id from m_src') TO 's3://redshift-unload-it-manifest/m/' MANIFEST");
        }

        S3Object manifest = s3.getObject(bucket, "m/manifest");
        assertNotNull(manifest);
        String json = new String(manifest.getData(), StandardCharsets.UTF_8);
        assertTrue(json.contains("\"entries\""), json);
        assertTrue(json.contains("s3://redshift-unload-it-manifest/m/"), json);
    }

    @Test
    void unloadIntoNonEmptyPrefixWithoutAllowOverwriteRaisesSqlError() throws Exception {
        Cluster cluster = sharedCluster;
        String bucket = "redshift-unload-it-ow";
        s3.createBucket(bucket, "us-east-1");
        s3.putObject(bucket, "o/existing", "x".getBytes(StandardCharsets.UTF_8),
                "text/plain", Map.of());

        try (Connection c = waitForConnection(cluster, "admin", "Secret123")) {
            c.createStatement().execute("CREATE TABLE o_src (id int)");
            c.createStatement().execute("INSERT INTO o_src VALUES (1)");
            SQLException ex = assertThrows(SQLException.class,
                    () -> c.createStatement().execute("UNLOAD ('select id from o_src') TO 's3://redshift-unload-it-ow/o/'"));
            assertTrue(ex.getMessage().toLowerCase().contains("allowoverwrite"), ex.getMessage());
        }

        // With ALLOWOVERWRITE the same statement succeeds.
        try (Connection c = waitForConnection(cluster, "admin", "Secret123")) {
            c.createStatement().execute(
                    "UNLOAD ('select id from o_src') TO 's3://redshift-unload-it-ow/o/' ALLOWOVERWRITE");
        }
    }

    @Test
    void copyFromS3JsonAutoExplicitColumnsLoadsRows() throws Exception {
        Cluster cluster = sharedCluster;

        String bucket = "redshift-copy-json-explicit";
        s3.createBucket(bucket, "us-east-1");
        String ndjson = "{\"id\": 1, \"name\": \"Alice\", \"score\": 95.5}\n"
                + "{\"id\": 2, \"name\": \"Bob\", \"score\": 82.0}\n";
        s3.putObject(bucket, "data/users.json", ndjson.getBytes(StandardCharsets.UTF_8), "application/json", Map.of());

        try (Connection c = waitForConnection(cluster, "admin", "Secret123")) {
            c.createStatement().execute("CREATE TABLE users (id int, name text, score numeric)");
            c.createStatement().execute("COPY users (id, name, score) FROM 's3://" + bucket + "/data/users.json' FORMAT AS JSON 'auto'");
            try (ResultSet rs = c.createStatement().executeQuery("SELECT count(*), sum(score) FROM users")) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
                assertEquals(177.5, rs.getDouble(2), 0.001);
            }
        }
    }

    @Test
    void copyFromS3JsonAutoWithoutColumnsDiscoversSchema() throws Exception {
        Cluster cluster = sharedCluster;

        String bucket = "redshift-copy-json-auto-schema";
        s3.createBucket(bucket, "us-east-1");
        String ndjson = "{\"id\": 10, \"name\": \"Charlie\", \"note\": \"hello\"}\n"
                + "{\"id\": 20, \"name\": \"David\", \"note\": \"world\"}\n";
        s3.putObject(bucket, "data/items.json", ndjson.getBytes(StandardCharsets.UTF_8), "application/json", Map.of());

        // Column discovery only runs over Simple Query; force it explicitly since pgjdbc's
        // default query mode is Extended even for a plain Statement.
        try (Connection c = waitForConnection(simpleQueryJdbcUrl(cluster), "admin", "Secret123")) {
            c.createStatement().execute("CREATE TABLE items (id int, name text, note text)");
            c.createStatement().execute("COPY items FROM 's3://" + bucket + "/data/items.json' FORMAT AS JSON 'auto'");
            try (ResultSet rs = c.createStatement().executeQuery("SELECT count(*), max(id) FROM items")) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
                assertEquals(20, rs.getInt(2));
            }
        }
    }

    @Test
    void copyFromS3JsonAutoWithoutColumnsOverExtendedQueryLoadsRows() throws Exception {
        Cluster cluster = sharedCluster;

        String bucket = "redshift-copy-json-auto-extended";
        s3.createBucket(bucket, "us-east-1");
        s3.putObject(bucket, "data/items.json",
                "{\"id\": 1}\n".getBytes(StandardCharsets.UTF_8), "application/json", Map.of());

        try (Connection c = waitForConnection(cluster, "admin", "Secret123")) {
            c.createStatement().execute("CREATE TABLE ext_items (id int)");
            c.createStatement().execute(
                    "COPY ext_items FROM 's3://" + bucket + "/data/items.json' FORMAT AS JSON 'auto'");
            try (ResultSet rs = c.createStatement().executeQuery("SELECT count(*), max(id) FROM ext_items")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
                assertEquals(1, rs.getInt(2));
            }
        }
    }

    @Test
    void copyFromS3JsonAutoGzipLoadsRows() throws Exception {
        Cluster cluster = sharedCluster;

        String bucket = "redshift-copy-json-gzip";
        s3.createBucket(bucket, "us-east-1");
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(raw)) {
            gz.write("{\"id\": 100, \"val\": \"zipped\"}\n".getBytes(StandardCharsets.UTF_8));
        }
        s3.putObject(bucket, "data/compressed.json.gz", raw.toByteArray(), "application/gzip", Map.of());

        // Column discovery only runs over Simple Query; force it explicitly since pgjdbc's
        // default query mode is Extended even for a plain Statement.
        try (Connection c = waitForConnection(simpleQueryJdbcUrl(cluster), "admin", "Secret123")) {
            c.createStatement().execute("CREATE TABLE gz_items (id int, val text)");
            c.createStatement().execute("COPY gz_items FROM 's3://" + bucket + "/data/compressed.json.gz' GZIP FORMAT AS JSON 'auto'");
            try (ResultSet rs = c.createStatement().executeQuery("SELECT count(*), max(val) FROM gz_items")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
                assertEquals("zipped", rs.getString(2));
            }
        }
    }

    @Test
    void copyFromS3ManifestRoundtrip() throws Exception {
        Cluster cluster = sharedCluster;

        String bucket = "redshift-manifest-roundtrip";
        s3.createBucket(bucket, "us-east-1");

        try (Connection c = waitForConnection(cluster, "admin", "Secret123")) {
            c.createStatement().execute("CREATE TABLE src (id int, name text)");
            c.createStatement().execute("INSERT INTO src VALUES (1, 'alpha'), (2, 'beta')");

            // UNLOAD with MANIFEST
            c.createStatement().execute("UNLOAD ('select id, name from src order by id') "
                    + "TO 's3://" + bucket + "/export/' MANIFEST ALLOWOVERWRITE");

            // Target table
            c.createStatement().execute("CREATE TABLE dst (id int, name text)");

            // COPY using the generated manifest
            c.createStatement().execute("COPY dst (id, name) FROM 's3://" + bucket + "/export/manifest' MANIFEST");

            try (ResultSet rs = c.createStatement().executeQuery("SELECT count(*) FROM dst")) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
            }
        }
    }

    @Test
    void copyFromS3ManifestMissingMandatoryFails() throws Exception {
        Cluster cluster = sharedCluster;

        String bucket = "redshift-manifest-missing";
        s3.createBucket(bucket, "us-east-1");
        String manifestJson = "{\"entries\": [{\"url\": \"s3://" + bucket + "/missing.csv\", \"mandatory\": true}]}";
        s3.putObject(bucket, "manifest", manifestJson.getBytes(StandardCharsets.UTF_8), "application/json", Map.of());

        try (Connection c = waitForConnection(cluster, "admin", "Secret123")) {
            c.createStatement().execute("CREATE TABLE t_mand (id int)");
            SQLException ex = assertThrows(SQLException.class,
                    () -> c.createStatement().execute("COPY t_mand FROM 's3://" + bucket + "/manifest' MANIFEST"));
            assertTrue(ex.getMessage().toLowerCase().contains("does not exist") || ex.getMessage().toLowerCase().contains("missing.csv"), ex.getMessage());
        }
    }

    @Test
    void automatedDumpRestoresTheRowsPresentAtSnapshotTime() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String table = "snapshot_rows_" + suffix;
        String restoredId = "it-auto-restored-" + suffix;
        String scheduleId = "auto-hourly-" + suffix;
        service.createSnapshotSchedule(scheduleId, null, List.of("rate(1 hour)"), Map.of());
        boolean restored = false;
        try {
            try (Connection connection = waitForConnection(sharedCluster, "admin", "Secret123");
                    Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE " + table + " (id integer)");
                statement.execute("INSERT INTO " + table + " VALUES (42)");
                Cluster associated = service.modifyClusterSnapshotSchedule(sharedClusterId, scheduleId, false);
                snapshotScheduler.tick(associated.getAutomatedSnapshotAnchor().plusSeconds(3600));
                statement.execute("INSERT INTO " + table + " VALUES (99)");
            }
            Snapshot snapshot = service.describeSnapshots(null, sharedClusterId).stream()
                    .filter(value -> "automated".equals(value.getSnapshotType())).findFirst().orElseThrow();
            Cluster target = service.restoreFromClusterSnapshot(restoredId, snapshot.getSnapshotIdentifier());
            restored = true;
            try (Connection connection = waitForConnection(target, "admin", "Secret123");
                    Statement statement = connection.createStatement();
                    ResultSet rows = statement.executeQuery("SELECT count(*), min(id), max(id) FROM " + table)) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
                assertEquals(42, rows.getInt(2));
                assertEquals(42, rows.getInt(3));
            }
        } finally {
            if (restored) {
                service.deleteCluster(restoredId);
            }
            service.modifyClusterSnapshotSchedule(sharedClusterId, null, true);
            service.deleteSnapshotSchedule(scheduleId);
        }
    }

    @Test
    void supportsSelectTopInSimpleAndExtendedQuery() throws Exception {
        for (String url : List.of(simpleQueryJdbcUrl(sharedCluster), namedPreparedJdbcUrl(sharedCluster))) {
            try (Connection c = waitForConnection(url, "admin", "Secret123"); Statement s = c.createStatement()) {
                s.execute("CREATE TEMP TABLE top_src (n INT, g INT)");
                s.execute("INSERT INTO top_src VALUES (1, 1), (2, 1), (3, 2), (4, 2), (5, 3)");

                assertEquals(List.of("5", "4"), column(s, "SELECT TOP 2 n FROM top_src ORDER BY n DESC"));
                assertEquals(List.of("1", "2"), column(s, "SELECT TOP 2 DISTINCT g FROM top_src ORDER BY g"));
                assertEquals(List.of("2", "1"), column(s,
                        "SELECT n FROM (SELECT TOP 2 n FROM top_src ORDER BY n) s ORDER BY n DESC"));
                assertEquals(List.of("3"), column(s,
                        "WITH c AS (SELECT TOP 3 n FROM top_src ORDER BY n) SELECT TOP 1 n FROM c ORDER BY n DESC"));
                assertEquals(List.of("1", "2", "3"), column(s, "SELECT count(*) FROM (SELECT TOP 1 n FROM top_src) a"
                        + " UNION ALL SELECT TOP 2 g + 1 FROM (SELECT DISTINCT g FROM top_src WHERE g < 3) b ORDER BY 1"));

                s.execute("CREATE TEMP TABLE top_ctas AS SELECT TOP 2 n FROM top_src ORDER BY n DESC");
                s.execute("INSERT INTO top_ctas SELECT TOP 1 n FROM top_src ORDER BY n");
                assertEquals(List.of("1", "4", "5"), column(s, "SELECT n FROM top_ctas ORDER BY n"));

                s.execute("""
                        CREATE OR REPLACE PROCEDURE top_proc() AS $$
                        DECLARE r RECORD;
                        BEGIN
                          FOR r IN SELECT TOP 2 n FROM top_src ORDER BY n LOOP
                            INSERT INTO top_ctas VALUES (r.n + 100);
                          END LOOP;
                        END;
                        $$ LANGUAGE plpgsql""");
                try {
                    s.execute("CALL top_proc()");
                    assertEquals(List.of("101", "102"), column(s, "SELECT n FROM top_ctas WHERE n > 100 ORDER BY n"));
                } finally {
                    s.execute("DROP PROCEDURE IF EXISTS top_proc()");
                }

                try (PreparedStatement p = c.prepareStatement(
                        "SELECT TOP 1 n FROM top_src WHERE n > ? ORDER BY n")) {
                    p.setInt(1, 2);
                    try (ResultSet rs = p.executeQuery()) {
                        assertTrue(rs.next());
                        assertEquals(3, rs.getInt(1));
                        assertFalse(rs.next());
                    }
                }

                SQLException both = assertThrows(SQLException.class,
                        () -> s.executeQuery("SELECT TOP 2 n FROM top_src LIMIT 3"));
                assertEquals("42601", both.getSQLState());
            }
        }
    }

    @Test
    void returnsEscapeStringLiteralsInSimpleAndExtendedQuery() throws Exception {
        for (String url : List.of(simpleQueryJdbcUrl(sharedCluster), namedPreparedJdbcUrl(sharedCluster))) {
            try (Connection c = waitForConnection(url, "admin", "Secret123");
                    Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery("SELECT E'a\\';b', e'it''s \\'quoted\\'', 'c\\';")) {
                assertTrue(rs.next());
                assertEquals("a';b", rs.getString(1));
                assertEquals("it's 'quoted'", rs.getString(2));
                assertEquals("c\\", rs.getString(3));
            }
        }
    }

    @Test
    void supportsDateaddDatediffAndSysdateInSimpleAndExtendedQuery() throws Exception {
        for (String url : List.of(simpleQueryJdbcUrl(sharedCluster), namedPreparedJdbcUrl(sharedCluster))) {
            try (Connection c = waitForConnection(url, "admin", "Secret123")) {
                assertDateFunctions(c);
            }
        }
    }

    private static void assertDateFunctions(Connection c) throws Exception {
        try (Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("""
                    SELECT
                        dateadd(mil, 1, TIMESTAMP '2000-01-01 00:00:00'),
                        dateadd(c, 1, TIMESTAMP '1900-01-01 00:00:00'),
                        dateadd(dec, 2, TIMESTAMP '2000-01-01 00:00:00'),
                        dateadd(yr, 1, DATE '2024-02-29'),
                        dateadd(year, 1, DATE '2016-02-29'),
                        dateadd(month, 12, DATE '2016-02-29'),
                        dateadd(qtr, 1, DATE '2025-01-15'),
                        dateadd(mon, 1, DATE '2025-01-31'),
                        dateadd(w, -1, DATE '2025-01-15'),
                        dateadd(d, 5, DATE '2025-01-01'),
                        dateadd(h, 2, TIME '10:00:00'),
                        dateadd(min, 30, TIME '10:15:00'),
                        dateadd(s, 45, TIME '10:00:10'),
                        dateadd(ms, 250, TIMESTAMP '2025-01-01 00:00:00'),
                        dateadd(us, 500, TIMESTAMP '2025-01-01 00:00:00'),
                        dateadd(millisecon, 100, TIMESTAMP '2025-01-01 00:00:00'),
                        dateadd(usecs, 100, TIMESTAMP '2025-01-01 00:00:00'),
                        dateadd(day, 1, NULL::timestamp)
                    """)) {
                assertTrue(rs.next());
                assertEquals("3000-01-01 00:00:00", rs.getString(1));
                assertEquals("2000-01-01 00:00:00", rs.getString(2));
                assertEquals("2020-01-01 00:00:00", rs.getString(3));
                assertEquals("2025-03-01 00:00:00", rs.getString(4));
                assertEquals("2017-03-01 00:00:00", rs.getString(5));
                assertEquals("2017-02-28 00:00:00", rs.getString(6));
                assertEquals("2025-04-15 00:00:00", rs.getString(7));
                assertEquals("2025-02-28 00:00:00", rs.getString(8));
                assertEquals("2025-01-08 00:00:00", rs.getString(9));
                assertEquals("2025-01-06 00:00:00", rs.getString(10));
                assertEquals("12:00:00", rs.getString(11));
                assertEquals("10:45:00", rs.getString(12));
                assertEquals("10:00:55", rs.getString(13));
                assertEquals("2025-01-01 00:00:00.25", rs.getString(14));
                assertEquals("2025-01-01 00:00:00.0005", rs.getString(15));
                assertEquals("2025-01-01 00:00:00.1", rs.getString(16));
                assertEquals("2025-01-01 00:00:00.0001", rs.getString(17));
                assertEquals(null, rs.getString(18));
            }

            try (ResultSet rs = s.executeQuery("""
                    SELECT
                        datediff(mil, DATE '1999-12-31', DATE '2000-01-01'),
                        datediff(mil, DATE '2000-12-31', DATE '2001-01-01'),
                        datediff(c, DATE '1999-12-31', DATE '2000-01-01'),
                        datediff(c, DATE '2000-12-31', DATE '2001-01-01'),
                        datediff(dec, DATE '2019-12-31', DATE '2020-01-01'),
                        datediff(yr, DATE '2024-12-31', DATE '2025-01-01'),
                        datediff(qtr, DATE '2025-03-31', DATE '2025-04-01'),
                        datediff(mon, DATE '2025-01-31', DATE '2025-02-01'),
                        datediff(w, DATE '2025-01-04', DATE '2025-01-05'),
                        datediff(w, DATE '2025-01-05', DATE '2025-01-11'),
                        datediff(d, TIMESTAMP '2025-01-01 23:59:59', TIMESTAMP '2025-01-02 00:00:01'),
                        datediff(d, DATE '2025-01-05', DATE '2025-01-01'),
                        datediff(h, TIMESTAMP '2025-01-01 10:59:59', TIMESTAMP '2025-01-01 11:00:00'),
                        datediff(min, TIMESTAMP '2025-01-01 10:00:59', TIMESTAMP '2025-01-01 10:01:00'),
                        datediff(s, TIMESTAMP '2025-01-01 10:00:00.999', TIMESTAMP '2025-01-01 10:00:01.001'),
                        datediff(ms, TIMESTAMP '2025-01-01 10:00:00.0019', TIMESTAMP '2025-01-01 10:00:00.0021'),
                        datediff(us, TIMESTAMP '2025-01-01 10:00:00.000001', TIMESTAMP '2025-01-01 10:00:00.000005'),
                        datediff(h, TIME '09:59:00', TIME '11:00:00'),
                        datediff(day, DATE '2025-01-01', NULL::date)
                    """)) {
                assertTrue(rs.next());
                assertEquals(0L, rs.getLong(1));
                assertEquals(1L, rs.getLong(2));
                assertEquals(0L, rs.getLong(3));
                assertEquals(1L, rs.getLong(4));
                assertEquals(1L, rs.getLong(5));
                assertEquals(1L, rs.getLong(6));
                assertEquals(1L, rs.getLong(7));
                assertEquals(1L, rs.getLong(8));
                assertEquals(1L, rs.getLong(9));
                assertEquals(0L, rs.getLong(10));
                assertEquals(1L, rs.getLong(11));
                assertEquals(-4L, rs.getLong(12));
                assertEquals(1L, rs.getLong(13));
                assertEquals(1L, rs.getLong(14));
                assertEquals(1L, rs.getLong(15));
                assertEquals(1L, rs.getLong(16));
                assertEquals(4L, rs.getLong(17));
                assertEquals(2L, rs.getLong(18));
                rs.getLong(19);
                assertTrue(rs.wasNull());
            }

            try (ResultSet rs = s.executeQuery("SELECT sysdate")) {
                assertEquals("sysdate", rs.getMetaData().getColumnLabel(1));
                assertTrue(rs.next());
                assertNotNull(rs.getTimestamp(1));
            }

            SQLException unsupported = assertThrows(SQLException.class,
                    () -> s.executeQuery("SELECT dateadd(dow, 1, DATE '2025-01-01')"));
            assertTrue(unsupported.getMessage().toLowerCase().contains("not supported"), unsupported.getMessage());

            SQLException unsupportedDateaddTime = assertThrows(SQLException.class,
                    () -> s.executeQuery("SELECT dateadd(day, 1, TIME '10:00:00')"));
            assertTrue(unsupportedDateaddTime.getMessage().toLowerCase().contains("not supported"),
                    unsupportedDateaddTime.getMessage());

            SQLException unsupportedDatediffTime = assertThrows(SQLException.class,
                    () -> s.executeQuery("SELECT datediff(day, TIME '10:00:00', TIME '11:00:00')"));
            assertTrue(unsupportedDatediffTime.getMessage().toLowerCase().contains("not supported"),
                    unsupportedDatediffTime.getMessage());

            try (ResultSet rs = s.executeQuery("""
                    SELECT
                        dateadd(day, 1, '2025-01-01'),
                        datediff(day, '2025-01-01', '2025-01-03'),
                        dateadd(hour, 1, TIMESTAMPTZ '2025-01-01 00:00:00+00'),
                        datediff(hour, TIMESTAMPTZ '2025-01-01 00:00:00+00', TIMESTAMPTZ '2025-01-01 02:00:00+00'),
                        datediff(hour, '2025-01-01 00:00:00-05', TIMESTAMPTZ '2025-01-01 05:00:00+00'),
                        datediff(hour, TIMESTAMPTZ '2025-01-01 05:00:00+00', '2025-01-01 00:00:00-05'),
                        datediff(hour, '2025-01-01 00:00:00-05'::varchar, TIMESTAMPTZ '2025-01-01 05:00:00+00'),
                        datediff(hour, TIMESTAMPTZ '2025-01-01 05:00:00+00', '2025-01-01 00:00:00-05'::varchar),
                        dateadd(hour, 1, TIMETZ '10:00:00+00'),
                        datediff(hour, TIMETZ '10:00:00+00', TIMETZ '12:00:00+00'),
                        datediff(hours, TIMETZ '20:00:00 PST', TIMETZ '00:58:00 EST'),
                        datediff(day, DATE '2025-01-01', TIMESTAMP '2025-01-02 12:00:00')
                    """)) {
                assertTrue(rs.next());
                assertEquals("2025-01-02 00:00:00", rs.getString(1));
                assertEquals(2L, rs.getLong(2));
                assertNotNull(rs.getTimestamp(3));
                assertEquals(2L, rs.getLong(4));
                assertEquals(0L, rs.getLong(5));
                assertEquals(0L, rs.getLong(6));
                assertEquals(0L, rs.getLong(7));
                assertEquals(0L, rs.getLong(8));
                assertNotNull(rs.getString(9));
                assertEquals(2L, rs.getLong(10));
                assertEquals(1L, rs.getLong(11));
                assertEquals(1L, rs.getLong(12));
            }

            s.execute("SET TIME ZONE 'America/New_York'");
            try (ResultSet rs = s.executeQuery("""
                    SELECT
                        datediff(day, '2025-01-01 23:00:00', '2025-01-02 01:00:00'),
                        datediff(day, TIMESTAMPTZ '2025-01-01 23:00:00-05', TIMESTAMPTZ '2025-01-02 01:00:00-05'),
                        datediff(day, '2025-01-01 23:00:00'::varchar, TIMESTAMPTZ '2025-01-02 01:00:00-05'),
                        datediff(day, TIMESTAMPTZ '2025-01-01 23:00:00-05', '2025-01-02 01:00:00'::varchar),
                        dateadd(hour, 1, TIMESTAMPTZ '2025-01-01 23:00:00-05')::text,
                        pg_typeof(dateadd(hour, 1, TIMESTAMPTZ '2025-01-01 23:00:00-05'))::text,
                        dateadd(year, 1, TIMESTAMPTZ '2024-02-29 23:00:00-05')::text,
                        dateadd(day, 1, 'today')::date = current_date + 1
                    """)) {
                assertTrue(rs.next());
                assertEquals(1L, rs.getLong(1));
                assertEquals(1L, rs.getLong(2));
                assertEquals(1L, rs.getLong(3));
                assertEquals(1L, rs.getLong(4));
                assertEquals("2025-01-02 00:00:00", rs.getString(5));
                assertEquals("timestamp without time zone", rs.getString(6));
                assertEquals("2025-03-01 23:00:00", rs.getString(7));
                assertTrue(rs.getBoolean(8));
            } finally {
                s.execute("SET TIME ZONE 'UTC'");
            }

            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String table = "date_cols_" + suffix;
            s.execute("CREATE TEMP TABLE " + table + " (day int, \"sysdate\" text, ts timestamp, d_text varchar(32))");
            s.execute("INSERT INTO " + table
                    + " (day, \"sysdate\", ts, d_text) VALUES (3, 'kept', TIMESTAMP '2025-01-01 00:00:00', '2025-01-02')");
            try (ResultSet rs = s.executeQuery(
                    "SELECT day, \"sysdate\", dateadd(day, day, ts), 'sysdate', /* sysdate */ 'dateadd(day, 1, x)', "
                            + "datediff(day, d_text, current_date) = (current_date - DATE '2025-01-02'), "
                            + "datediff(day, current_date, d_text) = (DATE '2025-01-02' - current_date), "
                            + "datediff(day, d_text, DATE '2025-01-05'), "
                            + "datediff(day, DATE '2025-01-01', d_text), "
                            + "datediff(day, d_text, TIMESTAMP '2025-01-05 12:00:00'), "
                            + "datediff(day, TIMESTAMP '2025-01-01 12:00:00', d_text), "
                            + "datediff(day, '2025-01-01', current_date) = (current_date - DATE '2025-01-01'), "
                            + "datediff(day, NULL::varchar, current_date), "
                            + "datediff(day, current_date, NULL::varchar) "
                            + "FROM " + table)) {
                assertTrue(rs.next());
                assertEquals(3, rs.getInt(1));
                assertEquals("kept", rs.getString(2));
                assertEquals("2025-01-04 00:00:00", rs.getString(3));
                assertEquals("sysdate", rs.getString(4));
                assertEquals("dateadd(day, 1, x)", rs.getString(5));
                assertTrue(rs.getBoolean(6));
                assertTrue(rs.getBoolean(7));
                assertEquals(3L, rs.getLong(8));
                assertEquals(1L, rs.getLong(9));
                assertEquals(3L, rs.getLong(10));
                assertEquals(1L, rs.getLong(11));
                assertTrue(rs.getBoolean(12));
                rs.getLong(13);
                assertTrue(rs.wasNull());
                rs.getLong(14);
                assertTrue(rs.wasNull());
            }
        }

        try (PreparedStatement ps = c.prepareStatement("SELECT dateadd(day, ?, ?::date), datediff(day, ?::date, ?::date)")) {
            ps.setLong(1, 7L);
            ps.setString(2, "2025-01-01");
            ps.setString(3, "2025-01-01");
            ps.setString(4, "2025-01-11");
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("2025-01-08 00:00:00", rs.getString(1));
                assertEquals(10L, rs.getLong(2));
            }
        }

        boolean previousAutoCommit = c.getAutoCommit();
        c.setAutoCommit(false);
        try (Statement s = c.createStatement()) {
            s.execute("SET TIME ZONE 'America/New_York'");
            String firstSysdate;
            try (ResultSet rs = s.executeQuery(
                    "SELECT sysdate::text, (transaction_timestamp()::timestamp without time zone)::text, "
                            + "(transaction_timestamp() AT TIME ZONE 'UTC')::text")) {
                assertTrue(rs.next());
                firstSysdate = rs.getString(1);
                assertEquals(rs.getString(2), firstSysdate);
                assertTrue(!rs.getString(3).equals(firstSysdate));
            }
            try (ResultSet rs = s.executeQuery("SELECT sysdate::text")) {
                assertTrue(rs.next());
                assertEquals(firstSysdate, rs.getString(1));
            }
            s.execute("SET TIME ZONE 'UTC'");
            c.commit();
        } finally {
            c.setAutoCommit(previousAutoCommit);
        }

        try (Statement s = c.createStatement()) {
            String procSuffix = UUID.randomUUID().toString().substring(0, 8);
            String procTable = "proc_date_rows_" + procSuffix;
            String procName = "proc_date_test_" + procSuffix;
            String fnName = "fn_date_test_" + procSuffix;
            try {
                s.execute("CREATE TEMP TABLE " + procTable + " (added timestamp, diff bigint, created_at timestamp)");
                s.execute("CREATE OR REPLACE PROCEDURE " + procName
                        + "(p_start DATE, OUT p_added TIMESTAMP, OUT p_diff BIGINT) AS $$ "
                        + "DECLARE v_now TIMESTAMP := SYSDATE; "
                        + "BEGIN "
                        + "p_added := DATEADD(day, 5, p_start); "
                        + "p_diff := DATEDIFF(day, p_start, p_added); "
                        + "IF SYSDATE >= TIMESTAMP '2000-01-01 00:00:00' THEN "
                        + "INSERT INTO " + procTable + " VALUES (p_added, p_diff, v_now); "
                        + "END IF; "
                        + "END; $$ LANGUAGE plpgsql");
                try (ResultSet rs = s.executeQuery("CALL " + procName + "(DATE '2025-01-10', NULL, NULL)")) {
                    assertTrue(rs.next());
                    assertEquals("2025-01-15 00:00:00", rs.getString(1));
                    assertEquals(5L, rs.getLong(2));
                }
                try (ResultSet rs = s.executeQuery("SELECT added::text, diff, created_at FROM " + procTable)) {
                    assertTrue(rs.next());
                    assertEquals("2025-01-15 00:00:00", rs.getString(1));
                    assertEquals(5L, rs.getLong(2));
                    assertNotNull(rs.getTimestamp(3));
                }
                s.execute("DO $$ BEGIN PERFORM DATEADD(day, 1, SYSDATE); END; $$");
                s.execute("CREATE OR REPLACE FUNCTION " + fnName
                        + "(p_start DATE) RETURNS TIMESTAMP LANGUAGE sql AS $$ "
                        + "SELECT DATEADD(day, 1, p_start); $$");
                try (ResultSet rs = s.executeQuery("SELECT " + fnName + "(DATE '2025-01-10')::text")) {
                    assertTrue(rs.next());
                    assertEquals("2025-01-11 00:00:00", rs.getString(1));
                }
            } finally {
                s.execute("DROP FUNCTION IF EXISTS " + fnName + "(DATE)");
                s.execute("DROP PROCEDURE IF EXISTS " + procName + "(DATE, TIMESTAMP, BIGINT)");
            }
        }
    }

    @Test
    void supportsQualifyClauseInSimpleAndExtendedQuery() throws Exception {
        for (String url : List.of(simpleQueryJdbcUrl(sharedCluster), namedPreparedJdbcUrl(sharedCluster))) {
            try (Connection c = waitForConnection(url, "admin", "Secret123")) {
                assertQualifyQueries(c);
            }
        }
    }

    private static void assertQualifyQueries(Connection c) throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String src = "q_events_" + suffix;
        String ctas = "q_dedup_" + suffix;
        String ins = "q_ins_" + suffix;
        try (Statement s = c.createStatement()) {
            s.execute("CREATE TEMP TABLE " + src + " (id INT, grp TEXT, ts INT, amt INT)");
            s.execute("INSERT INTO " + src + " VALUES "
                    + "(1, 'a', 1, 10), (1, 'a', 2, 20), (2, 'a', 3, 5), "
                    + "(3, 'b', 1, 30), (3, 'b', 4, 40), (4, 'b', 2, 15)");

            try (ResultSet rs = s.executeQuery(
                    "SELECT id, amt FROM " + src
                            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY id ORDER BY ts DESC) = 1"
                            + " ORDER BY id")) {
                assertEquals(2, rs.getMetaData().getColumnCount());
                assertEquals("id", rs.getMetaData().getColumnLabel(1));
                assertEquals("amt", rs.getMetaData().getColumnLabel(2));
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
                assertEquals(20, rs.getInt(2));
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
                assertEquals(5, rs.getInt(2));
                assertTrue(rs.next());
                assertEquals(3, rs.getInt(1));
                assertEquals(40, rs.getInt(2));
                assertTrue(rs.next());
                assertEquals(4, rs.getInt(1));
                assertEquals(15, rs.getInt(2));
                assertFalse(rs.next());
            }

            try (ResultSet rs = s.executeQuery(
                    "SELECT id, amt, ROW_NUMBER() OVER (PARTITION BY id ORDER BY ts DESC) AS rn FROM " + src
                            + " QUALIFY rn = 1 ORDER BY id")) {
                assertEquals(3, rs.getMetaData().getColumnCount());
                assertEquals("rn", rs.getMetaData().getColumnLabel(3));
                int count = 0;
                while (rs.next()) {
                    assertEquals(1, rs.getInt(3));
                    count++;
                }
                assertEquals(4, count);
            }

            try (ResultSet rs = s.executeQuery(
                    "SELECT * FROM " + src
                            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY grp ORDER BY amt DESC) = 1"
                            + " ORDER BY grp")) {
                assertEquals(4, rs.getMetaData().getColumnCount());
                assertTrue(rs.next());
                assertEquals(1, rs.getInt("id"));
                assertEquals(20, rs.getInt("amt"));
                assertTrue(rs.next());
                assertEquals(3, rs.getInt("id"));
                assertEquals(40, rs.getInt("amt"));
                assertFalse(rs.next());
            }

            try (ResultSet rs = s.executeQuery(
                    "SELECT id, SUM(amt) AS total FROM " + src
                            + " WHERE ts >= 1 GROUP BY id HAVING SUM(amt) >= 15"
                            + " QUALIFY RANK() OVER (ORDER BY SUM(amt) DESC) = 1 LIMIT 1")) {
                assertTrue(rs.next());
                assertEquals(3, rs.getInt(1));
                assertEquals(70, rs.getInt(2));
                assertFalse(rs.next());
            }

            try (ResultSet rs = s.executeQuery(
                    "WITH ranked AS (SELECT id, amt FROM " + src
                            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY id ORDER BY ts DESC) = 1)"
                            + " SELECT count(*) FROM ranked")) {
                assertTrue(rs.next());
                assertEquals(4, rs.getInt(1));
            }

            try (ResultSet rs = s.executeQuery(
                    "SELECT count(*) FROM (SELECT id FROM " + src
                            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY grp ORDER BY ts DESC) = 1) sub")) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
            }

            try (ResultSet rs = s.executeQuery(
                    "SELECT date_trunc('day', DATE '2025-01-01' + ts) AS ts, count(*) FROM " + src
                            + " GROUP BY date_trunc('day', DATE '2025-01-01' + ts)"
                            + " QUALIFY ROW_NUMBER() OVER (ORDER BY date_trunc('day', DATE '2025-01-01' + ts)) = 1")) {
                assertEquals("ts", rs.getMetaData().getColumnLabel(1));
                assertTrue(rs.next());
                assertTrue(rs.getString(1).startsWith("2025-01-02"), rs.getString(1));
                assertEquals(2, rs.getInt(2));
                assertFalse(rs.next());
            }

            try (ResultSet rs = s.executeQuery(
                    "SELECT id, SUM(amt) AS amt, CASE WHEN id > 0 THEN 1 END, CASE WHEN id < 0 THEN 1 ELSE id END FROM "
                            + src + " GROUP BY id QUALIFY RANK() OVER (ORDER BY SUM(amt) DESC) = 1")) {
                assertEquals("case", rs.getMetaData().getColumnLabel(3));
                assertEquals("id", rs.getMetaData().getColumnLabel(4));
                assertTrue(rs.next());
                assertEquals(3, rs.getInt(1));
                assertEquals(70, rs.getInt(2));
                assertFalse(rs.next());
            }

            try (ResultSet rs = s.executeQuery(
                    "SELECT id, date_trunc('hour', TIMESTAMP '2025-01-01 10:30:00' + ts * INTERVAL '1 hour') AS time FROM "
                            + src + " WHERE id = 3 QUALIFY ROW_NUMBER() OVER (ORDER BY time DESC NULLS LAST) = 1")) {
                assertEquals("time", rs.getMetaData().getColumnLabel(2));
                assertTrue(rs.next());
                assertTrue(rs.getString(2).startsWith("2025-01-01 14:00"), rs.getString(2));
                assertFalse(rs.next());
            }

            // Groups by the column, whose four values the alias would merge into three.
            try (ResultSet rs = s.executeQuery(
                    "SELECT time / 2 AS time, count(*) FROM (SELECT ts AS time FROM " + src + ") e GROUP BY time"
                            + " QUALIFY ROW_NUMBER() OVER (ORDER BY time) <= 10")) {
                int groups = 0;
                while (rs.next()) {
                    groups++;
                }
                assertEquals(4, groups);
            }

            try (ResultSet rs = s.executeQuery("SELECT zone, count(*) FROM (SELECT grp AS zone FROM " + src
                    + ") e GROUP BY zone QUALIFY ROW_NUMBER() OVER (ORDER BY zone) = 1")) {
                assertTrue(rs.next());
                assertEquals("a", rs.getString(1));
                assertEquals(3, rs.getInt(2));
                assertFalse(rs.next());
            }
            try (ResultSet rs = s.executeQuery("SELECT id FROM " + src + " WHERE TIMESTAMP '2025-01-01' + ts * INTERVAL"
                    + " '1 day' > '2025-01-03 12:00:00'::timestamp with time zone"
                    + " QUALIFY ROW_NUMBER() OVER (ORDER BY id) = 1")) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
                assertFalse(rs.next());
            }

            try (ResultSet rs = s.executeQuery("SELECT grp AS g, id AS i, SUM(amt) FROM " + src
                    + " GROUP BY GROUPING SETS ((g, i), (g)) QUALIFY ROW_NUMBER() OVER (ORDER BY SUM(amt) DESC) = 1")) {
                assertTrue(rs.next());
                assertEquals("b", rs.getString(1));
                assertEquals(85, rs.getInt(3));
                assertFalse(rs.next());
            }

            // The column id hides the alias, which would order by amt and give 40.
            try (ResultSet rs = s.executeQuery("SELECT amt AS id, ts AS seq FROM " + src
                    + " QUALIFY ROW_NUMBER() OVER (ORDER BY id DESC, seq) = 1")) {
                assertTrue(rs.next());
                assertEquals(15, rs.getInt(1));
                assertFalse(rs.next());
            }
            // Groups by the column grp, so PostgreSQL rejects the ungrouped amt as it does without QUALIFY.
            SQLException ungrouped = assertThrows(SQLException.class, () -> s.executeQuery("SELECT amt + 1 AS grp FROM "
                    + src + " GROUP BY grp QUALIFY COUNT(*) OVER () > 0"));
            assertEquals("42803", ungrouped.getSQLState());

            // A plain query and one with QUALIFY must label the same expressions alike.
            String unaliased = "SELECT 1::text, CAST(id AS bigint), (id + 1)::bigint, now()::timestamp(3) without time zone,"
                    + " DATE '2025-01-01', TRUE, trim(grp), (SELECT max(ts) FROM " + src + "), 'a'::varchar(3) FROM " + src;
            try (Statement plain = c.createStatement();
                    ResultSet expected = plain.executeQuery(unaliased);
                    ResultSet rs = s.executeQuery(unaliased + " QUALIFY ROW_NUMBER() OVER (ORDER BY id) = 1")) {
                assertEquals(9, rs.getMetaData().getColumnCount());
                for (int i = 1; i <= 9; i++) {
                    assertEquals(expected.getMetaData().getColumnLabel(i), rs.getMetaData().getColumnLabel(i));
                }
            }

            String into = "q_into_" + suffix;
            s.execute("SELECT id, 1::text, 'a'::varchar INTO TEMP TABLE " + into + " FROM " + src
                    + " QUALIFY ROW_NUMBER() OVER (PARTITION BY id ORDER BY ts DESC) = 1");
            String procedure = "q_proc_" + suffix;
            s.execute("CREATE PROCEDURE " + procedure + "() AS $$ DECLARE r RECORD; top INT; BEGIN "
                    + "SELECT id INTO top FROM " + src + " QUALIFY RANK() OVER (ORDER BY amt DESC) = 1; "
                    + "INSERT INTO " + into + " (id) VALUES (top * 100); "
                    + "FOR r IN SELECT id FROM " + src + " QUALIFY ROW_NUMBER() OVER (PARTITION BY grp ORDER BY ts) = 1 "
                    + "LOOP INSERT INTO " + into + " (id) VALUES (r.id * 10); END LOOP; END; $$ LANGUAGE plpgsql");
            try {
                s.execute("CALL " + procedure + "()");
                try (ResultSet rs = s.executeQuery("SELECT string_agg(id::text, ',' ORDER BY id) FROM " + into)) {
                    assertTrue(rs.next());
                    assertEquals("1,2,3,4,10,30,300", rs.getString(1));
                }
            } finally {
                s.execute("DROP PROCEDURE " + procedure + "()");
            }

            s.execute("CREATE TEMP TABLE " + ctas + " AS SELECT id, amt FROM " + src
                    + " QUALIFY ROW_NUMBER() OVER (PARTITION BY id ORDER BY ts DESC) = 1");
            try (ResultSet rs = s.executeQuery("SELECT count(*) FROM " + ctas)) {
                assertTrue(rs.next());
                assertEquals(4, rs.getInt(1));
            }

            s.execute("CREATE TEMP TABLE " + ins + " (id INT, amt INT)");
            s.execute("INSERT INTO " + ins + " SELECT id, amt FROM " + src
                    + " QUALIFY ROW_NUMBER() OVER (PARTITION BY id ORDER BY ts DESC) = 1");
            try (ResultSet rs = s.executeQuery("SELECT count(*) FROM " + ins)) {
                assertTrue(rs.next());
                assertEquals(4, rs.getInt(1));
            }

            try (ResultSet rs = s.executeQuery(
                    "SELECT * FROM (SELECT id, amt FROM " + src + ") s"
                            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY s.id ORDER BY s.amt DESC) = 1"
                            + " ORDER BY id")) {
                assertEquals(2, rs.getMetaData().getColumnCount());
                assertTrue(rs.next());
                assertEquals(1, rs.getInt("id"));
                assertEquals(20, rs.getInt("amt"));
            }

            try (ResultSet rs = s.executeQuery(
                    "SELECT s.* FROM (SELECT id, amt FROM " + src + ") s"
                            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY s.id ORDER BY s.amt DESC) = 1"
                            + " ORDER BY id")) {
                assertEquals(2, rs.getMetaData().getColumnCount());
                assertTrue(rs.next());
                assertEquals(1, rs.getInt("id"));
                assertEquals(20, rs.getInt("amt"));
            }

            try (ResultSet rs = s.executeQuery(
                    "WITH c AS (SELECT id, amt FROM " + src + ") SELECT * FROM c"
                            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY id ORDER BY amt DESC) = 1")) {
                assertEquals(2, rs.getMetaData().getColumnCount());
                int count = 0;
                while (rs.next()) {
                    count++;
                }
                assertEquals(4, count);
            }

            try (ResultSet rs = s.executeQuery(
                    "SELECT DISTINCT t.grp FROM " + src + " t"
                            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY t.id ORDER BY t.ts DESC) = 1"
                            + " ORDER BY t.grp")) {
                assertTrue(rs.next());
                assertEquals("a", rs.getString(1));
                assertTrue(rs.next());
                assertEquals("b", rs.getString(1));
                assertFalse(rs.next());
            }

            try (ResultSet rs = s.executeQuery(
                    "SELECT DISTINCT ON (t.grp) t.grp, t.id FROM " + src + " t"
                            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY t.id ORDER BY t.ts DESC) = 1"
                            + " ORDER BY t.grp, t.amt DESC")) {
                assertTrue(rs.next());
                assertEquals("a", rs.getString(1));
                assertEquals(1, rs.getInt(2));
                assertTrue(rs.next());
                assertEquals("b", rs.getString(1));
                assertEquals(3, rs.getInt(2));
                assertFalse(rs.next());
            }

            try (ResultSet rs = s.executeQuery(
                    "SELECT id FROM " + src
                            + " WINDOW w AS (PARTITION BY grp ORDER BY amt DESC)"
                            + " QUALIFY ROW_NUMBER() OVER w = 1 ORDER BY id")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
                assertTrue(rs.next());
                assertEquals(3, rs.getInt(1));
                assertFalse(rs.next());
            }

            try (ResultSet rs = s.executeQuery(
                    "SELECT id FROM " + src + " WHERE grp = 'a'"
                            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY id ORDER BY ts DESC) = 1"
                            + " UNION ALL SELECT id FROM " + src + " WHERE grp = 'b'"
                            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY id ORDER BY ts DESC) = 1"
                            + " ORDER BY id")) {
                int count = 0;
                while (rs.next()) {
                    count++;
                }
                assertEquals(4, count);
            }

            String view = "q_view_" + suffix;
            s.execute("CREATE TEMP VIEW " + view + " AS SELECT id, amt FROM " + src
                    + " QUALIFY ROW_NUMBER() OVER (PARTITION BY id ORDER BY ts DESC) = 1");
            try (ResultSet rs = s.executeQuery("SELECT count(*) FROM " + view)) {
                assertTrue(rs.next());
                assertEquals(4, rs.getInt(1));
            }

            String qCol = "q_col_" + suffix;
            s.execute("CREATE TEMP TABLE " + qCol + " (id INT, qualify INT)");
            s.execute("INSERT INTO " + qCol + " VALUES (1, 1), (2, 0)");
            try (ResultSet rs = s.executeQuery("SELECT id FROM " + qCol + " WHERE qualify = 1")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
                assertFalse(rs.next());
            }
        }
    }
}
