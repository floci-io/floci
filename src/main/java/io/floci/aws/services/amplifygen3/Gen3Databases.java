package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.TrustingPostgres;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** The PostgreSQL containers behind the branches, one for each. */
@ApplicationScoped
public class Gen3Databases {

    static final String DATABASE = "amplify";
    /** The role that owns the tables of the app (Amplify User Guide, "How a PostgreSQL connection signs in"). */
    static final String ADMIN = "amplify_admin";
    private static final String SUPERUSER = "postgres";
    /** The class of the SQLSTATEs of a connection that was not made. */
    private static final String CONNECTION_FAILED = "08";
    private static final Logger LOG = Logger.getLogger(Gen3Databases.class);

    /**
     * The roles, schemas, users and functions a backend starts with (Amplify User Guide, "API keys and roles",
     * "Tables and migrations" and "Manage users"). The claims are where PostgREST puts those of a request's token.
     * It runs at each start, so a database that has them already keeps them.
     */
    private static final String SETUP = """
            DO $$
            DECLARE
                name text;
            BEGIN
                FOREACH name IN ARRAY ARRAY['anon', 'authenticated', 'service_role', 'amplify_admin'] LOOP
                    IF NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = name) THEN
                        EXECUTE format('CREATE ROLE %I NOLOGIN', name);
                    END IF;
                END LOOP;
            END
            $$;
            ALTER ROLE service_role BYPASSRLS;
            ALTER ROLE amplify_admin LOGIN BYPASSRLS;
            GRANT CREATE ON DATABASE amplify TO amplify_admin;
            ALTER SCHEMA public OWNER TO amplify_admin;
            CREATE SCHEMA IF NOT EXISTS auth;
            CREATE SCHEMA IF NOT EXISTS amplify;
            CREATE SCHEMA IF NOT EXISTS extensions;
            GRANT USAGE ON SCHEMA public, auth, extensions TO amplify_admin, anon, authenticated, service_role;
            GRANT CREATE ON SCHEMA extensions TO amplify_admin;
            CREATE TABLE IF NOT EXISTS amplify.migrations (
                name text PRIMARY KEY,
                checksum text NOT NULL,
                ddl text NOT NULL,
                applied_at timestamptz NOT NULL DEFAULT now()
            );
            GRANT USAGE ON SCHEMA amplify TO amplify_admin;
            GRANT SELECT, INSERT ON amplify.migrations TO amplify_admin;
            CREATE TABLE IF NOT EXISTS auth."user" (
                id text PRIMARY KEY,
                name text NOT NULL,
                email text NOT NULL UNIQUE,
                "emailVerified" boolean NOT NULL DEFAULT false,
                image text,
                "createdAt" timestamptz NOT NULL DEFAULT now(),
                "updatedAt" timestamptz NOT NULL DEFAULT now()
            );
            GRANT SELECT (id, name, email, "emailVerified", "createdAt"), REFERENCES ON auth."user" TO amplify_admin;
            CREATE OR REPLACE FUNCTION auth.jwt() RETURNS jsonb LANGUAGE sql STABLE AS
                $$ SELECT nullif(current_setting('request.jwt.claims', true), '')::jsonb $$;
            CREATE OR REPLACE FUNCTION auth.uid() RETURNS text LANGUAGE sql STABLE AS
                $$ SELECT auth.jwt() ->> 'sub' $$;
            CREATE OR REPLACE FUNCTION auth.role() RETURNS text LANGUAGE sql STABLE AS
                $$ SELECT auth.jwt() ->> 'role' $$;
            CREATE OR REPLACE FUNCTION auth.email() RETURNS text LANGUAGE sql STABLE AS
                $$ SELECT auth.jwt() ->> 'email' $$;
            ALTER ROLE amplify_admin SET search_path = public, extensions;
            ALTER DEFAULT PRIVILEGES FOR ROLE amplify_admin IN SCHEMA public
                GRANT ALL ON TABLES TO service_role;
            ALTER DEFAULT PRIVILEGES FOR ROLE amplify_admin IN SCHEMA public
                GRANT ALL ON SEQUENCES TO service_role;
            """;

