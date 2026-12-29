package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.glue.model.Partition;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3IamEnforcementProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.List;
import java.util.function.Supplier;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The Glue Data Catalog of an external schema is the one of the account its {@code CATALOG_ROLE} chain ends in, and
 * with IAM enforcement on each statement needs the last role's identity policy, and the catalog's resource policy, to
 * allow its Glue action.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class RedshiftExternalCatalogRoleIntegrationTest {

    private static final String CLUSTER_ACCOUNT = "000000000000";
    private static final String CATALOG_ACCOUNT = "000000000974";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    GlueService glue;

    @Inject
    ExternalGlueCatalog catalog;

    @Test
    void aCatalogRoleChainReadsTheOtherAccountsCatalog() {
        String database = databaseWithTable();
        String last = EnforcementFixtures.uniqueName("catalog-last");
        ExternalSchemaBinding binding = chainedSchema(database, last, List.of("glue:GetTable", "glue:GetDatabase"));
        SpectrumSession session = session(binding);

        assertThat(asCluster(() -> catalog.getTable(binding, session.roleCaller(), "orders")).getName(),
                equalTo("orders"));
        assertThat(asCluster(() -> catalog.getDatabase(binding, session.roleCaller())).getName(), equalTo(database));
        assertThat(asCluster(() -> catalog.listing(binding, session.roleCaller())).tables(), equalTo(List.of()));
        assertRefused("glue:DeleteTable", () -> {
            catalog.requireMayDeleteTable(binding, session.roleCaller(), "orders");
            return null;
        });

        AwsException ownCatalog = assertThrows(AwsException.class,
                () -> asCluster(() -> glue.getDatabase(database)));
        assertThat(ownCatalog.getErrorCode(), equalTo("EntityNotFoundException"));
    }

    @Test
    void revokingTheRolesPolicyStopsTheNextRequest() {
        String database = databaseWithTable();
        String last = EnforcementFixtures.uniqueName("catalog-last");
        ExternalSchemaBinding binding = chainedSchema(database, last, List.of("glue:GetTable"));
        SpectrumSession session = session(binding);
        asCluster(() -> catalog.getTable(binding, session.roleCaller(), "orders"));

        EnforcementFixtures.query(endpoint.getPort(), EnforcementFixtures.auth(CATALOG_ACCOUNT, "iam"),
                "PutRolePolicy", "RoleName", last, "PolicyName", "p", "PolicyDocument",
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "glue:GetDatabase", "*")))
                .statusCode(200);

        assertRefused("glue:GetTable", () -> catalog.getTable(binding, session.roleCaller(), "orders"));
    }

    @Test
    void theCatalogsResourcePolicyMayDenyTheRole() {
        String database = databaseWithTable();
        String last = EnforcementFixtures.uniqueName("catalog-last");
        ExternalSchemaBinding binding = chainedSchema(database, last, List.of("glue:GetTable"));
        SpectrumSession session = session(binding);
        asCluster(() -> catalog.getTable(binding, session.roleCaller(), "orders"));

        String policy = EnforcementFixtures.policyOf("""
                {"Effect":"Deny","Principal":{"AWS":"arn:aws:iam::%s:role/%s"},"Action":"glue:GetTable",
                 "Resource":"arn:aws:glue:us-east-1:%s:*"}""".formatted(CATALOG_ACCOUNT, last, CATALOG_ACCOUNT));
        RequestScopes.runAs(CATALOG_ACCOUNT, () -> {
            glue.putResourcePolicy(policy, null, null, null);
        });
        cleanup.register(() -> RequestScopes.runAs(CATALOG_ACCOUNT, () -> glue.deleteResourcePolicy(null)));

        assertRefused("glue:GetTable", () -> catalog.getTable(binding, session.roleCaller(), "orders"));
    }

    @Test
    void writesLandInTheOtherAccountsCatalogAndNeedTheExactResources() {
        String database = EnforcementFixtures.uniqueName("catalog").replace('-', '_');
        String arn = "arn:aws:glue:us-east-1:" + CATALOG_ACCOUNT + ":";
        List<String> actions = List.of("glue:GetDatabase", "glue:CreateDatabase", "glue:CreateTable",
                "glue:GetPartitions", "glue:BatchCreatePartition", "glue:DeleteTable");
        ExternalSchemaBinding binding = chainedSchema(database, EnforcementFixtures.uniqueName("catalog-last"),
                String.join(",",
                        EnforcementFixtures.statement("Allow", actions, arn + "catalog"),
                        EnforcementFixtures.statement("Allow", actions, arn + "database/" + database),
                        EnforcementFixtures.statement("Allow", actions, arn + "table/" + database + "/orders")));
        SpectrumSession session = session(binding);
        Partition partition = new Partition();
        partition.setValues(List.of("2026-12-29"));

        cleanup.register(() -> RequestScopes.runAs(CATALOG_ACCOUNT, () -> glue.deleteDatabase(database)));
        asCluster(() -> {
            catalog.createDatabase(binding, session.roleCaller());
            catalog.createTable(binding, session.roleCaller(), table("orders"));
            catalog.requireMayCreatePartitions(binding, session.roleCaller(), "orders", List.of(partition));
            catalog.requireMayDeleteTable(binding, session.roleCaller(), "orders");
            return null;
        });

        assertThat(asCluster(() -> catalog.getPartitions(binding, session.roleCaller(), "orders")),
                equalTo(List.of()));
        assertThat(RequestScopes.callAs(CATALOG_ACCOUNT, () -> glue.getTable(database, "orders")).getName(),
                equalTo("orders"));
        AwsException ownCatalog = assertThrows(AwsException.class,
                () -> asCluster(() -> glue.getDatabase(database)));
        assertThat(ownCatalog.getErrorCode(), equalTo("EntityNotFoundException"));
        assertRefused("glue:CreateTable", () -> {
            catalog.createTable(binding, session.roleCaller(), table("customers"));
            return null;
        });
        assertRefused("glue:BatchCreatePartition", () -> {
            catalog.requireMayCreatePartitions(binding, session.roleCaller(), "customers", List.of(partition));
            return null;
        });
    }

    private static Table table(String name) {
        Table table = new Table();
        table.setName(name);
        return table;
    }

    private String databaseWithTable() {
        String name = EnforcementFixtures.uniqueName("catalog").replace('-', '_');
        RequestScopes.runAs(CATALOG_ACCOUNT, () -> {
            Database database = new Database();
            database.setName(name);
            glue.createDatabase(database);
            glue.createTable(name, table("orders"));
        });
        cleanup.register(() -> RequestScopes.runAs(CATALOG_ACCOUNT, () -> glue.deleteDatabase(name)));
        return name;
    }

    /** A schema whose catalog is read through a role of the cluster's account and then {@code lastName}. */
    private ExternalSchemaBinding chainedSchema(String database, String lastName, List<String> actions) {
        return chainedSchema(database, lastName, EnforcementFixtures.statement("Allow", actions, "*"));
    }

    private ExternalSchemaBinding chainedSchema(String database, String lastName, String statements) {
        String lastArn = "arn:aws:iam::" + CATALOG_ACCOUNT + ":role/" + lastName;
        String first = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), CLUSTER_ACCOUNT, "/",
                EnforcementFixtures.uniqueName("catalog-first"),
                EnforcementFixtures.serviceTrust("redshift.amazonaws.com"),
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "sts:AssumeRole", lastArn)));
        EnforcementFixtures.createRole(cleanup, endpoint.getPort(), CATALOG_ACCOUNT, "/", lastName,
                EnforcementFixtures.trustPolicy("{\"AWS\":\"" + first + "\"}"),
                EnforcementFixtures.policyOf(statements));
        return new ExternalSchemaBinding(CLUSTER_ACCOUNT, CLUSTER_ACCOUNT + ":cluster-1", "dev", "lake", database,
                first, first + "," + lastArn);
    }

    private static SpectrumSession session(ExternalSchemaBinding binding) {
        return new SpectrumSession(CLUSTER_ACCOUNT, binding.clusterKey(), "dev", List.of(binding.iamRoleArn()),
                false);
    }

    private static <T> T asCluster(Supplier<T> body) {
        return RequestScopes.callAs(CLUSTER_ACCOUNT, body);
    }

    private static void assertRefused(String action, Supplier<?> request) {
        SpectrumSqlException refused = assertThrows(SpectrumSqlException.class, () -> asCluster(request));
        assertThat(refused.getMessage(), refused.sqlState(), equalTo("42501"));
        assertThat(refused.getMessage(), containsString(action));
    }
}
