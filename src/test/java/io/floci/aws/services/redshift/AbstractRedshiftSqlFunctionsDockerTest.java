package io.floci.aws.services.redshift;

import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.RedshiftTestCluster;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** Shared Docker PostgreSQL 15 cluster setup and expression helper for Redshift SQL function tests. */
abstract class AbstractRedshiftSqlFunctionsDockerTest {

    @Inject
    RedshiftService service;

    private RedshiftTestCluster cluster;

    @BeforeAll
    static void requireDocker() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(),
                "Docker daemon must be available for Redshift integration tests");
    }

    @AfterEach
    void cleanUp() {
        if (cluster != null) {
            cluster.close();
        }
    }

    protected Connection connect(String prefix) throws SQLException {
        cluster = RedshiftTestCluster.create(service, prefix);
        return cluster.connect(RedshiftTestCluster.MASTER_USER);
    }

    /** The value of an expression as the database writes it, so a result does not depend on how the driver reads its type. */
    protected static String text(Statement statement, String expression) throws SQLException {
        try (ResultSet rows = statement.executeQuery("SELECT (" + expression + ")::varchar")) {
            assertTrue(rows.next(), expression);
            return rows.getString(1);
        }
    }
}