    private final TrustingPostgres postgres;
    private final EmulatorConfig config;
    private final Map<String, EndpointInfo> running = new ConcurrentHashMap<>();
    /** Held while the database of a branch starts or stops, by its ID. */
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    private volatile boolean stopping;

    @Inject
    public Gen3Databases(TrustingPostgres postgres, EmulatorConfig config) {
        this.postgres = postgres;
        this.config = config;
    }

    /** Where the database of the branch answers. One that does not run is started, on the data it has. */
    EndpointInfo wake(Gen3Branch branch) throws SQLException {
        synchronized (lock(branch.id())) {
            if (stopping) {
                throw new SQLException("Floci is shutting down.");
            }
            EndpointInfo known = running.get(branch.id());
            if (known != null && answers(known)) {
                return known;
            }
            running.remove(branch.id());
            EndpointInfo endpoint = postgres.start(new TrustingPostgres.Database(AmplifyGen3Service.SERVICE,
                    branch.id(), branch.accountId(), branch.region(), config.services().amplifygen3().databaseImage(),
                    config.services().amplify().dockerNetwork(), SUPERUSER, DATABASE), Gen3Databases::setUp);
            running.put(branch.id(), endpoint);
            LOG.infov("The database of {0} serves from {1}", branch.arn(), endpoint);
            return endpoint;
        }
    }

    /** Whether a database still runs. One that Docker or someone stopped refuses the connection. */
    private static boolean answers(EndpointInfo endpoint) {
        String url = JdbcConnections.postgresUrl(endpoint.host(), endpoint.port(), DATABASE, "connectTimeout=5");
        try (Connection connection = JdbcConnections.open(url, SUPERUSER, "")) {
            return true;
        } catch (SQLException e) {
            // One that answers with an error, such as that it has no connection left, runs.
            return e.getSQLState() != null && !e.getSQLState().startsWith(CONNECTION_FAILED);
        }
    }

    /** A connection to the database of the branch as the owner of the tables of the app. */
    Connection connect(Gen3Branch branch) throws SQLException {
        EndpointInfo endpoint = wake(branch);
        return JdbcConnections.open(JdbcConnections.postgresUrl(endpoint.host(), endpoint.port(), DATABASE, null),
                ADMIN, "");
    }

    private static void setUp(EndpointInfo endpoint) throws SQLException {
        String url = JdbcConnections.postgresUrl(endpoint.host(), endpoint.port(), DATABASE, null);
        try (Connection connection = JdbcConnections.open(url, SUPERUSER, "");
             Statement statement = connection.createStatement()) {
            statement.execute(SETUP);
        }
    }

    /** Stops the database of a branch and removes its data. Waits for one that is starting. */
    void remove(Gen3Branch branch) {
        synchronized (lock(branch.id())) {
            running.remove(branch.id());
            postgres.stop(AmplifyGen3Service.SERVICE, branch.id(), true);
        }
        locks.remove(branch.id());
    }

    private Object lock(String id) {
        return locks.computeIfAbsent(id, key -> new Object());
    }

    /** Stops every database when Floci stops. The data stays for the next start, unless storage is in memory. */
    void onStop(@Observes ShutdownEvent ignored) {
        stopping = true;
        boolean drop = "memory".equals(config.storage().mode());
        for (String id : List.copyOf(locks.keySet())) {
            synchronized (lock(id)) {
                if (running.remove(id) == null) {
                    continue;
                }
                try {
                    postgres.stop(AmplifyGen3Service.SERVICE, id, drop);
                } catch (RuntimeException e) {
                    LOG.warnv(e, "The database {0} of an Amplify Gen 3 branch could not be stopped", id);
                }
            }
        }
    }
}
