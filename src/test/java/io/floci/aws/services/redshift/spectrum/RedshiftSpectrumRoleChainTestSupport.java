package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.floci.duck.FlociDuckClient.S3Credentials;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Column;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.glue.model.Partition;
import io.floci.aws.services.glue.model.StorageDescriptor;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.lakeformation.LakeFormationAuthorizer;
import io.floci.aws.services.redshift.proxy.RedshiftRoleChainFixture;
import io.floci.aws.services.redshift.proxy.RedshiftRoleChainFixture.RoleChain;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * An external table whose bucket another account owns than the one its {@code IAM_ROLE} ends in, read
 * through the real S3 and IAM. A stand-in for floci-duck sends the requests of a transfer over HTTP, signed as the
 * materializer asks, so S3 and the enforcement filter decide them as they would DuckDB's. Each subclass runs this under
 * one enforcement mode.
 */
abstract class RedshiftSpectrumRoleChainTestSupport {

    private static final String CLUSTER_ACCOUNT = "000000000000";
    private static final String ROLE_ACCOUNT = "000000000975";
    private static final String BUCKET_ACCOUNT = "000000000976";
    private static final String TABLE = "events";
    private static final Pattern OBJECT_URI = Pattern.compile("s3://([^/']+)/([^']+)");

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    S3Service s3;

    @Inject
    IamService iam;

    @Inject
    GlueService glue;

    @Inject
    ExternalGlueCatalog catalog;

    @Inject
    EmulatorConfig config;

    @Inject
    LakeFormationAuthorizer lakeFormation;

    private RedshiftRoleChainFixture chains;
    private S3Credentials lastReader;
    private S3Credentials lastWriter;

    @BeforeEach
    void createFixture() {
        chains = new RedshiftRoleChainFixture(endpoint.getPort(), cleanup, s3, iam);
    }

    /** What keeps rows already loaded, each of which a revoked role must not reach. */
    enum Held {
        /** The fingerprint of a table loaded whole. */
        TABLE,
        /** The partitions loaded so far. */
        PARTITIONS,
        /** A load of an extended query cycle that has not committed. */
        PENDING
    }

    @Test
    void coldLoadReadsAsTheLastRoleAndKeepsScratchInTheClustersAccount() {
        Setup setup = setUp(Held.TABLE);

        assertEquals(ExternalTableMaterializer.Outcome.LOADED, setup.query());

        assertEquals(List.of("1,10\n"), setup.backend.copied);
        assertTrue(ownsScratchBucket(CLUSTER_ACCOUNT));
        assertFalse(ownsScratchBucket(ROLE_ACCOUNT));
        assertTrue(RequestScopes.callAs(CLUSTER_ACCOUNT,
                () -> iam.findSecretKey(lastWriter.accessKeyId(), lastWriter.sessionToken())).isEmpty());
    }

