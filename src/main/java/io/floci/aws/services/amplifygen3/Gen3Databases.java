package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.TrustingPostgres;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.amplifygen3.Gen3PostgRest.Api;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * The PostgreSQL containers behind the branches, one for each, with a PostgREST next to those whose Data API is used.
 */
@ApplicationScoped
public class Gen3Databases {

    static final String DATABASE = "amplify";
    /** The role that owns the tables of the app (Amplify User Guide, "How a PostgreSQL connection signs in"). */
    static final String ADMIN = "amplify_admin";
    /** The role that owns the users and their sessions, which the sign-in connects with. */
    static final String AUTH = "auth_server";
    private static final String SUPERUSER = "postgres";
    /** The class of the SQLSTATEs of a connection that was not made. */
    private static final String CONNECTION_FAILED = "08";
    private static final Logger LOG = Logger.getLogger(Gen3Databases.class);

    /**
     * The roles, schemas, users and functions a backend starts with (Amplify User Guide, "API keys and roles",
     * "Tables and migrations", "Secure your data", "PostgreSQL differences" and "Manage users"). The claims are where
     * PostgREST puts those of a request's token. It runs at each start, so a database that has them already keeps them.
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
            DO $$
            BEGIN
                IF NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = 'data_api') THEN
                    CREATE ROLE data_api LOGIN NOINHERIT;
                END IF;
            END
            $$;
            GRANT anon, authenticated, service_role TO data_api;
            DO $$
            BEGIN
                IF NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = 'auth_server') THEN
                    CREATE ROLE auth_server LOGIN;
                END IF;
            END
            $$;
            ALTER ROLE auth_server SET search_path = auth;
            ALTER ROLE data_api SET idle_in_transaction_session_timeout = '60s';
            ALTER ROLE anon SET statement_timeout = '3s';
            ALTER ROLE authenticated SET statement_timeout = '8s';
            ALTER ROLE service_role SET statement_timeout = '120s';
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
            ALTER SCHEMA auth OWNER TO auth_server;
            ALTER TABLE auth."user" OWNER TO auth_server;
            CREATE TABLE IF NOT EXISTS amplify.auth_secret (value text NOT NULL);
            INSERT INTO amplify.auth_secret
                SELECT replace(gen_random_uuid()::text || gen_random_uuid()::text, '-', '')
                WHERE NOT EXISTS (SELECT FROM amplify.auth_secret);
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
            ALTER DEFAULT PRIVILEGES FOR ROLE amplify_admin REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;
            ALTER DEFAULT PRIVILEGES FOR ROLE amplify_admin IN SCHEMA public
                GRANT EXECUTE ON FUNCTIONS TO service_role;
            CREATE OR REPLACE FUNCTION amplify.secure_new_tables() RETURNS event_trigger LANGUAGE plpgsql
                SET search_path = '' AS $$
            DECLARE
                made record;
            BEGIN
                FOR made IN SELECT objid FROM pg_catalog.pg_event_trigger_ddl_commands()
                        WHERE object_type = 'table' AND schema_name = 'public' LOOP
                    EXECUTE format('ALTER TABLE %s ENABLE ROW LEVEL SECURITY', made.objid::regclass);
                END LOOP;
            END
            $$;
            DROP EVENT TRIGGER IF EXISTS amplify_secure_new_tables;
            CREATE EVENT TRIGGER amplify_secure_new_tables ON ddl_command_end
                WHEN TAG IN ('CREATE TABLE', 'CREATE TABLE AS', 'SELECT INTO')
                EXECUTE FUNCTION amplify.secure_new_tables();
            """;

    private final TrustingPostgres postgres;
    private final Gen3PostgRest postgRest;
    private final EmulatorConfig config;
    private final Map<String, EndpointInfo> running = new ConcurrentHashMap<>();
    private final Map<String, Api> apis = new ConcurrentHashMap<>();
    /** Held while the database or the Data API of a branch starts or stops, by its ID. */
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    private volatile boolean stopping;

