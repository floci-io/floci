package io.floci.aws.testing;

import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.services.rds.container.RdsBackendConnector;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbInstance;
import io.restassured.RestAssured;
import io.restassured.specification.RequestSpecification;
import org.jboss.logging.Logger;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.retry.backoff.FixedDelayBackoffStrategy;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.RdsClientBuilder;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.DbInstanceNotFoundException;
import software.amazon.awssdk.services.rds.model.RdsException;
import software.amazon.awssdk.services.rds.model.VpcSecurityGroupMembership;

import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static io.restassured.RestAssured.given;
import static io.restassured.http.ContentType.URLENC;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public final class RdsRequests {
    private static final Logger LOG = Logger.getLogger(RdsRequests.class);

    private RdsRequests() {}

    public static RequestSpecification rds(String action) {
        return rds(action, "test");
    }

    public static RequestSpecification rds(String action, String accessKey) {
        return given().header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=" + accessKey + "/20261011/us-east-1/rds/aws4_request")
                .contentType(URLENC).formParam("Action", action).formParam("Version", "2014-10-31");
    }

    public static RdsClient rdsClient(String region, String account) {
        return rdsClientBuilder(region, account).build();
    }

    /** Keeps synchronous Docker startup within one bounded request, without replaying a create. */
    public static RdsClient rdsDockerClient(String region, String account) {
        Duration requestBudget = Duration.ofSeconds(90);
        return rdsClientBuilder(region, account)
                .httpClientBuilder(UrlConnectionHttpClient.builder().socketTimeout(requestBudget))
                .overrideConfiguration(c -> c.apiCallTimeout(requestBudget)
                        .retryStrategy(StandardRetryStrategy.builder().maxAttempts(1).build()))
                .build();
    }

    /** A client failure does not establish that server-side creation finished. */
    public static void cleanupDockerInstance(RdsClient client, String id,
                                             RuntimeException createFailure, Duration budget) {
        try {
            if (createFailure instanceof RdsException) {
                try {
                    client.deleteDBInstance(b -> b.dbInstanceIdentifier(id).skipFinalSnapshot(true));
                } catch (DbInstanceNotFoundException expected) {
                    // The server rejected creation and completed its rollback.
                    LOG.debugv("Rejected RDS test instance {0} is absent", id);
                }
            } else {
                long deadline = System.nanoTime() + budget.toNanos();
                await().pollDelay(Duration.ZERO).atMost(budget)
                        .ignoreExceptionsMatching(DbInstanceNotFoundException.class::isInstance)
                        .untilAsserted(() -> client.deleteDBInstance(b -> b.dbInstanceIdentifier(id)
                                .skipFinalSnapshot(true).overrideConfiguration(c -> c.apiCallTimeout(
                                        Duration.ofNanos(Math.max(1, deadline - System.nanoTime()))))));
            }
        } catch (RuntimeException cleanupFailure) {
            if (createFailure == null) {
                throw cleanupFailure;
            }
            createFailure.addSuppressed(cleanupFailure);
        }
    }

    /** The ids of the VPC security groups {@code DescribeDBInstances} reports for DB instance {@code id}. */
    public static List<String> vpcSecurityGroupIds(RdsClient client, String id) {
        return client.describeDBInstances(request -> request.dbInstanceIdentifier(id)).dbInstances().getFirst()
                .vpcSecurityGroups().stream().map(VpcSecurityGroupMembership::vpcSecurityGroupId).toList();
    }

    /**
     * Two CloudFormation resources, to put inside a template's {@code Resources}: an Aurora PostgreSQL
     * cluster {@code Cluster}, and its {@code Member} instance, which also has
     * {@code memberProperties}, written as members of a JSON object.
     */
    public static String auroraClusterWithMember(String memberProperties) {
        return """
                "Cluster": {"Type": "AWS::RDS::DBCluster", "Properties": {"Engine": "aurora-postgresql",
                  "MasterUsername": "dbadmin", "MasterUserPassword": "password123"}},
                "Member": {"Type": "AWS::RDS::DBInstance", "Properties": {"DBClusterIdentifier": {"Ref": "Cluster"},
                  "Engine": "aurora-postgresql", "DBInstanceClass": "db.r6g.large", %s}}""".formatted(memberProperties);
    }

    private static RdsClientBuilder rdsClientBuilder(String region, String account) {
        return RdsClient.builder()
                .endpointOverride(URI.create("http://localhost:" + RestAssured.port))
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .region(Region.of(region))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(account, "test-secret-key")));
    }

    /** Skips the test when no Docker daemon answers, which a real PostgreSQL instance needs. */
    public static void assumeDocker() throws InterruptedException {
        assumeTrue(DockerAvailability.isAvailable(), "Docker is not available");
    }

    /** Creates a PostgreSQL instance with database {@code appdb} and returns its endpoint port. */
    public static int createPostgresInstance(String id, String masterUsername, String masterPassword,
                                             boolean iamDatabaseAuthentication) {
        return createPostgresInstance(id, masterUsername, masterPassword, iamDatabaseAuthentication, null);
    }

    /**
     * Creates a PostgreSQL instance with database {@code appdb}, in DB parameter group
     * {@code parameterGroupName} unless it is null, and returns its endpoint port.
     */
    public static int createPostgresInstance(String id, String masterUsername, String masterPassword,
                                             boolean iamDatabaseAuthentication, String parameterGroupName) {
        RequestSpecification request = createInstanceRequest(id, "postgres", masterUsername, masterPassword)
                .formParam("EnableIAMDatabaseAuthentication", iamDatabaseAuthentication);
        if (parameterGroupName != null) {
            request.formParam("DBParameterGroupName", parameterGroupName);
        }
        request.when().post("/").then().statusCode(200);
        return waitForAvailableInstance(id).endpoint().port();
    }

    /**
     * Creates an instance of {@code engine}, {@code mysql} or {@code mariadb}, with database {@code appdb} and returns
     * its endpoint port.
     */
    public static int createMysqlInstance(String id, String engine, String engineVersion, String masterUsername,
                                          String masterPassword) {
        createInstanceRequest(id, engine, masterUsername, masterPassword)
                .formParam("EngineVersion", engineVersion)
        .when().post("/").then().statusCode(200);
        return waitForAvailableInstance(id).endpoint().port();
    }

    private static RequestSpecification createInstanceRequest(String id, String engine, String masterUsername,
                                                              String masterPassword) {
        return rds("CreateDBInstance")
                .formParam("DBInstanceIdentifier", id)
                .formParam("Engine", engine)
                .formParam("MasterUsername", masterUsername)
                .formParam("MasterUserPassword", masterPassword)
                .formParam("DBName", "appdb")
                .formParam("AllocatedStorage", "20")
                .formParam("DBInstanceClass", "db.t3.micro");
    }

    public static DBInstance waitForAvailableInstance(String id) {
        try (RdsClient client = rdsClient("us-east-1", "test")) {
            return waitForAvailableInstance(client, id);
        }
    }

    public static DBInstance waitForAvailableInstance(RdsClient client, String id) {
        return client.waiter().waitUntilDBInstanceAvailable(r -> r.dbInstanceIdentifier(id),
                o -> o.maxAttempts(120).backoffStrategy(FixedDelayBackoffStrategy.create(Duration.ofSeconds(1))))
                .matched().response().orElseThrow().dbInstances().getFirst();
    }

    /** Opens a new connection to a database server. */
    public interface SqlConnector {
        Connection open() throws SQLException;
    }

    /** Work done in one connection. */
    public interface SqlWork<T> {
        T run(Connection connection) throws SQLException;
    }

    /**
     * Waits until {@code instance} answers {@code SELECT 1} (see {@link #whenConnected}).
     */
    public static void awaitServerReady(DbInstance instance, DatabaseEngine engine, String database, String username,
                                        String password) {
        EndpointInfo endpoint = new EndpointInfo(instance.getContainerHost(), instance.getContainerPort());
        whenConnected(() -> RdsBackendConnector.open(engine, endpoint, database, username, password),
                connection -> null);
    }

    /**
     * Runs {@code work} once, in a connection from {@code connector} that answers {@code SELECT 1}, and returns what
     * it returns. Floci reports an instance before its image has initialized the data directory, on a server that
     * does not listen on TCP yet, so a refused or dropped connection is tried again until the server it then starts
     * answers. Work that fails is not run again, so it may hold statements that cannot be repeated.
     */
    public static <T> T whenConnected(SqlConnector connector, SqlWork<T> work) {
        try (Connection connection = awaitConnection(connector)) {
            return work.run(connection);
        } catch (SQLException e) {
            throw new AssertionError(e.getMessage(), e);
        }
    }

    private static Connection awaitConnection(SqlConnector connector) {
        AtomicReference<Connection> ready = new AtomicReference<>();
        await().atMost(Duration.ofSeconds(120)).pollDelay(Duration.ZERO).pollInterval(Duration.ofSeconds(1))
                .ignoreExceptionsInstanceOf(SQLException.class)
                .until(() -> {
                    Connection connection = connector.open();
                    try (Statement statement = connection.createStatement()) {
                        statement.execute("SELECT 1");
                    } catch (SQLException e) {
                        connection.close();
                        throw e;
                    }
                    ready.set(connection);
                    return true;
                });
        return ready.get();
    }

    public static RequestSpecification createAuroraPostgresCluster(String id) {
        return rds("CreateDBCluster")
                .formParam("DBClusterIdentifier", id)
                .formParam("Engine", "aurora-postgresql")
                .formParam("EngineVersion", "16.3")
                .formParam("MasterUsername", "admin")
                .formParam("MasterUserPassword", "secret99password");
    }

    public static void deleteInstance(String id) {
        rds("DeleteDBInstance")
                .formParam("DBInstanceIdentifier", id)
                .formParam("SkipFinalSnapshot", "true")
        .when().post("/");
    }
}
