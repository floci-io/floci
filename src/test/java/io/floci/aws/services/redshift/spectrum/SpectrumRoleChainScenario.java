package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.config.EmulatorConfig;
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
import io.restassured.response.Response;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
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
 * materializer asks, so S3 and the enforcement filter decide them as they would DuckDB's.
 */
@Dependent
class SpectrumRoleChainScenario {

    private static final String CLUSTER_ACCOUNT = "000000000000";
    private static final String ROLE_ACCOUNT = "000000000975";
    private static final String BUCKET_ACCOUNT = "000000000976";
    private static final String TABLE = "events";
    private static final Pattern OBJECT_URI = Pattern.compile("s3://([^/']+)/([^']+)");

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

    private S3Credentials lastReader;
    private S3Credentials lastWriter;

    /** What keeps rows already loaded, each of which a revoked role must not reach. */
    enum Held {
        /** The fingerprint of a table loaded whole. */
        TABLE,
        /** The partitions loaded so far. */
        PARTITIONS,
        /** A load of an extended query cycle that has not committed. */
        PENDING
    }

    void coldLoadReadsAsTheLastRoleAndKeepsScratchInTheClustersAccount(int port, PartitionCleanup cleanup) {
        Setup setup = setUp(port, cleanup, Held.TABLE);

        assertEquals(ExternalTableMaterializer.Outcome.LOADED, setup.query());

        assertEquals(List.of("1,10\n"), setup.backend.copied);
        assertTrue(ownsScratchBucket(CLUSTER_ACCOUNT));
        assertFalse(ownsScratchBucket(ROLE_ACCOUNT));
        assertTrue(RequestScopes.callAs(CLUSTER_ACCOUNT,
                () -> iam.findSecretKey(lastWriter.accessKeyId(), lastWriter.sessionToken())).isEmpty());
    }