    @Inject
    public Gen3Databases(TrustingPostgres postgres, Gen3PostgRest postgRest, EmulatorConfig config) {
        this.postgres = postgres;
        this.postgRest = postgRest;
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
            // It knows the database by an address that a new one need not have.
            stopApi(branch.id());
            EndpointInfo endpoint = postgres.start(database(branch), Gen3Databases::setUp);
            running.put(branch.id(), endpoint);
            LOG.infov("The database of {0} serves from {1}", branch.arn(), endpoint);
            return endpoint;
        }
    }

    /**
     * The Data API of the branch, started with its database when it does not run.
     *
     * @param wanted whether the branch still exists. One that is deleted gets no containers any more.
     */
    Api api(Gen3Branch branch, BooleanSupplier wanted) throws IOException, SQLException {
        Api known = apis.get(branch.id());
        if (known != null) {
            return known;
        }
        synchronized (lock(branch.id())) {
            requireWanted(wanted);
            known = apis.get(branch.id());
            if (known != null) {
                return known;
            }
            wake(branch);
            Api api = postgRest.start(branch, postgres.networkAddress(database(branch)));
            apis.put(branch.id(), api);
            LOG.infov("The Data API of {0} serves from {1}", branch.arn(), api.endpoint());
            return api;
        }
    }

    /** The Data API after {@code failed} did not answer or had no database: that one, if both do run after all. */
    Api revived(Gen3Branch branch, Api failed, BooleanSupplier wanted) throws IOException, SQLException {
        synchronized (lock(branch.id())) {
            requireWanted(wanted);
            if (failed.equals(apis.get(branch.id()))) {
                wake(branch);
                if (!postgRest.answers(failed)) {
                    apis.remove(branch.id(), failed);
                }
            }
            return api(branch, wanted);
        }
    }

    /**
     * What the sign-in of a branch works with.
     *
     * @param host   where containers on the network reach the database
     * @param secret what the cookies and keys of the sign-in are protected with. It is in the database, beside them.
     */
    record AuthDatabase(String host, String secret) {
    }

    /** The database of the branch for its sign-in, started when it does not run. */
    AuthDatabase authDatabase(Gen3Branch branch, BooleanSupplier wanted) throws SQLException {
        synchronized (lock(branch.id())) {
            requireWanted(wanted);
            EndpointInfo endpoint = wake(branch);
            String url = JdbcConnections.postgresUrl(endpoint.host(), endpoint.port(), DATABASE, null);
            try (Connection connection = JdbcConnections.open(url, SUPERUSER, "");
                 Statement statement = connection.createStatement();
                 ResultSet secret = statement.executeQuery("SELECT value FROM amplify.auth_secret")) {
                secret.next();
                return new AuthDatabase(postgres.networkAddress(database(branch)), secret.getString(1));
            }
        }
    }

    /**
     * Starts the database of {@code target} with a copy of what {@code source} has now. One that cannot be copied is
     * removed again.
     *
     * @param wanted whether {@code target} still exists
     */
    void copy(Gen3Branch source, Gen3Branch target, BooleanSupplier wanted) throws SQLException {
        synchronized (lock(target.id())) {
            requireWanted(wanted);
            try {
                wake(source);
                requireWanted(wanted);
                wake(target);
                postgres.copy(database(source), database(target));
            } catch (SQLException | RuntimeException e) {
                try {
                    remove(target);
                } catch (RuntimeException removal) {
                    e.addSuppressed(removal);
                }
                throw e;
            }
        }
    }

    private static void requireWanted(BooleanSupplier wanted) throws SQLException {
        if (!wanted.getAsBoolean()) {
            throw new SQLException("The branch was deleted.");
        }
    }

    /** Called with the lock of the branch. */
    private void stopApi(String branchId) {
        apis.remove(branchId);
        postgRest.stop(branchId);
    }

    private TrustingPostgres.Database database(Gen3Branch branch) {
        return new TrustingPostgres.Database(AmplifyGen3Service.SERVICE, branch.id(), branch.accountId(),
                branch.region(), config.services().amplifygen3().databaseImage(),
                config.services().amplify().dockerNetwork(), SUPERUSER, DATABASE);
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
            try {
                stopApi(branch.id());
            } finally {
                postgres.stop(AmplifyGen3Service.SERVICE, branch.id(), true);
            }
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
                    try {
                        stopApi(id);
                    } finally {
                        postgres.stop(AmplifyGen3Service.SERVICE, id, drop);
                    }
                } catch (RuntimeException e) {
                    LOG.warnv(e, "The database {0} of an Amplify Gen 3 branch could not be stopped", id);
                }
            }
        }
    }
}
