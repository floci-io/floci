package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.redshift.RedshiftDbIdentityProvisioner;
import io.floci.aws.services.redshift.proxy.RedshiftInternalAuth;
import io.floci.aws.services.redshift.proxy.RedshiftInternalAuth.DataApiConnection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.postgresql.Driver;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;

@ApplicationScoped
class RedshiftDataConnectionFactory {

    private final Driver driver = new Driver();
    private final RedshiftDbIdentityProvisioner identityProvisioner;

    RedshiftDataConnectionFactory() {
        this(null);
    }

    @Inject
    RedshiftDataConnectionFactory(RedshiftDbIdentityProvisioner identityProvisioner) {
        this.identityProvisioner = identityProvisioner;
    }

    Connection open(RedshiftDataResourceResolver.DatabaseTarget target) throws SQLException {
        RedshiftDataResourceResolver.DbIdentity dbIdentity = target.dbIdentity();
        if (identityProvisioner == null || dbIdentity == null) {
            return openRaw(target, target.user(), target.password());
        }
        String backendKey = target.backendKey() != null ? target.backendKey() : target.arn();
        RedshiftDbIdentityProvisioner.PreparedIdentity prepared;
        try (Connection admin = openRaw(target, target.user(), target.password())) {
            prepared = identityProvisioner.prepare(
                    admin, backendKey, dbIdentity.role(), dbIdentity.autoCreate(),
                    dbIdentity.dbGroups(), () -> openRaw(target, target.user(), target.password()));
        }
        try {
            // The session authenticates as the role itself, so PostgreSQL refuses any switch to
            // another user and loads the role's own ALTER USER ... SET defaults.
            String password = prepared.backendPassword() != null ? prepared.backendPassword() : target.password();
            Connection connection;
            try {
                connection = openRaw(target, prepared.databaseRole(), password, dbIdentity.connection());
            } finally {
                // Redshift keeps a user's own password working beside temporary credentials, so
                // put it back as soon as the login is done instead of when the session closes.
                prepared.restorePassword().run();
            }
            return wrapWithRelease(connection, prepared.releaseLease());
        } catch (SQLException | RuntimeException failure) {
            prepared.releaseLease().run();
            throw failure;
        }
    }

    private Connection openRaw(RedshiftDataResourceResolver.DatabaseTarget target,
                               String user, String password) throws SQLException {
        return openRaw(target, user, password, new DataApiConnection(null));
    }

    private Connection openRaw(RedshiftDataResourceResolver.DatabaseTarget target, String user, String password,
                               DataApiConnection connection) throws SQLException {
        // stringtype=unspecified: Redshift Data API parameter values are always strings on the
        // wire, so every bind goes through PreparedStatement.setString. With the default
        // (varchar) the driver stamps an explicit type OID and the server refuses
        // "integer = character varying"; unspecified sends the value untyped and lets the
        // server infer the column's type from context, matching how AWS binds parameters.
        String applicationName = RedshiftInternalAuth.issueDataApiToken(connection);
        // A SQL database name is a literal JDBC URL component, not connection options.
        String database = JdbcConnections.encodeDatabasePath(target.database());
        String url = JdbcConnections.postgresUrl(target.host(), target.port(), database,
                "sslmode=disable&stringtype=unspecified&ApplicationName=" + applicationName);
        Properties props = new Properties();
        props.setProperty("user", user);
        props.setProperty("password", password);
        props.setProperty("ApplicationName", applicationName);
        // Below 9.0 the driver sends application_name with a SET after the login instead of in the startup
        // packet, where the cluster's proxy reads the token that marks the connection as the Data API's own.
        props.setProperty("assumeMinServerVersion", "9.0");
        props.setProperty("connectTimeout", "5");
        return driver.connect(url, props);
    }

    private static Connection wrapWithRelease(Connection delegate, Runnable releaseLease) {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("close".equals(method.getName()) && method.getParameterCount() == 0) {
                        try {
                            return method.invoke(delegate, args);
                        } catch (InvocationTargetException e) {
                            throw e.getTargetException();
                        } finally {
                            releaseLease.run();
                        }
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getTargetException();
                    }
                });
    }
}