    @Test
    void aRoleOfTheClustersAccountReadsAndWritesScratchAsItself() {
        String suffix = EnforcementFixtures.uniqueName("t");
        String role = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), CLUSTER_ACCOUNT, "/",
                "spectrum-own-" + suffix,
                EnforcementFixtures.serviceTrust("redshift.amazonaws.com"),
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow",
                        List.of("s3:ListBucket", "s3:GetObject"), "*")));
        Setup setup = setUp(Held.TABLE, suffix, role, new RoleChain(role, role));

        assertEquals(ExternalTableMaterializer.Outcome.LOADED, setup.query());

        assertEquals(List.of("1,10\n"), setup.backend.copied);
        assertEquals(lastReader, lastWriter);
        assertTrue(lastReader.accessKeyId().startsWith("ASIA"), lastReader.toString());
    }

    @ParameterizedTest
    @EnumSource(Held.class)
    void aRevokeStopsTheNextQueryOfHeldRows(Held held) {
        Setup setup = setUp(held);
        assertEquals(ExternalTableMaterializer.Outcome.LOADED, setup.query());
        assertEquals(ExternalTableMaterializer.Outcome.CURRENT, setup.query());

        RequestScopes.runAs(BUCKET_ACCOUNT, () -> s3.deleteBucketPolicy(setup.bucket));
        setup.assertRefused();
        setup.allowLastRole();
        assertEquals(ExternalTableMaterializer.Outcome.CURRENT, setup.query());

        String lastRole = AwsArnShapes.roleName(AwsArnUtils.parse(setup.chain.lastArn())).orElseThrow();
        EnforcementFixtures.query(endpoint.getPort(), EnforcementFixtures.auth(ROLE_ACCOUNT, "iam"),
                "UpdateAssumeRolePolicy", "RoleName", lastRole,
                "PolicyDocument", EnforcementFixtures.serviceTrust("lambda.amazonaws.com"))
                .statusCode(200);
        setup.assertRefused();
        assertEquals(List.of("1,10\n"), setup.backend.copied);
    }

    private boolean ownsScratchBucket(String accountId) {
        return RequestScopes.callAs(accountId,
                () -> s3.isScratchBucket(S3Service.REDSHIFT_SPECTRUM_SCRATCH_BUCKET, accountId));
    }

    private Setup setUp(Held held) {
        String suffix = EnforcementFixtures.uniqueName("t");
        RoleChain chain = RedshiftRoleChainFixture.createChain(cleanup, endpoint.getPort(), ROLE_ACCOUNT,
                "spectrum", suffix, List.of("s3:ListBucket", "s3:GetObject"));
        return setUp(held, suffix, chain.value(), chain);
    }

    private Setup setUp(Held held, String suffix, String iamRole, RoleChain chain) {
        String bucket = "rs-spectrum-" + suffix;
        String key = held == Held.PARTITIONS ? "events/day=1/part.csv" : "events/part.csv";
        chains.createBucketAs(BUCKET_ACCOUNT, bucket);
        chains.putObjectAs(BUCKET_ACCOUNT, bucket, key, "1,10\n");

        String database = ("spectrum_" + suffix).replace('-', '_');
        RequestScopes.runAs(CLUSTER_ACCOUNT, () -> createTable(database, bucket, held == Held.PARTITIONS));
        cleanup.register(() -> RequestScopes.runAs(CLUSTER_ACCOUNT, () -> glue.deleteDatabase(database)));

        ExternalSchemaBinding binding = new ExternalSchemaBinding(CLUSTER_ACCOUNT, CLUSTER_ACCOUNT + ":" + suffix,
                "dev", "lake", database, iamRole, chain.firstArn());
        Setup setup = new Setup(chain, bucket, binding, new CapturingBackend(held != Held.PENDING),
                new ExternalTableMaterializer(duckOverHttp(), catalog, s3, iam, config, lakeFormation));
        setup.allowLastRole();
        return setup;
    }

    private void createTable(String databaseName, String bucket, boolean partitioned) {
        Database database = new Database();
        database.setName(databaseName);
        glue.createDatabase(database);
        Table table = new Table();
        table.setName(TABLE);
        table.setStorageDescriptor(csvAt("s3://" + bucket + "/events/"));
        if (partitioned) {
            table.setPartitionKeys(List.of(column("day", "int")));
        }
        glue.createTable(databaseName, table);
        if (partitioned) {
            Partition partition = new Partition();
            partition.setValues(List.of("1"));
            partition.setStorageDescriptor(csvAt("s3://" + bucket + "/events/day=1/"));
            glue.createPartition(databaseName, TABLE, partition);
        }
    }

    private static StorageDescriptor csvAt(String location) {
        StorageDescriptor descriptor = new StorageDescriptor();
        descriptor.setInputFormat("org.apache.hadoop.mapred.TextInputFormat");
        descriptor.setLocation(location);
        descriptor.setColumns(List.of(column("id", "int"), column("amount", "int")));
        return descriptor;
    }

    private static Column column(String name, String type) {
        Column column = new Column();
        column.setName(name);
        column.setType(type);
        return column;
    }

    private FlociDuckClient duckOverHttp() {
        FlociDuckClient duck = mock(FlociDuckClient.class);
        doAnswer(call -> transfer(call.getArgument(0), call.getArgument(2), call.getArgument(3), call.getArgument(4)))
                .when(duck).executeAs(anyString(), any(), anyString(), any(), any());
        return duck;
    }

    /** Copies every object {@code sql} names to {@code output}, read as {@code reader} and written as {@code writer}. */
    private Void transfer(String sql, String output, S3Credentials reader, S3Credentials writer) {
        lastReader = reader;
        lastWriter = writer;
        StringBuilder rows = new StringBuilder();
        Matcher object = OBJECT_URI.matcher(sql);
        while (object.find()) {
            Response read = given().port(endpoint.getPort()).filter(signer(reader)).urlEncodingEnabled(false)
                    .when().get(path(object));
            requireOk(read, "GET " + object.group());
            rows.append(read.asString());
        }
        Matcher target = OBJECT_URI.matcher(output);
        assertTrue(target.matches(), output);
        requireOk(given().port(endpoint.getPort()).filter(signer(writer)).body(rows.toString()).when().put(path(target)),
                "PUT " + output);
        return null;
    }

    private static String path(Matcher object) {
        return "/" + object.group(1) + "/" + object.group(2).replace("=", "%3D");
    }

    private static S3RequestSigner signer(S3Credentials credentials) {
        return S3RequestSigner.signedAs(credentials.accessKeyId(), credentials.secretAccessKey(),
                credentials.sessionToken());
    }

    private static void requireOk(Response response, String request) {
        if (response.statusCode() != 200) {
            throw new IllegalStateException("floci-duck execute returned HTTP 500: HTTP Error: HTTP "
                    + response.statusCode() + " on " + request + ": " + response.asString());
        }
    }

    private final class Setup {
        private final RoleChain chain;
        private final String bucket;
        private final ExternalSchemaBinding binding;
        private final CapturingBackend backend;
        private final ExternalTableMaterializer materializer;

        private Setup(RoleChain chain, String bucket, ExternalSchemaBinding binding, CapturingBackend backend,
                      ExternalTableMaterializer materializer) {
            this.chain = chain;
            this.bucket = bucket;
            this.binding = binding;
            this.backend = backend;
            this.materializer = materializer;
        }

        private void allowLastRole() {
            chains.allowReadAs(BUCKET_ACCOUNT, bucket, chain.lastArn());
        }

        private ExternalTableMaterializer.Outcome query() {
            SpectrumSession session = new SpectrumSession(CLUSTER_ACCOUNT, binding.clusterKey(), "dev",
                    List.of(chain.firstArn()), false);
            return RequestScopes.callAs(CLUSTER_ACCOUNT,
                    () -> materializer.ensureCurrent(backend, session, binding, TABLE));
        }

        private void assertRefused() {
            SpectrumSqlException refused = assertThrows(SpectrumSqlException.class, this::query);
            assertEquals("42501", refused.sqlState(), refused.getMessage());
        }
    }

    /** Keeps what a load copies into PostgreSQL. */
    private static final class CapturingBackend implements BackendSql {
        private final List<String> copied = new ArrayList<>();
        private final boolean publishes;

        private CapturingBackend(boolean publishes) {
            this.publishes = publishes;
        }

        @Override
        public boolean permitsCachePublication() {
            return publishes;
        }

        @Override
        public void execute(String sql) {
            // Only what is copied matters here: no PostgreSQL holds the table.
        }

        @Override
        public long copyIn(String copySql, InputStream data) {
            try {
                copied.add(new String(data.readAllBytes(), StandardCharsets.UTF_8));
                return 1;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