    void aRoleOfTheClustersAccountReadsAndWritesScratchAsItself(int port, PartitionCleanup cleanup) {
        String suffix = EnforcementFixtures.uniqueName("t");
        String role = EnforcementFixtures.createRole(cleanup, port, CLUSTER_ACCOUNT, "/", "spectrum-own-" + suffix,
                EnforcementFixtures.serviceTrust("redshift.amazonaws.com"),
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow",
                        List.of("s3:ListBucket", "s3:GetObject"), "*")));
        Setup setup = setUp(port, cleanup, Held.TABLE, suffix, role, new RoleChain(role, role));

        assertEquals(ExternalTableMaterializer.Outcome.LOADED, setup.query());

        assertEquals(List.of("1,10\n"), setup.backend.copied);
        assertEquals(lastReader, lastWriter);
        assertTrue(lastReader.accessKeyId().startsWith("ASIA"), lastReader.toString());
    }

    void aRevokeStopsTheNextQueryOfHeldRows(int port, PartitionCleanup cleanup, Held held) {
        Setup setup = setUp(port, cleanup, held);
        assertEquals(ExternalTableMaterializer.Outcome.LOADED, setup.query());
        assertEquals(ExternalTableMaterializer.Outcome.CURRENT, setup.query());

        RequestScopes.runAs(BUCKET_ACCOUNT, () -> s3.deleteBucketPolicy(setup.bucket));
        setup.assertRefused();
        setup.allowLastRole();
        assertEquals(ExternalTableMaterializer.Outcome.CURRENT, setup.query());

        String lastRole = AwsArnUtils.parse(setup.chain.lastArn()).resource().substring("role/".length());
        EnforcementFixtures.query(port, EnforcementFixtures.auth(ROLE_ACCOUNT, "iam"), "UpdateAssumeRolePolicy",
                "RoleName", lastRole, "PolicyDocument", EnforcementFixtures.serviceTrust("lambda.amazonaws.com"))
                .statusCode(200);
        setup.assertRefused();
        assertEquals(List.of("1,10\n"), setup.backend.copied);
    }

    private boolean ownsScratchBucket(String accountId) {
        return RequestScopes.callAs(accountId,
                () -> s3.isScratchBucket(S3Service.REDSHIFT_SPECTRUM_SCRATCH_BUCKET, accountId));
    }

    private Setup setUp(int port, PartitionCleanup cleanup, Held held) {
        String suffix = EnforcementFixtures.uniqueName("t");
        RoleChain chain = RedshiftRoleChainFixture.createChain(cleanup, port, ROLE_ACCOUNT, "spectrum", suffix,
                List.of("s3:ListBucket", "s3:GetObject"));
        return setUp(port, cleanup, held, suffix, chain.value(), chain);
    }

    private Setup setUp(int port, PartitionCleanup cleanup, Held held, String suffix, String iamRole, RoleChain chain) {
        String bucket = "rs-spectrum-" + suffix;
        String key = held == Held.PARTITIONS ? "events/day=1/part.csv" : "events/part.csv";
        RequestScopes.runAs(BUCKET_ACCOUNT, () -> {
            s3.createBucket(bucket, "us-east-1");
            s3.putObject(bucket, key, "1,10\n".getBytes(StandardCharsets.UTF_8), "text/csv", null);
        });
        cleanup.register(() -> RequestScopes.runAs(BUCKET_ACCOUNT, () -> {
            s3.deleteObject(bucket, key);
            s3.deleteBucket(bucket);
        }));

        String database = ("spectrum_" + suffix).replace('-', '_');
        RequestScopes.runAs(CLUSTER_ACCOUNT, () -> createTable(database, bucket, held == Held.PARTITIONS));
        cleanup.register(() -> RequestScopes.runAs(CLUSTER_ACCOUNT, () -> glue.deleteDatabase(database)));

        ExternalSchemaBinding binding = new ExternalSchemaBinding(CLUSTER_ACCOUNT, CLUSTER_ACCOUNT + ":" + suffix,
                "dev", "lake", database, iamRole, chain.firstArn());
        Setup setup = new Setup(chain, bucket, binding, new CapturingBackend(held != Held.PENDING),
                new ExternalTableMaterializer(duckOverHttp(port), catalog, s3, iam, config, lakeFormation));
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

    private FlociDuckClient duckOverHttp(int port) {
        FlociDuckClient duck = mock(FlociDuckClient.class);
        doAnswer(call -> {
            S3Credentials account = new S3Credentials(call.getArgument(3), "test", null);
            return transfer(port, call.getArgument(0), call.getArgument(2), account, account);
        }).when(duck).execute(anyString(), any(), anyString(), anyString());
        doAnswer(call -> {
            S3Credentials role = new S3Credentials(call.getArgument(3), call.getArgument(4), call.getArgument(5));
            return transfer(port, call.getArgument(0), call.getArgument(2), role, role);
        }).when(duck).execute(anyString(), any(), anyString(), anyString(), anyString(), anyString());
        doAnswer(call -> transfer(port, call.getArgument(2), call.getArgument(4), call.getArgument(0),
                call.getArgument(1))).when(duck).executeAs(any(), any(), anyString(), any(), anyString());
        return duck;
    }

    /** Reads every object {@code sql} names as {@code reader}, and writes their bytes to {@code output} as {@code writer}. */
    private Void transfer(int port, String sql, String output, S3Credentials reader, S3Credentials writer) {
        lastReader = reader;
        lastWriter = writer;
        StringBuilder rows = new StringBuilder();
        Matcher object = OBJECT_URI.matcher(sql);
        while (object.find()) {
            Response read = given().port(port).filter(signer(reader)).urlEncodingEnabled(false)
                    .when().get(path(object));
            requireOk(read, "GET " + object.group());
            rows.append(read.asString());
        }
        Matcher target = OBJECT_URI.matcher(output);
        assertTrue(target.matches(), output);
        requireOk(given().port(port).filter(signer(writer)).body(rows.toString()).when().put(path(target)),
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
            RequestScopes.runAs(BUCKET_ACCOUNT, () -> s3.putBucketPolicy(bucket, """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},
                    "Action":["s3:ListBucket","s3:GetObject"],
                    "Resource":["arn:aws:s3:::%s","arn:aws:s3:::%s/*"]}]}""".formatted(chain.lastArn(), bucket, bucket)));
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
