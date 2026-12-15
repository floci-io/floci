package io.floci.aws.services.rdsdata;

import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.services.rds.container.RdsBackendConnector;
import io.floci.aws.services.rds.model.DatabaseEngine;
import jakarta.enterprise.context.ApplicationScoped;

import java.sql.Connection;
import java.sql.SQLException;

@ApplicationScoped
class RdsDataConnectionFactory implements RdsBackendConnector.Opener {

    static {
        // quarkus-jdbc-mysql set this at startup in JVM mode. Connector/J reads it once, in
        // the static initializer that otherwise starts its abandoned connection cleanup thread.
        System.setProperty("com.mysql.cj.disableAbandonedConnectionCleanup", "true");
    }

    /** The longest database name the RDS Data API accepts ({@code DbName}, at most 64 characters). */
    static final int MAX_DATABASE_NAME_LENGTH = 64;

    @Override
    public Connection open(DatabaseEngine engine, EndpointInfo endpoint, String database,
                           String username, String password) throws SQLException {
        return RdsBackendConnector.open(engine, endpoint, database, username, password);
    }
}
