package io.floci.aws.services.mwaa;

import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Statistics;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.DockerStatsSamples;
import io.floci.aws.core.common.docker.RetryingTarCopier;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.VpcContainerLeases;
import io.floci.aws.services.ecs.container.ContainerCredentialsEndpoint;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.mwaa.model.DagFile;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.NetworkConfiguration;
import io.floci.core.docker.ContainerDetector;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Manages the Docker lifecycle of the Postgres + Apache Airflow container pair backing a real-mode
 * MWAA environment. Not used when {@code floci.services.mwaa.mock=true}.
 *
 * <p>Neither container publishes a host port for the Postgres side — it is only ever reached by the
 * sibling Airflow container, over the Docker network, so its address is resolved directly from the
 * Docker daemon (container IP), the same way {@code EksClusterManager} avoids relying on
 * container-name DNS on the default bridge network. The Airflow container, unlike Postgres, must
 * also be reachable by Floci itself (the readiness poller and {@code MwaaWebProxy}'s relay target),
 * so it follows the same host-port pattern as the Neptune/RDS backend containers: a dynamic host
 * port when Floci runs natively, none when Floci itself runs inside Docker.
 */
@ApplicationScoped
public class MwaaEnvironmentManager {

    /** What the copies of the metadata database that updates make are named from. */
    static final String SNAPSHOT_PREFIX = "airflow_before_";
    /** A large metadata database takes long to copy or migrate; AWS gives a version change up to two hours. */
    private static final int DATABASE_TIMEOUT_SECONDS = 7200;
    /** Docker sends a second stats sample a second after the first. */
    private static final int STATS_SECONDS = 5;
    private static final int STATS_TIMEOUT_SECONDS = 20;

    private static final Logger LOG = Logger.getLogger(MwaaEnvironmentManager.class);
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    private static final int POSTGRES_PORT = 5432;
    private static final int AIRFLOW_WEBSERVER_PORT = 8080;
    private static final String SQL_ALCHEMY_CONN_PREFIX = "postgresql+psycopg2://airflow:";
    /** Where the apache/airflow image keeps Airflow's folders, owned by the user it runs as. */
    private static final String IMAGE_AIRFLOW_HOME = "/opt/airflow";
    private static final String DAGS_MOUNT = IMAGE_AIRFLOW_HOME + "/dags";
    /** Where each team's DAG folder is, under its name: beside the shared one, whose files Airflow reads as shared. */
    private static final String TEAMS_FOLDER = IMAGE_AIRFLOW_HOME + "/teams";
    private static final String LOGS_MOUNT = IMAGE_AIRFLOW_HOME + "/logs";
    /** Airflow's home on Amazon MWAA, {@code /usr/local/airflow}, a link to the image's. */
    private static final String AIRFLOW_HOME_PARENT = "/usr/local";
    private static final String AIRFLOW_HOME_NAME = "airflow";
    private static final String AIRFLOW_HOME = AIRFLOW_HOME_PARENT + "/" + AIRFLOW_HOME_NAME;
    /** The constraints of the image's Airflow and Python versions, which only the later images hold. */
    private static final String IMAGE_CONSTRAINTS_PATH = "/home/airflow/constraints.txt";
    /** The same file as Apache Airflow publishes it, by Airflow version and Python version. */
    private static final String PUBLISHED_CONSTRAINTS_URL =
            "https://raw.githubusercontent.com/apache/airflow/constraints-%s/constraints-%s.txt";

    /**
     * Succeeds when the requirements file named after it has a constraint, of its own or in a file or URL it includes.
     * Read as pip reads it: a line that ends in a backslash goes on in the next, unless it is a comment, each
     * {@code ${VARIABLE}} is expanded, and an included path is relative to the file it is in. A URL that
     * never ends is given up on, so that pip gets its turn.
     */
    private static final String NAMES_A_CONSTRAINT = """
            timeout 30 python3 -c '
            import os, re, sys
            from urllib.parse import urljoin
            from urllib.request import urlopen
            files, seen = [sys.argv[1]], set()
            while files:
                file = files.pop()
                if file in seen:
                    continue
                seen.add(file)
                try:
                    with urlopen(file, timeout=30) if re.match("https?:", file) else open(file, "rb") as source:
                        text = source.read().decode(errors="replace")
                except (OSError, ValueError):
                    continue
                text = re.sub(r"(?m)^[ \\t]*#.*$", "", text)
                for line in re.sub(r"\\\\\\r?\\n", "", text).splitlines():
                    line = re.sub(r"\\$\\{([A-Z0-9_]+)\\}", lambda name: os.getenv(name[1]) or name[0], line)
                    if re.match(r"\\s*(-c|--constraint)", line):
                        sys.exit(0)
                    included = re.match(r"\\s*(-r|--requirement)[\\s=]*[\\x22\\x27]?([^\\s\\x22\\x27#]+)", line)
                    if included:
                        files.append(urljoin(file, included[2]))
            sys.exit(1)
            '\s""";

    private static final String TRIGGERER_ENABLED_OPTION = "mwaa.triggerer_enabled";
    /** The OS user the stock apache/airflow image runs its process as (uid 50000) — distinct from
     *  the Airflow web-UI admin login username configured via {@code _AIRFLOW_WWW_USER_USERNAME}. */
    private static final String CONTAINER_OS_USER = "airflow";
    private static final String REQUIREMENTS_DIR = "/tmp";
    private static final String PLUGINS_FILE = "mwaa-plugins.zip";
    private static final String PLUGINS_PATH = REQUIREMENTS_DIR + "/" + PLUGINS_FILE;
    private static final String PLUGINS_FOLDER = IMAGE_AIRFLOW_HOME + "/plugins";
    private static final String REQUIREMENTS_FILE = "mwaa-requirements.txt";
    private static final String REQUIREMENTS_PATH = REQUIREMENTS_DIR + "/" + REQUIREMENTS_FILE;
    private static final String INSTALL_SCRIPT_FILE = "mwaa-install-requirements.sh";
    private static final String INSTALL_SCRIPT_PATH = REQUIREMENTS_DIR + "/" + INSTALL_SCRIPT_FILE;
    private static final String INSTALL_EXIT_CODE_PATH = REQUIREMENTS_DIR + "/mwaa-requirements.exit";
    private static final String STARTUP_ENV_PATH = REQUIREMENTS_DIR + "/mwaa-startup.env";
    private static final String ROLE_SESSION_FILE = "mwaa-role-session.json";
    /** Written once the session is served, which the startup script waits for. */
    private static final String ROLE_SESSION_SERVED = REQUIREMENTS_DIR + "/mwaa-role-session.served";
    /** Where the container serves its role's session, on its own loopback address, which the AWS SDKs accept. */
    private static final int ROLE_SESSION_PORT = 51679;
    private static final String ROLE_SESSION_URI = "http://127.0.0.1:" + ROLE_SESSION_PORT + "/";
    private static final List<String> KEY_VARS = List.of("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY",
            "AWS_SESSION_TOKEN");
    /**
     * Answers the AWS SDKs with the session in the file its first argument names, on the port of its second, and writes
     * the file of its third once it does. The session is read for each request, as Floci replaces it when it rotates,
     * and again when that is under way.
     */
    private static final String ROLE_SESSION_SERVER = """
            import json, sys, time
            from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

            class Session(BaseHTTPRequestHandler):
                def do_GET(self):
                    for attempt in range(10):
                        try:
                            with open(sys.argv[1], "rb") as file:
                                session = file.read()
                            json.loads(session)
                            break
                        except (OSError, ValueError):
                            time.sleep(0.1)
                    else:
                        self.send_error(503)
                        return
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(session)))
                    self.end_headers()
                    self.wfile.write(session)

                def log_message(self, *args):
                    pass

            server = ThreadingHTTPServer(("127.0.0.1", int(sys.argv[2])), Session)
            open(sys.argv[3], "w").close()
            server.serve_forever()
            """;
    /** A first {@code pip install} of a real requirements file can take minutes. */
    private static final int REQUIREMENTS_INSTALL_TIMEOUT_SECONDS = 900;
    private static final String FAB_AUTH_BACKENDS_ENV = "AIRFLOW__FAB__AUTH_BACKENDS";
    private static final String FAB_AUTH_BACKENDS = "airflow.providers.fab.auth_manager.api.auth.backend.";
    private static final String FAB_AUTH_MANAGER =
            "airflow.providers.fab.auth_manager.fab_auth_manager.FabAuthManager";
    /** The one of an environment with IAM Identity Center, which also keeps what belongs to a team to its members. */
    private static final String TEAM_AUTH_MANAGER = "mwaa_auth_manager.MwaaAuthManager";
    /** Where that auth manager asks what a user may do. */
    private static final String CHECK_AUTHORIZATION_URL = "FLOCI_MWAA_CHECK_AUTHORIZATION_URL";
    private static final String TEAM_AUTH_MANAGER_RESOURCE = "/mwaa/mwaa_auth_manager.py";
    /** Where it is copied, relative to Airflow's home: a folder Airflow imports from. */
    private static final String TEAM_AUTH_MANAGER_FILE = "config/mwaa_auth_manager.py";
    private static final String MULTI_TEAM = "AIRFLOW__CORE__MULTI_TEAM";
    private static final String DAG_BUNDLES = "AIRFLOW__DAG_PROCESSOR__DAG_BUNDLE_CONFIG_LIST";
    private static final String LOCAL_DAG_BUNDLE = "airflow.dag_processing.bundles.local.LocalDagBundle";
    private static final long WEB_SESSION_SECONDS = Duration.ofHours(12).toSeconds();
    /** The Airflow web UI admin Floci creates, and the identity a web login token signs in as. */
    public static final String AIRFLOW_ADMIN_USER = "admin";
    private static final Set<String> MWAA_CLI_COMMANDS = Set.of("cheat-sheet", "version");
    /** The subcommands Amazon MWAA's CLI reference lists for Airflow v2. */
    private static final Map<String, Set<String>> MWAA_CLI_SUBCOMMANDS = Map.of(
            "connections", Set.of("add", "delete"),
            "dags", Set.of("backfill", "delete", "list", "list-import-errors", "list-jobs",
                    "list-runs", "next-execution", "pause", "report", "reserialize", "show",
                    "state", "test", "trigger", "unpause"),
            "db", Set.of("clean"),
            "providers", Set.of("behaviours", "get", "hooks", "links", "list", "notifications",
                    "secrets", "triggerer", "widgets"),
            "roles", Set.of("add-perms", "create", "del-perms", "list"),
            "tasks", Set.of("clear", "failed-deps", "list", "render", "run", "state",
                    "states-for-dag-run", "test"),
            "variables", Set.of("delete", "get", "list", "set"));
    /** The subcommands the same reference lists for Airflow v3, the same ones for each v3 version. */
    private static final Map<String, Set<String>> MWAA_CLI_SUBCOMMANDS_V3 = Map.of(
            "assets", Set.of("details", "list", "materialize"),
            "backfill", Set.of("create"),
            "connections", Set.of("add", "delete"),
            "dags", Set.of("delete", "list", "list-import-errors", "list-jobs", "list-runs",
                    "next-execution", "pause", "report", "reserialize", "show", "state", "test",
                    "trigger", "unpause"),
            "db", Set.of("clean"),
            "providers", Set.of("behaviours", "get", "hooks", "links", "list", "notifications",
                    "secrets", "triggers", "widgets"),
            "tasks", Set.of("clear", "failed-deps", "list", "render", "state",
                    "states-for-dag-run", "test"),
            "variables", Set.of("delete", "get", "list", "set"));

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final LaunchedContainerAwsEnv awsEnv;
    private final Ec2Service ec2Service;
    private final MwaaLogShipper logShipper;
    private final MwaaExecutionRole executionRole;
    /** What reads each Airflow container's log, by container ID. */
    private final Map<String, Closeable> logReaders = new ConcurrentHashMap<>();
    /** The VPC address each Airflow container holds, returned once the container is gone. */
    private final VpcContainerLeases vpcLeases;
    /** Set once Floci starts shutting down: nothing starts or is taken over after it; a start it overtakes stops. */
    private boolean shuttingDown;

    /** A start or a takeover overtaken by Floci shutting down; whatever the start had started is removed. */
    public static final class ShuttingDownException extends IllegalStateException {
        public ShuttingDownException(String message) {
            super(message);
        }
    }

    @Inject
    public MwaaEnvironmentManager(ContainerBuilder containerBuilder,
                                  ContainerLifecycleManager lifecycleManager,
                                  ContainerDetector containerDetector,
                                  EmulatorConfig config,
                                  RegionResolver regionResolver,
                                  LaunchedContainerAwsEnv awsEnv,
                                  Ec2Service ec2Service,
                                  MwaaLogShipper logShipper,
                                  MwaaExecutionRole executionRole) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.config = config;
        this.regionResolver = regionResolver;
        this.awsEnv = awsEnv;
        this.ec2Service = ec2Service;
        this.logShipper = logShipper;
        this.executionRole = executionRole;
        this.vpcLeases = new VpcContainerLeases(ec2Service, "MWAA environment",
                () -> lifecycleManager.getDockerClient());
    }

    /**
     * Starts a new environment: the Postgres metadata database, once it accepts connections the Airflow container
     * (LocalExecutor) wired to it, both on empty volumes and with secrets of their own, which are kept on
     * {@code environment} with the containers' IDs and the Airflow container's Floci-reachable host and port. Whatever
     * an earlier environment of this name left behind is removed first: a database set up with other secrets would
     * refuse this one's. Throws on failure; the caller (MwaaService) is responsible for catching and marking the
     * environment CREATE_FAILED.
     *
     * @param startupScriptContent the {@code StartupScriptS3Path} object's bytes (already fetched
     *                              from S3 by the caller), or {@code null}/empty if the environment
     *                              has none configured
     * @param requirementsContent   the {@code RequirementsS3Path} object's bytes, installed after the
     *                              startup script and before Airflow starts, or {@code null}/empty
     */
    public void startEnvironment(Environment environment, String airflowVersion, byte[] startupScriptContent,
                                 byte[] requirementsContent, byte[] pluginsContent) {
        prepareNewEnvironment(environment);
        launch(environment, currentVolumes(environment), airflowVersion, startupScriptContent, requirementsContent,
                pluginsContent);
    }

    /** Gives a new environment its secrets, and removes any container or volume an earlier one of its name left. */
    public void prepareNewEnvironment(Environment environment) {
        requireNotShuttingDown(environment);
        newSecrets(environment);
        removeSurvivingContainers(environment);
        for (String volume : allVolumeNames(environment)) {
            lifecycleManager.removeVolumeStrict(volume);
        }
    }

    /** Whether an environment's first start downloads an image. */
    public boolean needsImagePull(String airflowVersion) {
        return lifecycleManager.needsImagePull(config.services().mwaa().defaultPostgresImage())
                || lifecycleManager.needsImagePull(airflowImage(airflowVersion));
    }

    private static String airflowImage(String airflowVersion) {
        return "apache/airflow:%s-%s".formatted(airflowVersion, pythonTagFor(airflowVersion));
    }

    /**
     * Gives an environment stored before Floci kept its secrets new ones, for its database to be set up with when its
     * containers start again: with no container left to read them back from, its volumes went with its containers at
     * the shutdown then, and it starts on empty ones. One whose volumes are still there is refused, as they hold a
     * database set up with secrets Floci does not have, which new ones would not open; so is one Docker cannot list
     * the volumes of.
     */
    public void giveNewSecrets(Environment environment) {
        Set<String> existing = existingVolumes();
        List<String> kept = allVolumeNames(environment).stream().filter(existing::contains).toList();
        if (!kept.isEmpty()) {
            throw new IllegalStateException("MWAA environment " + environment.getName() + " is left as it is: "
                    + kept + " hold its metadata database, whose secrets Floci does not have");
        }
        newSecrets(environment);
    }

    private static void newSecrets(Environment environment) {
        environment.setDbPassword(generateSecret(24));
        environment.setFernetKey(generateFernetKey());
        environment.setAirflowAdminPassword(generateSecret(24));
    }

    /**
     * Starts an environment's containers again after Floci restarts, as {@link #startEnvironment} does, but on the
     * volumes they kept, under either naming scheme, and with the secrets {@code environment} carries, those its
     * database was set up with: Airflow finds its metadata as it left it, and decrypts the connections and variables it
     * holds. Containers left under its names go first, so none holds the volumes. A Docker that cannot say which
     * containers or volumes are left fails the start, with nothing removed.
     */
    public void restartEnvironment(Environment environment, String airflowVersion, byte[] startupScriptContent,
                                   byte[] requirementsContent, byte[] pluginsContent) {
        if (!hasSecrets(environment)) {
            throw new IllegalStateException("MWAA environment " + environment.getName()
                    + " has no saved secrets to start its metadata database with");
        }
        requireNotShuttingDown(environment);
        removeSurvivingContainers(environment);
        // One removed from outside Floci is not found by its name, and still holds its VPC address.
        releaseVpcLeaseIfGone(environment.getAirflowContainerId());
        launch(environment, keptVolumes(environment), airflowVersion, startupScriptContent, requirementsContent,
                pluginsContent);
    }

    /** Downloads the image of an Airflow version, so an update to it stops nothing before it can start. */
    public void pullAirflowImage(String airflowVersion) {
        String image = airflowImage(airflowVersion);
        if (lifecycleManager.needsImagePull(image)) {
            lifecycleManager.pullImage(image);
        }
    }

    /**
     * Copies the metadata database under {@code snapshot}, beside it on the same volume, for an update that fails to
     * go back to. Airflow is stopped first, as Postgres only copies a database nothing uses. The copies of earlier
     * updates go.
     */
    public void snapshotDatabase(Environment environment, String snapshot) {
        requireNotShuttingDown(environment);
        if (environment.getAirflowContainerId() != null) {
            removeSurvivor(environment.getAirflowContainerId());
            releaseVpcLeaseIfGone(environment.getAirflowContainerId());
        }
        dropSnapshots(environment);
        disconnectFromDatabase(environment);
        sql(environment, "CREATE DATABASE " + snapshot + " TEMPLATE airflow");
    }

    /** Removes the copies of the metadata database updates made. */
    public void dropSnapshots(Environment environment) {
        for (String snapshot : sql(environment, "SELECT datname FROM pg_database WHERE datname LIKE '"
                + SNAPSHOT_PREFIX + "%'").lines().map(String::strip).filter(name -> !name.isEmpty()).toList()) {
            sql(environment, "DROP DATABASE " + snapshot);
        }
    }

    /**
     * Puts the copy back in the metadata database's place. An update that failed before it made one left the database
     * as it was, and so did a restore that got this far before.
     */
    private void restoreDatabase(Environment environment, String snapshot) {
        if (sql(environment, "SELECT 1 FROM pg_database WHERE datname = '" + snapshot + "'").isBlank()) {
            return;
        }
        sql(environment, "DROP DATABASE IF EXISTS airflow WITH (FORCE)");
        sql(environment, "ALTER DATABASE " + snapshot + " RENAME TO airflow");
    }

    private void disconnectFromDatabase(Environment environment) {
        sql(environment, "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = 'airflow'");
    }

    /** Runs one statement as the owner of the environment's databases, and returns the rows it gives. */
    private String sql(Environment environment, String statement) {
        return requireSuccess(environment.getDbContainerId(), DATABASE_TIMEOUT_SECONDS, "psql", "-U", "airflow",
                "-d", "postgres", "-v", "ON_ERROR_STOP=1", "-Atc", statement);
    }

    /**
     * Takes the metadata database back to the schema of an older Airflow, which only the newer one knows how to. The
     * sign-in tables have a version of their own since Airflow 3, which goes back too: a later downgrade by the older
     * version fails on one it does not know.
     */
    public void downgradeDatabase(Environment environment, String fromVersion, String toVersion) {
        requireNotShuttingDown(environment);
        String signInTables = "";
        if (isAirflow3(toVersion)) {
            String provider = runAirflowOnce(environment, toVersion, "python -c 'from importlib.metadata import "
                    + "version; print(version(\"apache-airflow-providers-fab\"))'").strip();
            signInTables = " && airflow fab-db downgrade --to-version " + provider + " -y";
        }
        runAirflowOnce(environment, fromVersion, "airflow db downgrade --to-version " + toVersion + " -y"
                + signInTables);
    }

    /** Runs a command in a container of an Airflow version, beside the environment's database, and removes it. */
    private String runAirflowOnce(Environment environment, String airflowVersion, String command) {
        Optional<String> network = config.services().mwaa().dockerNetwork();
        String dbIp = resolveContainerIp(environment.getDbContainerId(),
                containerBuilder.resolveDockerNetwork(network).orElse(null));
        String name = airflowContainerName(environment);
        ContainerSpec spec = containerBuilder.newContainer(airflowImage(airflowVersion))
                .withName(name)
                .withEnv(List.of(
                        "AIRFLOW__DATABASE__SQL_ALCHEMY_CONN=" + SQL_ALCHEMY_CONN_PREFIX + environment.getDbPassword()
                                + "@" + dbIp + ":" + POSTGRES_PORT + "/airflow",
                        "AIRFLOW__CORE__FERNET_KEY=" + environment.getFernetKey(),
                        "AIRFLOW__CORE__LOAD_EXAMPLES=false"))
                .withEntrypoint(List.of("sleep"))
                .withCmd(List.of("infinity"))
                .withDockerNetwork(network)
                .withLogRotation()
                .withLabels(ContainerStorageHelper.resourceIdentityLabels("mwaa", environment.getName(),
                        environmentAccount(environment), regionOf(environment)))
                .build();
        lifecycleManager.removeIfExistsStrict(name);
        String containerId = lifecycleManager.create(spec);
        try {
            lifecycleManager.startCreated(containerId, spec);
            return requireSuccess(containerId, DATABASE_TIMEOUT_SECONDS, "sh", "-c", command);
        } finally {
            lifecycleManager.removeIfExistsStrict(containerId);
        }
    }

    /**
     * What Airflow's metrics were in the minutes that have ended since the last read. Empty from a container an older
     * Floci started, which has nothing that collects them, and from one that does not answer.
     */
    List<MwaaStatsdCollector.Sample> readAirflowMetrics(Environment environment) {
        ContainerExec.Result result;
        try {
            result = execInContainer(environment.getAirflowContainerId(), MwaaStatsdCollector.readCommand());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (Exception e) {
            LOG.warnv(e, "Could not read the Airflow metrics of MWAA environment {0}", environment.getName());
            return List.of();
        }
        if (result.exitCode() == MwaaStatsdCollector.NO_COLLECTOR) {
            LOG.debugv("The Airflow container of MWAA environment {0} collects no metrics", environment.getName());
            return List.of();
        }
        if (result.exitCode() != 0) {
            LOG.warnv("Could not read the Airflow metrics of MWAA environment {0}: {1}", environment.getName(),
                    result.stderr());
            return List.of();
        }
        return MwaaStatsdCollector.parse(result.stdout());
    }

    /** Two samples each, a second apart, of the environment's Airflow and database containers, by container ID. */
    Map<String, List<Statistics>> sampleContainers(Environment environment) {
        return DockerStatsSamples.consecutive(lifecycleManager.getStreamingDockerClient(),
                List.of(environment.getAirflowContainerId(), environment.getDbContainerId()), STATS_SECONDS);
    }

    /** The metadata database's connections, and the tasks it has running and queued, with the oldest's wait. */
    record DatabaseActivity(long connections, long running, long queued, double oldestQueuedSeconds) {
    }

    DatabaseActivity readDatabaseActivity(Environment environment) {
        String row = requireSuccess(environment.getDbContainerId(), STATS_TIMEOUT_SECONDS, "psql", "-U", "airflow",
                "-d", "airflow", "-v", "ON_ERROR_STOP=1", "-AtF", " ", "-c", """
                        SELECT (SELECT count(*) FROM pg_stat_activity
                                WHERE datname = 'airflow' AND pid <> pg_backend_pid()),
                               count(*) FILTER (WHERE state = 'running'), count(*) FILTER (WHERE state = 'queued'),
                               coalesce(extract(epoch FROM now() - min(queued_dttm) FILTER (WHERE state = 'queued')), 0)
                        FROM task_instance WHERE state IN ('running', 'queued')""").strip();
        String[] columns = row.split(" ");
        return new DatabaseActivity(Long.parseLong(columns[0]), Long.parseLong(columns[1]),
                Long.parseLong(columns[2]), Math.max(0, Double.parseDouble(columns[3])));
    }

    private String requireSuccess(String containerId, int timeoutSeconds, String... command) {
        ContainerExec.Result result;
        try {
            result = execInContainer(containerId, command, timeoutSeconds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while updating the metadata database", e);
        } catch (Exception e) {
            throw new IllegalStateException("Could not update the metadata database: " + e.getMessage(), e);
        }
        if (result.exitCode() != 0) {
            throw new IllegalStateException("Could not update the metadata database: "
                    + result.stderr().strip().lines().reduce((first, last) -> last).orElse("exit code "
                            + result.exitCode()));
        }
        return result.stdout();
    }

    /** Whether the environment carries the secrets its metadata database was set up with. */
    static boolean hasSecrets(Environment environment) {
        return environment.getDbPassword() != null && environment.getFernetKey() != null
                && environment.getAirflowAdminPassword() != null;
    }

    private void launch(Environment environment, Volumes volumes, String airflowVersion, byte[] startupScriptContent,
                        byte[] requirementsContent, byte[] pluginsContent) {
        String dbIp = startDatabase(environment, volumes.db());
        startAirflowContainer(environment, airflowVersion, dbIp, environment.getDbPassword(), startupScriptContent,
                requirementsContent, pluginsContent, volumes);
        stopIfOvertaken(environment);
    }

    /**
     * Starts the environment's metadata database when it is not running, as in one no container runs for, so an
     * update to another version can copy it. One still waiting for its copy to be put back starts again for that.
     */
    public void ensureDatabase(Environment environment) {
        requireNotShuttingDown(environment);
        Optional<InspectContainerResponse> running = runningContainer(dbContainerName(environment));
        if (running.isPresent() && environment.getDatabaseSnapshot() == null) {
            environment.setDbContainerId(running.get().getId());
            return;
        }
        removeSurvivingContainers(environment);
        startDatabase(environment, keptVolumes(environment).db());
    }

    /** Starts the metadata database, puts back the copy a rollback still has to, and returns its address. */
    private String startDatabase(Environment environment, String dbVolume) {
        String name = environment.getName();
        String dbPassword = environment.getDbPassword();
        String dbContainerName = dbContainerName(environment);
        lifecycleManager.ensureVolume(dbVolume);

        ContainerSpec dbSpec = containerBuilder.newContainer(config.services().mwaa().defaultPostgresImage())
                .withName(dbContainerName)
                .withEnv(List.of(
                        "POSTGRES_USER=airflow",
                        "POSTGRES_PASSWORD=" + dbPassword,
                        "POSTGRES_DB=airflow"))
                .withNamedVolume(dbVolume, "/var/lib/postgresql/data")
                .withDockerNetwork(config.services().mwaa().dockerNetwork())
                .withExposedPort(POSTGRES_PORT)
                .withLogRotation()
                .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                        "mwaa", name, environmentAccount(environment), regionOf(environment)))
                .build();

        String dbContainerId = lifecycleManager.create(dbSpec);
        environment.setDbContainerId(dbContainerId);
        lifecycleManager.startCreated(dbContainerId, dbSpec);
        stopIfOvertaken(environment);
        waitForPostgresReady(dbContainerId);
        if (environment.getDatabaseSnapshot() != null) {
            restoreDatabase(environment, environment.getDatabaseSnapshot());
            environment.setDatabaseSnapshot(null);
        }
        String dbIp = resolveContainerIp(dbContainerId, dbSpec.networkMode());

        LOG.infov("MWAA Postgres container {0} ready for environment {1} at {2}:{3}",
                dbContainerId, name, dbIp, String.valueOf(POSTGRES_PORT));
        return dbIp;
    }

    /**
     * Takes over the environment's containers when both outlived Floci running, under either naming scheme: kept by
     * {@code keep-running-on-shutdown}, or left by a Floci that was killed. The secrets are read back from the Airflow
     * container, which was started with them, so an environment stored before Floci kept them is taken over too.
     * False, with nothing taken over, when either container is not running, or the Airflow container does not name
     * them or was started by an older Floci without what its users' sign-ins need; a Docker that cannot say throws,
     * rather than reading as nothing being left.
     */
    public boolean adoptRunningEnvironment(Environment environment) {
        requireNotShuttingDown(environment);
        Optional<InspectContainerResponse> airflow = runningContainer(airflowContainerName(environment));
        Optional<InspectContainerResponse> db = runningContainer(dbContainerName(environment));
        if (airflow.isEmpty() || db.isEmpty()) {
            return false;
        }
        Map<String, String> airflowEnv = envVariables(airflow.get());
        if (!hasSecrets(airflowEnv) || !letsUsersBeSet(environment.getAirflowVersion(), airflowEnv)
                || MwaaIdentityCenter.isEnabled(environment) && !airflowEnv.containsKey(CHECK_AUTHORIZATION_URL)) {
            return false;
        }
        ContainerInfo info = lifecycleManager.adopt(airflow.get().getId(), List.of(AIRFLOW_WEBSERVER_PORT),
                containerBuilder.resolveDockerNetwork(config.services().mwaa().dockerNetwork()));
        applySecrets(environment, airflowEnv);
        environment.setDbContainerId(db.get().getId());
        environment.setAirflowContainerId(info.containerId());
        applyAirflowEndpoint(environment, info);
        // Which session it holds is not recorded, and one Floci did not store ended with the Floci that minted it.
        environment.setExecutionRoleKeyId(airflowEnv.containsKey(ContainerCredentialsEndpoint.FULL_URI) ? "" : null);
        renewExecutionRoleSession(environment);
        if (!AIRFLOW_HOME.equals(airflowEnv.get("AIRFLOW_HOME"))) {
            linkAirflowHomeInOlderContainer(environment);
        }
        if (marksItsLog(airflow.get())) {
            Instant since = Instant.now();
            logReaders.put(info.containerId(),
                    logShipper.followSince(environment, info.containerId(), since, currentStep(environment)));
        }
        LOG.infov("Took over the running containers of MWAA environment {0}", environment.getName());
        return true;
    }

    /** Whether the container lets the web proxy set its Airflow users, for which 3.0 has to take a password. */
    private static boolean letsUsersBeSet(String airflowVersion, Map<String, String> airflowEnv) {
        return !isAirflow3(airflowVersion) || isAtLeast(airflowVersion, 3, 1)
                || airflowEnv.containsKey(FAB_AUTH_BACKENDS_ENV);
    }

    /**
     * Serves the role's session from now on, and waits until it is there, 30 seconds at most: the startup script may
     * call AWS at once.
     */
    private static String serveRoleSessionCommand() {
        return "rm -f " + ROLE_SESSION_SERVED + "\n"
                + "(while true; do python3 -c '" + ROLE_SESSION_SERVER + "' " + REQUIREMENTS_DIR + "/"
                + ROLE_SESSION_FILE + " " + ROLE_SESSION_PORT + " " + ROLE_SESSION_SERVED + "; sleep 5; done) &\n"
                + "_FLOCI_WAITED=0\n"
                + "while [ ! -f " + ROLE_SESSION_SERVED + " ] && [ $_FLOCI_WAITED -lt 300 ]; do\n"
                + "sleep 0.1; _FLOCI_WAITED=$((_FLOCI_WAITED + 1))\ndone\n";
    }

    /** How often {@link #renewExecutionRoleSession} has to run. */
    public long executionRoleRenewalSeconds() {
        return executionRole.renewalIntervalSeconds();
    }

    /**
     * Hands the Airflow container its role's session once that has rotated. A container started without one keeps the
     * credentials it has, and one whose role is gone the session that ended with it.
     */
    public void renewExecutionRoleSession(Environment environment) {
        if (environment.getExecutionRoleKeyId() == null) {
            return;
        }
        // Read first: an update can replace the container meanwhile, and the new one has the new role's session.
        String containerId = environment.getAirflowContainerId();
        Optional<SessionCredential> session = executionRole.current(environment);
        if (session.isPresent() && !session.get().getAccessKeyId().equals(environment.getExecutionRoleKeyId())
                && copyRoleSession(containerId, session.get())
                && containerId.equals(environment.getAirflowContainerId())) {
            environment.setExecutionRoleKeyId(session.get().getAccessKeyId());
        }
    }

    private boolean copyRoleSession(String containerId, SessionCredential session) {
        return copyFileIntoContainer(containerId, REQUIREMENTS_DIR, ROLE_SESSION_FILE,
                ContainerCredentialsEndpoint.asJson(session).getBytes(StandardCharsets.UTF_8));
    }

    /** Whether the container's log says what each line is from, which one an older Floci started does not. */
    private static boolean marksItsLog(InspectContainerResponse container) {
        String[] command = container.getConfig() == null ? null : container.getConfig().getCmd();
        return command != null && Arrays.stream(command).anyMatch(part -> part.contains(MwaaLogOutput.STEP_MARK));
    }

    /** The step the container's bootstrap script is at: a restart of Floci can find it still installing packages. */
    private String currentStep(Environment environment) {
        try {
            return execInContainer(environment.getAirflowContainerId(), new String[]{"cat", MwaaLogOutput.STEP_PATH})
                    .stdout().strip();
        } catch (Exception e) {
            LOG.warnv("Could not read what the Airflow container of MWAA environment {0} is at: {1}",
                    environment.getName(), e.getMessage());
            return MwaaLogOutput.WEB_SERVER;
        }
    }

    /**
     * Gives a running container an older Floci started Amazon MWAA's Airflow home, which leads to the one it uses, so
     * its tasks run on. One that cannot get it serves as it did before.
     */
    private void linkAirflowHomeInOlderContainer(Environment environment) {
        try {
            linkAirflowHome(environment.getAirflowContainerId());
        } catch (RuntimeException e) {
            LOG.warnv("Could not create {0} in the Airflow container of MWAA environment {1}: {2}", AIRFLOW_HOME,
                    environment.getName(), e.getMessage());
        }
    }

    private void linkAirflowHome(String containerId) {
        RetryingTarCopier.copySymlink(lifecycleManager.getDockerClient(), containerId, AIRFLOW_HOME_PARENT,
                AIRFLOW_HOME_NAME, IMAGE_AIRFLOW_HOME);
    }

    /**
     * Reads back the secrets the environment's metadata database was set up with from a container left under its
     * Airflow name, running or not, for an environment stored before Floci kept them. False when none is left or it
     * does not name them; a Docker that cannot say throws, rather than reading as none being left.
     */
    public boolean recoverSecrets(Environment environment) {
        for (String name : namesOf(airflowContainerName(environment))) {
            Optional<InspectContainerResponse> airflow = inspectNamed(name);
            if (airflow.isPresent() && hasSecrets(envVariables(airflow.get()))) {
                applySecrets(environment, envVariables(airflow.get()));
                return true;
            }
        }
        return false;
    }

    private Optional<InspectContainerResponse> runningContainer(String name) {
        for (String candidate : namesOf(name)) {
            Optional<InspectContainerResponse> container = inspectNamed(candidate).filter(inspect ->
                    inspect.getState() != null && Boolean.TRUE.equals(inspect.getState().getRunning()));
            if (container.isPresent()) {
                return container;
            }
        }
        return Optional.empty();
    }

    /** The container of that name, or empty when Docker has none; a Docker that cannot say throws. */
    private Optional<InspectContainerResponse> inspectNamed(String name) {
        try {
            return Optional.of(lifecycleManager.getDockerClient().inspectContainerCmd(name).exec());
        } catch (NotFoundException expected) {
            // No container of that name, which is what the caller asks.
            return Optional.empty();
        }
    }

    /** A container's name, current and from before the {@code floci-aws-} prefix, which may have left one. */
    private List<String> namesOf(String name) {
        String legacy = ContainerStorageHelper.legacyDockerName(config, name);
        return legacy.equals(name) ? List.of(name) : List.of(name, legacy);
    }

    private static Map<String, String> envVariables(InspectContainerResponse container) {
        String[] entries = container.getConfig() == null ? null : container.getConfig().getEnv();
        return variablesOf(entries == null ? List.of() : List.of(entries));
    }

    private static Map<String, String> variablesOf(List<String> entries) {
        Map<String, String> variables = new HashMap<>();
        for (String entry : entries) {
            int equals = entry.indexOf('=');
            if (equals > 0) {
                variables.put(entry.substring(0, equals), entry.substring(equals + 1));
            }
        }
        return variables;
    }

    private static boolean hasSecrets(Map<String, String> airflowEnv) {
        return dbPasswordOf(airflowEnv.get("AIRFLOW__DATABASE__SQL_ALCHEMY_CONN")) != null
                && airflowEnv.get("AIRFLOW__CORE__FERNET_KEY") != null
                && airflowEnv.get("_AIRFLOW_WWW_USER_PASSWORD") != null;
    }

    private static void applySecrets(Environment environment, Map<String, String> airflowEnv) {
        environment.setDbPassword(dbPasswordOf(airflowEnv.get("AIRFLOW__DATABASE__SQL_ALCHEMY_CONN")));
        environment.setFernetKey(airflowEnv.get("AIRFLOW__CORE__FERNET_KEY"));
        environment.setAirflowAdminPassword(airflowEnv.get("_AIRFLOW_WWW_USER_PASSWORD"));
    }

    /** The password of the Postgres URL {@link #startAirflowContainer} gives Airflow, or null for any other. */
    static String dbPasswordOf(String sqlAlchemyConn) {
        if (sqlAlchemyConn == null || !sqlAlchemyConn.startsWith(SQL_ALCHEMY_CONN_PREFIX)) {
            return null;
        }
        int at = sqlAlchemyConn.lastIndexOf('@');
        return at > SQL_ALCHEMY_CONN_PREFIX.length()
                ? sqlAlchemyConn.substring(SQL_ALCHEMY_CONN_PREFIX.length(), at) : null;
    }

    /** Stops Floci from starting or taking over environments, so none outlives the shutdown it overtakes. */
    public synchronized void markShuttingDown() {
        shuttingDown = true;
    }

    public synchronized boolean isShuttingDown() {
        return shuttingDown;
    }

    private synchronized void requireNotShuttingDown(Environment environment) {
        if (shuttingDown) {
            throw new ShuttingDownException("Floci is shutting down; MWAA environment " + environment.getName()
                    + " was not started");
        }
    }

    /**
     * Removes the containers this start started once Floci began shutting down meanwhile: the shutdown stops the
     * environments' containers by the IDs they hold, and may have done so before this start recorded its own.
     */
    private void stopIfOvertaken(Environment environment) {
        boolean overtaken;
        synchronized (this) {
            overtaken = shuttingDown;
        }
        if (overtaken) {
            stopOwnContainers(environment);
            throw new ShuttingDownException("Floci is shutting down; MWAA environment " + environment.getName()
                    + " was not started");
        }
    }

    // Package-private (not private) so MwaaEnvironmentManagerTest can exercise container-spec
    // construction directly with a mocked ContainerLifecycleManager, without needing to also mock
    // the exec-based Postgres readiness wait that startEnvironment() performs first.
    void startAirflowContainer(Environment environment, String airflowVersion, String dbIp, String dbPassword,
                               byte[] startupScriptContent, byte[] requirementsContent, byte[] pluginsContent) {
        startAirflowContainer(environment, airflowVersion, dbIp, dbPassword, startupScriptContent, requirementsContent,
                pluginsContent, currentVolumes(environment));
    }

    private void startAirflowContainer(Environment environment, String airflowVersion, String dbIp, String dbPassword,
                                       byte[] startupScriptContent, byte[] requirementsContent,
                                       byte[] pluginsContent, Volumes volumes) {
        String name = environment.getName();
        String airflowContainerName = airflowContainerName(environment);
        String dagsVolume = volumes.dags();
        String logsVolume = volumes.logs();

        lifecycleManager.removeIfExists(airflowContainerName);
        lifecycleManager.ensureVolume(dagsVolume);
        lifecycleManager.ensureVolume(logsVolume);

        String image = airflowImage(airflowVersion);
        // The environment's own, generated the first time it starts.
        if (environment.getAirflowAdminPassword() == null) {
            environment.setAirflowAdminPassword(generateSecret(24));
        }
        if (environment.getFernetKey() == null) {
            environment.setFernetKey(generateFernetKey());
        }
        String adminPassword = environment.getAirflowAdminPassword();
        String sqlAlchemyConn = SQL_ALCHEMY_CONN_PREFIX + dbPassword + "@" + dbIp + ":" + POSTGRES_PORT + "/airflow";

        // Points DAG code's own AWS SDK calls (boto3, botocore) at Floci itself, the same way
        // Lambda/ECS containers already do via LaunchedContainerAwsEnv — otherwise a real DAG's
        // boto3.client("s3") etc. would target real AWS instead of this emulator.
        List<String> env = new ArrayList<>(awsEnv.sdkBaselineEnv(regionOf(environment), Optional.empty(),
                Optional.empty(), environmentAccount(environment)));
        // As on AWS, the role's session comes from the container credentials provider, behind any keys the DAG code or
        // the startup script brings. A role Floci does not know leaves the environment's account, as for a Lambda function.
        Optional<SessionCredential> session = executionRole.current(environment);
        if (session.isPresent()) {
            env.removeIf(entry -> KEY_VARS.contains(entry.substring(0, entry.indexOf('='))));
            env.add(ContainerCredentialsEndpoint.FULL_URI + "=" + ROLE_SESSION_URI);
        } else {
            LOG.warnv("MWAA environment {0}: no role {1} in its account, so its DAG code runs with its account''s "
                    + "placeholder credentials", name, environment.getExecutionRoleArn());
        }
        env.addAll(List.of(
                "AIRFLOW__CORE__EXECUTOR=LocalExecutor",
                "AIRFLOW__DATABASE__SQL_ALCHEMY_CONN=" + sqlAlchemyConn,
                "AIRFLOW__CORE__SQL_ALCHEMY_CONN=" + sqlAlchemyConn,
                "AIRFLOW__CORE__FERNET_KEY=" + environment.getFernetKey(),
                "AIRFLOW__CORE__LOAD_EXAMPLES=false",
                "AIRFLOW_HOME=" + AIRFLOW_HOME,
                "_AIRFLOW_WWW_USER_USERNAME=" + AIRFLOW_ADMIN_USER,
                "_AIRFLOW_WWW_USER_PASSWORD=" + adminPassword));
        boolean identityCenter = MwaaIdentityCenter.isEnabled(environment);
        Set<String> teams = MwaaTeams.of(environment).keySet();
        if (identityCenter) {
            env.add(CHECK_AUTHORIZATION_URL + "=" + variablesOf(env).get("AWS_ENDPOINT_URL")
                    + MwaaAuthorizationController.PATH);
        }
        env.addAll(webserverEnv(airflowVersion, environment.getAirflowConfigurationOptions(), identityCenter));
        env.addAll(airflowConfigurationOptionsEnv(environment.getAirflowConfigurationOptions(), airflowVersion));
        if (!teams.isEmpty() && env.removeIf(entry -> entry.startsWith(DAG_BUNDLES + "="))) {
            LOG.warnv("Ignoring dag_processor.dag_bundle_config_list of MWAA environment {0}: its DAG bundles are the "
                    + "folders of its teams", name);
        }
        env.addAll(teamsEnv(teams));
        env.addAll(signInRateLimitEnv(airflowVersion, environment.getAirflowConfigurationOptions()));
        env.addAll(loggingEnv(environment));
        MwaaStatsdCollector.AIRFLOW_ENV.forEach((variable, value) -> env.add(variable + "=" + value));

        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                .withName(airflowContainerName)
                .withEnv(env)
                // Overrides the stock apache/airflow entrypoint, which is designed to run a single
                // role per container. This runs migrations, the admin bootstrap (using the stock
                // _AIRFLOW_WWW_USER_* var names, since the stock entrypoint's own auto-creation
                // logic is bypassed along with the rest of it), then backgrounds the triggerer, the
                // scheduler and, on Airflow 3, the DAG processor, and execs the webserver (Airflow 3's
                // API server) as PID 1 so container signals reach it directly.
                .withEntrypoint(List.of("sh", "-c"))
                .withCmd(List.of(airflowBootstrapScript(airflowVersion,
                        isTriggererEnabled(environment.getAirflowConfigurationOptions()), session.isPresent(), teams)))
                .withNamedVolume(dagsVolume, DAGS_MOUNT)
                .withNamedVolume(logsVolume, LOGS_MOUNT)
                .withDockerNetwork(config.services().mwaa().dockerNetwork())
                // Both, so the host of AWS_ENDPOINT_URL resolves wherever Floci itself runs.
                .withHostDockerInternalOnLinux()
                .withEmbeddedDns()
                .withLogRotation()
                .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                        "mwaa", name, environmentAccount(environment), regionOf(environment)));

        if (!containerDetector.isRunningInContainer()) {
            specBuilder.withDynamicPort(AIRFLOW_WEBSERVER_PORT);
        } else {
            specBuilder.withExposedPort(AIRFLOW_WEBSERVER_PORT);
        }

        ContainerSpec spec = specBuilder.build();
        // create -> inject startup.sh and requirements.txt (if configured) + the sudoers grant -> start,
        // so they exist before the entrypoint runs: the same sequencing EksClusterManager uses to inject
        // registries.yaml/the webhook kubeconfig before the k3s container's entrypoint boots.
        String containerId = lifecycleManager.create(spec);
        ContainerInfo info;
        try {
            joinVpcNetwork(environment, containerId);
            linkAirflowHome(containerId);
            // Real MWAA documents startup scripts using "sudo yum install ..." as the baseline way
            // to install OS packages — sudo is assumed to just work for the airflow user. The stock
            // apache/airflow image ships sudo but requires a password, so without this grant every
            // sudo line in a script copied from AWS's own docs would hang/fail. Granted unconditionally
            // (not only when a startup script is configured), matching that it's a baseline capability
            // of the environment on real MWAA, not something tied to having a script at all.
            // Best-effort: absence of sudo access doesn't mean requested configuration was silently
            // skipped, just that "sudo" lines in a startup script won't work.
            copyFileIntoContainer(containerId, "/etc/sudoers.d", "floci-airflow-nopasswd",
                    (CONTAINER_OS_USER + " ALL=(ALL) NOPASSWD:ALL\n").getBytes(StandardCharsets.UTF_8));
            if (session.isPresent()) {
                requireInjected(copyRoleSession(containerId, session.get()), "execution role's session", containerId,
                        environment);
            }
            if (identityCenter) {
                requireInjected(copyFileIntoContainer(containerId, IMAGE_AIRFLOW_HOME, TEAM_AUTH_MANAGER_FILE,
                        teamAuthManager()), "auth manager", containerId, environment);
            }
            if (startupScriptContent != null && startupScriptContent.length > 0) {
                // Unlike the sudoers grant (best-effort infra) or DAG-file sync (a bad DAG must never
                // fail the environment), a *configured* startup script is the user's explicit request —
                // if injection fails, the entrypoint's "if [ -f /startup.sh ]" guard would just silently
                // skip it and the environment would reach AVAILABLE without ever having applied the
                // requested setup. Hard-fail instead, matching real MWAA gating environment creation on
                // startup-script failure.
                requireInjected(copyFileIntoContainer(containerId, "/", "startup.sh", startupScriptContent),
                        "startup script", containerId, environment);
            }
            if (requirementsContent != null && requirementsContent.length > 0) {
                requireInjected(copyRequirementsIntoContainer(containerId, airflowVersion, requirementsContent),
                        "requirements.txt", containerId, environment);
            }
            if (pluginsContent != null) {
                requireInjected(copyFileIntoContainer(containerId, REQUIREMENTS_DIR, PLUGINS_FILE, pluginsContent),
                        "plugins.zip", containerId, environment);
            }
            info = lifecycleManager.startCreated(containerId, spec);
        } catch (Exception e) {
            lifecycleManager.removeIfExists(containerId);
            releaseVpcLeaseIfGone(containerId);
            throw e;
        }
        environment.setAirflowContainerId(info.containerId());
        environment.setExecutionRoleKeyId(session.map(SessionCredential::getAccessKeyId).orElse(null));
        applyAirflowEndpoint(environment, info);
        logReaders.put(info.containerId(), logShipper.follow(environment, info.containerId()));

        LOG.infov("Started Airflow container {0} for MWAA environment {1} (image {2}), reachable at {3}:{4}",
                info.containerId(), name, image, environment.getAirflowInternalHost(),
                String.valueOf(environment.getAirflowInternalPort()));
    }

    /** Where Floci reaches the Airflow container's webserver, as the container's start or takeover reports it. */
    private static void applyAirflowEndpoint(Environment environment, ContainerInfo info) {
        ContainerLifecycleManager.EndpointInfo endpoint = info.getEndpoint(AIRFLOW_WEBSERVER_PORT);
        if (endpoint != null) {
            environment.setAirflowInternalHost(endpoint.host());
            environment.setAirflowInternalPort(endpoint.port());
        } else {
            environment.setAirflowInternalHost("localhost");
            environment.setAirflowInternalPort(AIRFLOW_WEBSERVER_PORT);
        }
    }

    /**
     * Polls the Airflow container's unauthenticated health endpoint ({@code /health}, which Airflow 3
     * moved to {@code /api/v2/monitor/health}) until {@link #isHealthy} accepts it.
     */
    public boolean isReady(Environment environment) {
        String host = environment.getAirflowInternalHost();
        if (host == null || environment.getAirflowContainerId() == null) {
            return false;
        }
        String airflowVersion = environment.getAirflowVersion();
        String url = "http://" + host + ":" + environment.getAirflowInternalPort() + healthPath(airflowVersion);
        try {
            HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(2000);
            if (conn.getResponseCode() != 200) {
                return false;
            }
            String body;
            try (InputStream in = conn.getInputStream()) {
                body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            return isHealthy(body, airflowVersion, isTriggererEnabled(environment.getAirflowConfigurationOptions()));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Requires {@code metadatabase}, {@code scheduler} and {@code triggerer} to report
     * {@code "healthy"}, so an environment is never AVAILABLE without the triggerer its deferrable
     * tasks need, and on Airflow 3 {@code dag_processor} too: DAGs are parsed there, not in the
     * scheduler. An environment that turned its triggerer off is not held to it.
     */
    static boolean isHealthy(String body, String airflowVersion, boolean triggererEnabled) {
        return healthySection(body, "metadatabase") && healthySection(body, "scheduler")
                && (!triggererEnabled || healthySection(body, "triggerer"))
                && (!isAirflow3(airflowVersion) || healthySection(body, "dag_processor"));
    }

    /** "If set to False, Amazon MWAA will not start any triggerer processes"; the default is True (user guide). */
    static boolean isTriggererEnabled(Map<String, String> options) {
        return options == null || !"false".equalsIgnoreCase(options.get(TRIGGERER_ENABLED_OPTION));
    }

    static String healthPath(String airflowVersion) {
        return isAirflow3(airflowVersion) ? "/api/v2/monitor/health" : "/health";
    }

    /**
     * True when either container backing this environment, Postgres or Airflow, was created but is
     * no longer running: for example a startup script or {@code airflow db migrate} failing
     * partway through kills the Airflow container, or the Postgres container itself dies (out of
     * memory, its volume filling up), which never surfaces as an Airflow-side failure since the
     * Airflow process itself keeps running, just never reporting {@code metadatabase} healthy.
     * {@code docker start} only launches a container's entrypoint and returns immediately, so
     * nothing else observes either of those; {@link MwaaService}'s readiness poller uses this to
     * stop waiting on containers that will never let the environment answer {@code /health},
     * instead of leaving the environment at CREATING forever.
     */
    public boolean hasAnyContainerExited(Environment environment) {
        return hasContainerExited(environment.getDbContainerId(), "Postgres", environment)
                || hasContainerExited(environment.getAirflowContainerId(), "Airflow", environment);
    }

    private boolean hasContainerExited(String containerId, String label, Environment environment) {
        if (containerId == null) {
            return false;
        }
        try {
            InspectContainerResponse inspect = lifecycleManager.getDockerClient().inspectContainerCmd(containerId).exec();
            return !Boolean.TRUE.equals(inspect.getState().getRunning());
        } catch (NotFoundException e) {
            return true;
        } catch (Exception e) {
            // Inconclusive (a transient Docker daemon issue, not "the container is gone"): treat as
            // still running, like isReady()'s own catch-all does for a failed /health call, so one
            // bad inspect doesn't wrongly fail this environment or, since the readiness poller
            // shares one loop across every CREATING environment, escape and starve every other
            // environment's check for this poll tick.
            LOG.warnv("Could not inspect {0} container {1} for environment {2}: {3}",
                    label, containerId, environment.getName(), e.getMessage());
            return false;
        }
    }

    /** Crude but dependency-free check for {@code "<section>":{"status":"healthy"...}} in the /health JSON. */
    static boolean healthySection(String body, String section) {
        int idx = body.indexOf("\"" + section + "\"");
        if (idx < 0) {
            return false;
        }
        int statusIdx = body.indexOf("\"status\"", idx);
        if (statusIdx < 0) {
            return false;
        }
        int healthyIdx = body.indexOf("\"healthy\"", statusIdx);
        int nextSectionCommaIdx = body.indexOf("},", idx);
        return healthyIdx >= 0 && (nextSectionCommaIdx < 0 || healthyIdx < nextSectionCommaIdx + 2);
    }

    /**
     * Stops and removes both containers and all three named volumes for the given environment, under either naming
     * scheme: the containers by the IDs it holds, and any left under its names, which a restart may not have taken
     * over. A container Docker will not remove is logged, and the delete goes on, as it always has.
     */
    public void stopEnvironment(Environment environment) {
        stopContainers(environment);
        executionRole.revoke(environment);
        for (String volume : allVolumeNames(environment)) {
            lifecycleManager.removeVolume(volume);
        }
        LOG.infov("Stopped MWAA containers for environment {0}", environment.getName());
    }

    /**
     * Stops and removes the environment's containers, by the IDs it holds and under its names, and keeps its
     * volumes, so its metadata database and DAGs are there when its containers start again. By name too, since an
     * environment the startup restore has not reached yet holds no IDs. A container Docker will not remove is logged.
     */
    public void stopContainers(Environment environment) {
        stopOwnContainers(environment);
        try {
            removeSurvivingContainers(environment);
        } catch (RuntimeException e) {
            LOG.warnv("Could not remove the containers left under MWAA environment {0}''s names: {1}",
                    environment.getName(), e.getMessage());
        }
    }

    /**
     * Stops and removes the containers the environment holds the IDs of, and nothing else: another environment created
     * under its name since has containers of the same names.
     */
    public void stopOwnContainers(Environment environment) {
        if (environment.getAirflowContainerId() != null) {
            lifecycleManager.stopAndRemove(environment.getAirflowContainerId(),
                    logReaders.get(environment.getAirflowContainerId()));
            // Closed by now, unless Docker could neither stop nor remove the container.
            stopReadingLog(environment.getAirflowContainerId());
            releaseVpcLeaseIfGone(environment.getAirflowContainerId());
        }
        if (environment.getDbContainerId() != null) {
            lifecycleManager.stopAndRemove(environment.getDbContainerId(), null);
        }
    }

    /**
     * Removes the containers under the environment's names, current and from before the {@code floci-aws-} prefix:
     * ones a Floci that stopped without removing them left behind. Throws when Docker cannot say which are left or
     * will not remove one, so nothing starts beside it on the same volumes.
     */
    private void removeSurvivingContainers(Environment environment) {
        for (String current : List.of(airflowContainerName(environment), dbContainerName(environment))) {
            for (String name : namesOf(current)) {
                Optional<InspectContainerResponse> survivor = inspectNamed(name);
                if (survivor.isPresent()) {
                    removeSurvivor(survivor.get().getId());
                    releaseVpcLeaseIfGone(survivor.get().getId());
                }
            }
        }
    }

    /**
     * Removes a container, after the rest of its log is read when Floci is reading it: what Airflow wrote just before
     * it exited is only there. A container Docker will not remove keeps its reader, for the next attempt.
     */
    private void removeSurvivor(String containerId) {
        Closeable reader = logReaders.get(containerId);
        if (reader == null) {
            lifecycleManager.removeIfExistsStrict(containerId);
            return;
        }
        lifecycleManager.stopAndRemoveStrict(containerId, reader);
        logReaders.remove(containerId);
    }

    private void stopReadingLog(String containerId) {
        Closeable reader = logReaders.remove(containerId);
        if (reader == null) {
            return;
        }
        try {
            reader.close();
        } catch (IOException e) {
            LOG.debugv("Could not stop reading the log of container {0}: {1}", containerId, e.getMessage());
        }
    }

    /** The volumes an environment's containers mount: its database, its DAGs and its logs. */
    private record Volumes(String db, String dags, String logs) {
        List<String> all() {
            return List.of(db, dags, logs);
        }
    }

    private Volumes currentVolumes(Environment environment) {
        String airflowContainerName = airflowContainerName(environment);
        return new Volumes(dbContainerName(environment), airflowContainerName + "-dags",
                airflowContainerName + "-logs");
    }

    /**
     * The volumes the environment's data is on: each under its current name, or under its name from before the
     * {@code floci-aws-} prefix when only that one is left.
     */
    private Volumes keptVolumes(Environment environment) {
        Set<String> existing = existingVolumes();
        Volumes current = currentVolumes(environment);
        return new Volumes(kept(current.db(), existing), kept(current.dags(), existing),
                kept(current.logs(), existing));
    }

    private String kept(String volume, Set<String> existing) {
        String legacy = ContainerStorageHelper.legacyDockerName(config, volume);
        return !existing.contains(volume) && existing.contains(legacy) ? legacy : volume;
    }

    /** Every volume name the environment may have, current and from before the {@code floci-aws-} prefix. */
    private List<String> allVolumeNames(Environment environment) {
        Set<String> names = new LinkedHashSet<>();
        for (String volume : currentVolumes(environment).all()) {
            names.addAll(namesOf(volume));
        }
        return List.copyOf(names);
    }

    private Set<String> existingVolumes() {
        return lifecycleManager.tryListVolumeNames().orElseThrow(() -> new IllegalStateException(
                "Docker could not list its volumes, so the MWAA environment's data could not be found"));
    }

    /**
     * Puts the Airflow container on the VPC network of the environment's {@code NetworkConfiguration}, at an
     * address leased from its first subnet, before the container starts: Amazon MWAA runs the environment's
     * workers in those subnets, so its DAGs reach what the VPC holds (an EC2 instance, a database) by private
     * address. The container keeps the network it was created on, which holds its metadata database. Without
     * Docker-backed VPC networks, or for subnets EC2 does not know, it stays there alone. The subnet is checked and
     * the lease recorded while EC2 holds its subnet references, so a DeleteSubnet cannot pass its dependency check
     * between the two ({@link #holdsSubnet}).
     */
    void joinVpcNetwork(Environment environment, String containerId) {
        // Provisioning can run outside the CreateEnvironment request, so the environment's account is named.
        vpcLeases.join(environmentAccount(environment), regionOf(environment), null, firstSubnet(environment),
                containerId, environment.getName());
    }

    /**
     * Re-claims the VPC address an environment's Airflow container still holds after Floci restarts, when it was
     * kept running ({@code keep-running-on-shutdown}): the address leases are in memory, so without this EC2 could
     * hand the same address to an instance and Docker would refuse it. The container is found by its name, current or
     * from before the {@code floci-aws-} prefix; none of either name means none outlived the restart. A Docker that
     * cannot say throws.
     */
    void reclaimVpcAddress(Environment environment) {
        String subnetId = firstSubnet(environment);
        if (ec2Service == null || subnetId == null) {
            return;
        }
        for (String name : namesOf(airflowContainerName(environment))) {
            Optional<InspectContainerResponse> kept = inspectNamed(name);
            if (kept.isPresent()) {
                InspectContainerResponse inspect = kept.get();
                Collection<ContainerNetwork> networks = inspect.getNetworkSettings() == null
                        || inspect.getNetworkSettings().getNetworks() == null
                        ? List.of() : inspect.getNetworkSettings().getNetworks().values();
                vpcLeases.reclaim(environmentAccount(environment), regionOf(environment), subnetId, inspect.getId(),
                        networks.stream().map(ContainerNetwork::getIpAddress).toList(), environment.getName());
                return;
            }
        }
    }

    /** Whether a live Airflow container of the account holds an address in the subnet. */
    boolean holdsSubnet(String accountId, String region, String subnetId) {
        return vpcLeases.holdsSubnet(accountId, region, subnetId);
    }

    /** Whether a live Airflow container of the account is on the VPC's network. */
    boolean holdsVpc(String accountId, String region, String vpcId) {
        return vpcLeases.holdsVpc(accountId, region, vpcId);
    }

    private static String firstSubnet(Environment environment) {
        NetworkConfiguration network = environment.getNetworkConfiguration();
        List<String> subnetIds = network == null ? null : network.getSubnetIds();
        return subnetIds == null || subnetIds.isEmpty() ? null : subnetIds.getFirst();
    }

    /** Gives the container's VPC address back once Docker no longer has the container. */
    private void releaseVpcLeaseIfGone(String containerId) {
        vpcLeases.releaseIfGone(containerId);
    }

    /** Writes {@code content} to {@code file} inside the Airflow container. */
    public void copyDagFile(Environment environment, DagFile file, byte[] content) {
        copyFileIntoContainer(environment.getAirflowContainerId(), folderOf(file.team()), file.path(), content);
    }

    private static String folderOf(String team) {
        return team == null ? DAGS_MOUNT : TEAMS_FOLDER + "/" + team;
    }

    /**
     * The files of the DAG folders in the Airflow container, leaving out the {@code __pycache__} Python writes there:
     * what the DAG volume holds, which after a restart may include DAGs removed from S3 while
     * Floci was stopped. A listing that fails throws, rather than reading as an empty folder.
     */
    public List<DagFile> listDagFiles(Environment environment) {
        ContainerExec.Result result;
        try {
            result = execInContainer(environment.getAirflowContainerId(),
                    MwaaTeams.of(environment).isEmpty() ? new String[]{"find", DAGS_MOUNT, "-type", "f"}
                            : new String[]{"find", DAGS_MOUNT, TEAMS_FOLDER, "-type", "f"});
        } catch (Exception e) {
            throw new IllegalStateException("Could not list the DAGs of MWAA environment " + environment.getName(), e);
        }
        if (result.exitCode() != 0) {
            throw new IllegalStateException("Could not list the DAGs of MWAA environment " + environment.getName()
                    + ": " + result.stderr());
        }
        return result.stdout().lines()
                .filter(line -> !line.contains("__pycache__/"))
                .map(MwaaEnvironmentManager::dagFile)
                .filter(Objects::nonNull)
                .toList();
    }

    /** The DAG file at {@code path} in the container, or {@code null} for a path in none of the DAG folders. */
    private static DagFile dagFile(String path) {
        if (path.startsWith(DAGS_MOUNT + "/")) {
            return new DagFile(null, path.substring(DAGS_MOUNT.length() + 1));
        }
        if (!path.startsWith(TEAMS_FOLDER + "/")) {
            return null;
        }
        String[] teamAndFile = path.substring(TEAMS_FOLDER.length() + 1).split("/", 2);
        return teamAndFile.length == 2 ? new DagFile(teamAndFile[0], teamAndFile[1]) : null;
    }

    /** Removes {@code file} from the Airflow container (best-effort). */
    public void removeDagFile(Environment environment, DagFile file) {
        try {
            execInContainer(environment.getAirflowContainerId(),
                    new String[]{"rm", "-f", folderOf(file.team()) + "/" + file.path()});
        } catch (Exception e) {
            LOG.warnv("Could not remove DAG {0} from environment {1}: {2}",
                    file, environment.getName(), e.getMessage());
        }
    }

    /**
     * Writes requirements.txt into the running container and installs it with
     * {@link #requirementsInstallScript}, for a requirements file whose content changed after the
     * environment started. The script's own time limit stops pip before this exec gives up waiting,
     * so a timed-out install never keeps running beside the next one.
     */
    public void installRequirements(Environment environment, byte[] requirementsContent) {
        String containerId = environment.getAirflowContainerId();
        if (containerId == null
                || !copyRequirementsIntoContainer(containerId, environment.getAirflowVersion(), requirementsContent)) {
            return;
        }
        try {
            ContainerExec.Result result = ContainerExec.runMerged(lifecycleManager.getDockerClient(), containerId,
                    new String[]{"sh", INSTALL_SCRIPT_PATH}, REQUIREMENTS_INSTALL_TIMEOUT_SECONDS + 60)
                    .throwIfTimedOut(containerId);
            logShipper.requirementsInstalled(environment, result.stdout());
            if (result.exitCode() != 0) {
                LOG.warnv("pip install -r requirements.txt exited {0} for environment {1}: {2}",
                        String.valueOf(result.exitCode()), environment.getName(), result.stdout());
            } else {
                LOG.infov("Installed requirements.txt for MWAA environment {0}", environment.getName());
            }
        } catch (Exception e) {
            LOG.warnv("Failed to install requirements for environment {0}: {1}", environment.getName(), e.getMessage());
        }
    }

    /**
     * Runs {@code airflow <cliCommand>} inside the Airflow container. The command is split into
     * arguments with POSIX quoting rules and executed without a shell, so shell syntax such as
     * {@code ;}, {@code |} or {@code $(...)} reaches Airflow as plain arguments.
     */
    public ContainerExec.Result runAirflowCli(String airflowContainerId, String airflowVersion, String cliCommand)
            throws Exception {
        List<String> arguments = splitCliArguments(cliCommand);
        if (!isSupportedCliCommand(arguments, airflowVersion)) {
            return new ContainerExec.Result(1, "", "Command is not supported by Amazon MWAA\n", false);
        }
        List<String> argv = new ArrayList<>();
        argv.add("airflow");
        argv.addAll(arguments);
        return execInContainer(airflowContainerId, argv.toArray(new String[0]));
    }

    static boolean isSupportedCliCommand(List<String> arguments, String airflowVersion) {
        if (arguments.isEmpty()) {
            return false;
        }
        if (MWAA_CLI_COMMANDS.contains(arguments.getFirst())) {
            return true;
        }
        boolean airflow3 = isAirflow3(airflowVersion);
        Set<String> subcommands = (airflow3 ? MWAA_CLI_SUBCOMMANDS_V3 : MWAA_CLI_SUBCOMMANDS)
                .get(arguments.getFirst());
        if (arguments.size() < 2 || subcommands == null || !subcommands.contains(arguments.get(1))) {
            return false;
        }
        // Amazon MWAA's CLI reference lists "providers notifications" from v2.8 on. It is the one
        // v2 command above whose minimum is newer than v2.7.2, the oldest version MWAA still offers.
        boolean providersNotifications = "providers".equals(arguments.getFirst())
                && "notifications".equals(arguments.get(1));
        return !providersNotifications || isAtLeast(airflowVersion, 2, 8);
    }

    /**
     * Splits a CLI command line into arguments using POSIX shell quoting without any expansion:
     * spaces, tabs and newlines separate arguments, single quotes are literal, double quotes honour
     * backslash escapes of {@code $}, backtick, {@code "}, backslash and newline, an unquoted
     * backslash escapes the next character, and a backslash-newline pair is removed.
     */
    private static List<String> splitCliArguments(String command) {
        List<String> args = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inWord = false;
        int i = 0;
        while (i < command.length()) {
            char c = command.charAt(i);
            if (c == ' ' || c == '\t' || c == '\n') {
                if (inWord) {
                    args.add(current.toString());
                    current.setLength(0);
                    inWord = false;
                }
                i++;
            } else if (c == '\'') {
                int end = command.indexOf('\'', i + 1);
                if (end < 0) {
                    throw new IllegalArgumentException("Unterminated single quote in CLI command");
                }
                current.append(command, i + 1, end);
                inWord = true;
                i = end + 1;
            } else if (c == '"') {
                i++;
                boolean closed = false;
                while (i < command.length()) {
                    char d = command.charAt(i);
                    if (d == '"') {
                        closed = true;
                        i++;
                        break;
                    }
                    if (d == '\\' && i + 1 < command.length() && "$`\"\\\n".indexOf(command.charAt(i + 1)) >= 0) {
                        if (command.charAt(i + 1) != '\n') {
                            current.append(command.charAt(i + 1));
                        }
                        i += 2;
                    } else {
                        current.append(d);
                        i++;
                    }
                }
                if (!closed) {
                    throw new IllegalArgumentException("Unterminated double quote in CLI command");
                }
                inWord = true;
            } else if (c == '\\') {
                if (i + 1 >= command.length()) {
                    throw new IllegalArgumentException("Trailing backslash in CLI command");
                }
                if (command.charAt(i + 1) != '\n') {
                    current.append(command.charAt(i + 1));
                    inWord = true;
                }
                i += 2;
            } else {
                current.append(c);
                inWord = true;
                i++;
            }
        }
        if (inWord) {
            args.add(current.toString());
        }
        return args;
    }

    /** Routed through {@link ContainerStorageHelper} so multiple Floci instances sharing one Docker
     *  daemon (via {@code FLOCI_DOCKER_RESOURCE_NAMESPACE}) don't collide, same as every other
     *  Docker-backed service (EKS, RDS, ...). */
    String dbContainerName(Environment environment) {
        return ContainerStorageHelper.dockerName(config, "mwaa-" + environmentIdentity(environment) + "-db");
    }

    String airflowContainerName(Environment environment) {
        return ContainerStorageHelper.dockerName(config, "mwaa-" + environmentIdentity(environment) + "-airflow");
    }

    private String environmentIdentity(Environment environment) {
        return environmentAccount(environment) + "." + regionOf(environment) + "." + environment.getName();
    }

    static String environmentAccount(Environment environment) {
        return environment.getAccountId() != null
                ? environment.getAccountId()
                : AwsArnUtils.accountOrDefault(environment.getArn(), "000000000000");
    }

    /** The Region the environment's ARN names, and the default Region for one without an ARN. */
    private String regionOf(Environment environment) {
        return regionResolver.regionOf(environment.getArn());
    }

    /**
     * The Python minor version tag real Amazon MWAA runs for a given {@code AirflowVersion}, so
     * the emulated image matches the same Airflow/Python pairing a requirements.txt built the way
     * AWS documents (a constraint file pinned to that pairing) expects. Per AWS's own Airflow
     * versions table, every version through 2.10.x runs Python 3.11, and 2.11.0 onward (including
     * every 3.x release) runs Python 3.12.
     */
    static String pythonTagFor(String airflowVersion) {
        return isAtLeast(airflowVersion, 2, 11) ? "python3.12" : "python3.11";
    }

    /**
     * Turns off Airflow's sign-in rate limit, which counts sign-ins by client address (5 per 40 seconds by default):
     * every sign-in reaches Airflow from the web proxy's one address, each {@code /aws_mwaa/login} and each UI login
     * it forwards, so the limit would count every client of the environment together. The option moved from
     * {@code webserver} to {@code fab} in Airflow 2.9. An {@code AirflowConfigurationOptions} entry setting it in
     * either section is kept.
     */
    static List<String> signInRateLimitEnv(String airflowVersion, Map<String, String> options) {
        if (options != null && (options.containsKey("webserver.auth_rate_limited")
                || options.containsKey("fab.auth_rate_limited"))) {
            return List.of();
        }
        return List.of((isAtLeast(airflowVersion, 2, 9) ? "AIRFLOW__FAB__" : "AIRFLOW__WEBSERVER__")
                + "AUTH_RATE_LIMITED=False");
    }

    /**
     * Turns off the colors Airflow 2 gives its output, terminal or not, as Amazon MWAA's images do: they hide each
     * line's level. Has Airflow log at {@code DEBUG} when a log type asks for it. An option that sets either is kept.
     */
    static List<String> loggingEnv(Environment environment) {
        Map<String, String> options = environment.getAirflowConfigurationOptions() != null
                ? environment.getAirflowConfigurationOptions() : Map.of();
        List<String> env = new ArrayList<>();
        if (!options.containsKey("logging.colored_console_log")) {
            env.add("AIRFLOW__LOGGING__COLORED_CONSOLE_LOG=False");
        }
        if (!options.containsKey("logging.logging_level") && MwaaLogShipper.wantsDebug(environment)) {
            env.add("AIRFLOW__LOGGING__LOGGING_LEVEL=DEBUG");
        }
        return env;
    }

    /**
     * The settings of the server behind the environment's webserver URL. Airflow 2's webserver only needs its
     * secret key. Airflow 3 replaced it with an API server, which also signs the tokens its REST API and its own
     * task processes authenticate with: all of the container's components need the same secret, and tasks report to
     * the API server inside the container whatever {@code api.base_url} an option sets. The Flask-AppBuilder auth
     * manager, Airflow 2's only one, is no longer the default there and is what holds the admin account. A web
     * session lasts 12 hours, as Amazon MWAA's REST API guide says, unless an option sets it. A user's roles are read
     * at each request, not kept for 30 seconds, so a sign-in with other roles takes effect at once. The older
     * Flask-AppBuilder API of Airflow 3.0, which takes no API token, takes the admin's password instead.
     */
    static List<String> webserverEnv(String airflowVersion, Map<String, String> options, boolean identityCenter) {
        if (!isAirflow3(airflowVersion)) {
            return List.of("AIRFLOW__WEBSERVER__SECRET_KEY=" + generateSecret(32));
        }
        List<String> env = new ArrayList<>(List.of(
                "AIRFLOW__API__SECRET_KEY=" + generateSecret(32),
                "AIRFLOW__API_AUTH__JWT_SECRET=" + generateSecret(64),
                "AIRFLOW__CORE__AUTH_MANAGER=" + (identityCenter ? TEAM_AUTH_MANAGER : FAB_AUTH_MANAGER),
                "AIRFLOW__CORE__EXECUTION_API_SERVER_URL=http://localhost:" + AIRFLOW_WEBSERVER_PORT + "/execution/"));
        if (options == null || !options.containsKey("api_auth.jwt_expiration_time")) {
            env.add("AIRFLOW__API_AUTH__JWT_EXPIRATION_TIME=" + WEB_SESSION_SECONDS);
        }
        if (options == null || !options.containsKey("fab.cache_ttl")) {
            env.add("AIRFLOW__FAB__CACHE_TTL=0");
        }
        if (options == null || !options.containsKey("fab.auth_backends")) {
            env.add(FAB_AUTH_BACKENDS_ENV + "=" + FAB_AUTH_BACKENDS + "session," + FAB_AUTH_BACKENDS + "basic_auth");
        }
        return env;
    }

    /**
     * Airflow's multi-team mode, with the shared DAG folder as the bundle Airflow has without teams and one more for
     * each team's; nothing without teams.
     */
    static List<String> teamsEnv(Set<String> teams) {
        if (teams.isEmpty()) {
            return List.of();
        }
        ArrayNode bundles = JSON.createArrayNode();
        bundles.addObject().put("name", "dags-folder").put("classpath", LOCAL_DAG_BUNDLE).putObject("kwargs");
        for (String team : teams) {
            ObjectNode bundle = bundles.addObject().put("name", "team-" + team).put("classpath", LOCAL_DAG_BUNDLE)
                    .put("team_name", team);
            bundle.putObject("kwargs").put("path", folderOf(team));
        }
        return List.of(MULTI_TEAM + "=True", DAG_BUNDLES + "=" + bundles);
    }

    private static byte[] teamAuthManager() {
        try (InputStream in = MwaaEnvironmentManager.class.getResourceAsStream(TEAM_AUTH_MANAGER_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("Missing resource " + TEAM_AUTH_MANAGER_RESOURCE);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + TEAM_AUTH_MANAGER_RESOURCE, e);
        }
    }

    public static boolean isAirflow3(String airflowVersion) {
        return isAtLeast(airflowVersion, 3, 0);
    }

    public static boolean isAtLeast(String airflowVersion, int major, int minor) {
        String[] parts = airflowVersion.split("\\.", 3);
        int actualMajor = Integer.parseInt(parts[0]);
        int actualMinor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
        return actualMajor > major || (actualMajor == major && actualMinor >= minor);
    }

    /**
     * Translates {@code AirflowConfigurationOptions} ({@code "section.key"} to value, e.g.
     * {@code core.dags_are_paused_at_creation}) into the {@code AIRFLOW__SECTION__KEY} environment
     * variables real Amazon MWAA sets for the same option, matching Airflow's own {@code conf.get}
     * section/key model. An entry without a non-empty section and key on both sides of the dot is
     * malformed per AWS's own format and is skipped rather than guessed at. An entry that would
     * collide with one of {@link #protectedEnvVars} is skipped too and logged: those are Floci's
     * own required LocalExecutor/DB/security wiring, not something a configuration option request
     * gets to override.
     */
    static List<String> airflowConfigurationOptionsEnv(Map<String, String> options, String airflowVersion) {
        if (options == null || options.isEmpty()) {
            return List.of();
        }
        List<String> protectedVars = protectedEnvVars(airflowVersion);
        List<String> env = new ArrayList<>();
        for (Map.Entry<String, String> entry : options.entrySet()) {
            String dotted = entry.getKey();
            int dot = dotted.indexOf('.');
            if (dot <= 0 || dot == dotted.length() - 1) {
                LOG.warnv("Ignoring malformed AirflowConfigurationOptions key ''{0}'', expected "
                        + "the AWS \"section.key\" format", dotted);
                continue;
            }
            if (dotted.startsWith("metrics.")) {
                // Airflow always sends every metric: the options choose the ones that reach CloudWatch.
                continue;
            }
            String key = "AIRFLOW__" + dotted.substring(0, dot).toUpperCase(Locale.ROOT)
                    + "__" + dotted.substring(dot + 1).toUpperCase(Locale.ROOT);
            if (protectedVars.contains(key)) {
                LOG.warnv("Ignoring AirflowConfigurationOptions entry ''{0}'': it maps to {1}, "
                        + "which Floci itself manages for this environment", dotted, key);
                continue;
            }
            env.add(key + "=" + entry.getValue());
        }
        return env;
    }

    /**
     * Environment variables a startup script must not be able to permanently override — mirrors
     * real MWAA's documented "reserved environment variables" (which AWS silently restores after a
     * startup script runs), scoped to the subset Floci itself configures and depends on: the
     * LocalExecutor/DB/security wiring generated in {@link #startAirflowContainer}, plus the
     * AWS-SDK-redirection vars from {@link LaunchedContainerAwsEnv} that this environment's own
     * AWS-facing DAG code relies on to reach Floci instead of real AWS. Unlike AWS's full ~30-entry
     * list, this omits the Celery vars Floci never sets: LocalExecutor has no broker, so
     * there is nothing of Floci's there to protect.
     */
    private static final List<String> PROTECTED_ENV_VARS = List.of(
            "AIRFLOW__CORE__EXECUTOR",
            "AIRFLOW__DATABASE__SQL_ALCHEMY_CONN",
            "AIRFLOW__CORE__SQL_ALCHEMY_CONN",
            "AIRFLOW__CORE__FERNET_KEY",
            "AIRFLOW__CORE__LOAD_EXAMPLES",
            "AIRFLOW_HOME",
            "AWS_DEFAULT_REGION",
            "AWS_REGION",
            "AWS_ACCESS_KEY_ID",
            "AWS_SECRET_ACCESS_KEY",
            "AWS_SESSION_TOKEN",
            "AWS_ENDPOINT_URL",
            "FLOCI_HOSTNAME",
            "FLOCI_ENDPOINT");

    /**
     * {@link #PROTECTED_ENV_VARS} and the ones {@link #webserverEnv} sets for the version. Only those the container
     * has: restoring one it does not have would set it to an empty value, which Airflow reads as the setting.
     */
    static List<String> protectedEnvVars(String airflowVersion) {
        List<String> names = new ArrayList<>(PROTECTED_ENV_VARS);
        MwaaStatsdCollector.AIRFLOW_ENV.keySet().stream().sorted().forEach(names::add);
        if (isAirflow3(airflowVersion)) {
            names.addAll(List.of("AIRFLOW__API__SECRET_KEY", "AIRFLOW__API_AUTH__JWT_SECRET",
                    "AIRFLOW__CORE__AUTH_MANAGER", "AIRFLOW__CORE__EXECUTION_API_SERVER_URL"));
        } else {
            names.add("AIRFLOW__WEBSERVER__SECRET_KEY");
        }
        return names;
    }

    /**
     * Overridden ENTRYPOINT script: run the optional startup script (if {@code /startup.sh} was
     * injected before the container started), migrate the metadata database, idempotently
     * bootstrap the admin user from the stock {@code _AIRFLOW_WWW_USER_*} env var names,
     * background the scheduler, then {@code exec} the webserver so it becomes PID 1. On Airflow 3
     * the API server takes the webserver's place, and the DAG processor, a process of its own there,
     * is backgrounded too.
     *
     * <p>The startup script is {@code .}-sourced (not run as a subshell) so any environment
     * variables it exports — its documented purpose on real MWAA, mirroring
     * {@code StartupScriptS3Path} — are visible to the migrate/scheduler/webserver steps that
     * follow in the same shell. {@code || exit 1} converts a failing sourced script (one that
     * doesn't itself call {@code exit}) into a hard stop of this whole entrypoint, so — matching
     * real MWAA gating environment creation on startup-script failure — a broken startup script
     * prevents Airflow from ever starting rather than being silently ignored.
     *
     * <p>{@link #protectedEnvVars} are snapshotted to {@code _FLOCI_ORIG_*} names before the
     * script runs and re-exported from those snapshots immediately after, so a script that
     * overwrites e.g. {@code AIRFLOW__CORE__FERNET_KEY} or {@code AWS_ENDPOINT_URL} — accidentally
     * or otherwise — can't actually corrupt the environment Floci just set up, matching real MWAA
     * restoring reserved variables to their managed values.
     *
     * <p>When the environment has its role's session ({@code servesRole}), the container serves it to its own
     * processes first of all, since the startup script may call AWS.
     *
     * <p>The migrate + user-create steps are joined with {@code &&} (each blocks until the
     * previous succeeds) and only "airflow scheduler" is backgrounded with {@code &} — backgrounding
     * the whole chain (as in {@code "migrate && scheduler & exec webserver"}) would let the webserver
     * start racing the migration instead of after it, since {@code &} has lower precedence than
     * {@code &&} and would apply to the entire left-hand chain.
     *
     * <p>The admin's password is joined to its option with {@code =}: Airflow would read one that starts with
     * {@code -}, as a generated one can, as an option of its own and create no user.
     */
    static String airflowBootstrapScript(String airflowVersion, boolean triggererEnabled, boolean servesRole,
                                         Set<String> teams) {
        List<String> protectedVars = new ArrayList<>(protectedEnvVars(airflowVersion));
        if (!teams.isEmpty()) {
            protectedVars.addAll(List.of(MULTI_TEAM, DAG_BUNDLES));
        }
        if (servesRole) {
            // No keys to restore: ones the startup script exports are its own to use, as on AWS.
            protectedVars.removeAll(KEY_VARS);
            protectedVars.add(ContainerCredentialsEndpoint.FULL_URI);
        }
        boolean airflow3 = isAirflow3(airflowVersion);
        String snapshot = protectedVars.stream()
                .map(v -> "_FLOCI_ORIG_" + v + "=\"$" + v + "\"")
                .collect(Collectors.joining("\n", "", "\n"));
        String restore = protectedVars.stream()
                .map(v -> "export " + v + "=\"$_FLOCI_ORIG_" + v + "\"")
                .collect(Collectors.joining("\n", "", "\n"));

        // Same order as real MWAA: the startup script, then requirements.txt, then Airflow. The plugins are
        // there before both, since either may use them, such as requirements.txt installing their wheels. The
        // exported environment is saved for the DAG-sync reinstall. A failing install is logged and
        // Airflow still starts; the first DAG-sync pass reads its exit code and installs again.
        // The triggerer, the scheduler and the DAG processor are restarted if they exit, since nothing else
        // would bring them back.
        // One stream, so that each line keeps its place after the mark of the step it is from.
        return "exec 2>&1\n"
                + (servesRole ? serveRoleSessionCommand() : "")
                + MwaaStatsdCollector.serveCommand()
                + "if [ -f " + PLUGINS_PATH + " ]; then " + unpackPluginsCommand(PLUGINS_PATH, PLUGINS_FOLDER)
                + " || exit 1; fi\n"
                + snapshot
                + MwaaLogOutput.step(MwaaLogOutput.STARTUP_SCRIPT)
                + "if [ -f /startup.sh ]; then . /startup.sh || exit 1; fi\n"
                + MwaaLogOutput.step(MwaaLogOutput.REQUIREMENTS)
                + restore
                + "(umask 077; export -p > " + STARTUP_ENV_PATH + ")\n"
                + "if [ -f " + REQUIREMENTS_PATH + " ]; then sh " + INSTALL_SCRIPT_PATH
                + " || echo 'pip install -r requirements.txt failed' >&2; fi\n"
                + MwaaLogOutput.step(MwaaLogOutput.BOOTSTRAP)
                // Airflow takes no team it has no record of, nor a DAG folder that is not there.
                + (teams.isEmpty() ? "" : "mkdir -p " + teams.stream().map(MwaaEnvironmentManager::folderOf)
                        .collect(Collectors.joining(" ")) + "\n")
                + "airflow db migrate && "
                + (teams.isEmpty() ? "" : "airflow teams sync && ")
                + "(airflow users create --username \"$_AIRFLOW_WWW_USER_USERNAME\" "
                + "--password=\"$_AIRFLOW_WWW_USER_PASSWORD\" --firstname Admin --lastname User "
                + "--role Admin --email admin@example.com || true); "
                + MwaaLogOutput.readFilesInBackground(LOGS_MOUNT)
                + (triggererEnabled ? restartedInBackground("triggerer", MwaaLogOutput.TRIGGERER_MARK) : "")
                + (airflow3 ? restartedInBackground("dag-processor", MwaaLogOutput.DAG_PROCESSOR_MARK) : "")
                + restartedInBackground("scheduler", MwaaLogOutput.SCHEDULER_MARK)
                + MwaaLogOutput.step(MwaaLogOutput.WEB_SERVER)
                + "exec airflow " + (airflow3 ? "api-server" : "webserver");
    }

    private static String restartedInBackground(String component, String mark) {
        return MwaaLogOutput.markedInBackground(component, mark, "(while true; do airflow " + component
                + "; echo 'airflow " + component + " exited; restarting it'; sleep 5; done)");
    }

    /**
     * Unpacks plugins.zip with Python, since the image has no {@code unzip}, and gives each file the permissions the
     * archive holds for it, which Python leaves out: a plugin may bring programs to run. A file already there, from
     * the container's start before, is replaced, as it may be read-only.
     */
    static String unpackPluginsCommand(String zip, String folder) {
        return """
                python3 -c '
                import os, sys, zipfile
                with zipfile.ZipFile(sys.argv[1]) as plugins:
                    for entry in plugins.infolist():
                        # The path extract() writes to.
                        parts = [part for part in entry.filename.split("/") if part not in ("", ".", "..")]
                        path = os.path.join(sys.argv[2], *parts)
                        if os.path.isfile(path):
                            os.remove(path)
                        plugins.extract(entry, sys.argv[2])
                        mode = entry.external_attr >> 16 & 0o777
                        if mode and not entry.is_dir():
                            os.chmod(path, mode)
                ' %s %s""".formatted(zip, folder);
    }

    /**
     * The exit code {@link #requirementsInstallScript} recorded for the container's last install, or
     * {@code null} when there is none to read.
     */
    public Integer lastRequirementsInstallExitCode(Environment environment) {
        String containerId = environment.getAirflowContainerId();
        if (containerId == null) {
            return null;
        }
        try {
            ContainerExec.Result result = execInContainer(containerId, new String[]{"cat", INSTALL_EXIT_CODE_PATH});
            return result.exitCode() == 0 ? Integer.valueOf(result.stdout().trim()) : null;
        } catch (Exception e) {
            LOG.warnv("Could not read the requirements.txt install result for environment {0}: {1}",
                    environment.getName(), e.getMessage());
            return null;
        }
    }

    private boolean copyRequirementsIntoContainer(String containerId, String airflowVersion,
                                                  byte[] requirementsContent) {
        return copyFileIntoContainer(containerId, REQUIREMENTS_DIR, REQUIREMENTS_FILE, requirementsContent)
                && copyFileIntoContainer(containerId, REQUIREMENTS_DIR, INSTALL_SCRIPT_FILE,
                        requirementsInstallScript(airflowVersion).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Installs requirements.txt for both the bootstrap and the DAG-sync reinstall: with the
     * variables the startup script exported (saved by the bootstrap, since a {@code docker exec}
     * does not inherit them), under a time limit, and with pip's exit code recorded for
     * {@link #lastRequirementsInstallExitCode}. Runs pip as {@code python -m pip}: the image's
     * {@code PATH} starts with {@code /root/bin}, which the {@code airflow} user cannot read, so a
     * bare {@code pip} exec fails with "Permission denied".
     *
     * <p>A file with no constraint, {@code -c} or {@code --constraint}, of its own or in a file it includes with
     * {@code -r}, is installed under the published ones of its Airflow version, from the image when it holds them: "If you don't provide a constraint,
     * Amazon MWAA will specify one for you" (user guide, from 2.7.2 on, so for every version Amazon MWAA offers).
     */
    static String requirementsInstallScript(String airflowVersion) {
        String published = PUBLISHED_CONSTRAINTS_URL.formatted(airflowVersion,
                pythonTagFor(airflowVersion).substring("python".length()));
        return "if [ -f " + STARTUP_ENV_PATH + " ]; then . " + STARTUP_ENV_PATH + "; fi\n"
                + "set --\n"
                + "if ! " + NAMES_A_CONSTRAINT + REQUIREMENTS_PATH + "; then\n"
                + "  if [ -f " + IMAGE_CONSTRAINTS_PATH + " ]; then set -- --constraint " + IMAGE_CONSTRAINTS_PATH
                + "; else set -- --constraint " + published + "; fi\n"
                + "fi\n"
                + "timeout " + REQUIREMENTS_INSTALL_TIMEOUT_SECONDS + " python -m pip install --no-cache-dir \"$@\" -r "
                + REQUIREMENTS_PATH + "\n"
                + "code=$?\n"
                + "echo \"$code\" > " + INSTALL_EXIT_CODE_PATH + "\n"
                + "exit \"$code\"\n";
    }

    /**
     * Probes over TCP loopback on purpose. The official image runs first-boot init against a
     * temporary server that listens only on the Unix socket, so a socket probe can pass before
     * the final server accepts the Airflow container's TCP connections.
     */
    private void waitForPostgresReady(String containerId) {
        Exception last = null;
        for (int attempt = 1; attempt <= 60; attempt++) {
            try {
                ContainerExec.Result result = execInContainer(containerId,
                        new String[]{"pg_isready", "-h", "127.0.0.1", "-U", "airflow"});
                if (result.exitCode() == 0) {
                    return;
                }
            } catch (Exception e) {
                last = e;
            }
            try {
                TimeUnit.SECONDS.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for MWAA Postgres readiness", e);
            }
        }
        throw new IllegalStateException("Timed out waiting for MWAA Postgres container " + containerId
                + " to become ready" + (last != null ? ": " + last.getMessage() : ""));
    }

    private String resolveContainerIp(String containerId, String preferredNetwork) {
        InspectContainerResponse inspect = lifecycleManager.getDockerClient().inspectContainerCmd(containerId).exec();
        Map<String, ContainerNetwork> networks = inspect.getNetworkSettings().getNetworks();
        if (networks != null) {
            if (preferredNetwork != null && networks.containsKey(preferredNetwork)) {
                String ip = networks.get(preferredNetwork).getIpAddress();
                if (ip != null && !ip.isBlank()) {
                    return ip;
                }
            }
            for (ContainerNetwork net : networks.values()) {
                if (net.getIpAddress() != null && !net.getIpAddress().isBlank()) {
                    return net.getIpAddress();
                }
            }
        }
        return inspect.getNetworkSettings().getIpAddress();
    }

    private static void requireInjected(boolean copied, String file, String containerId, Environment environment) {
        if (!copied) {
            throw new IllegalStateException("Could not inject the configured " + file + " into MWAA container "
                    + containerId + " for environment " + environment.getName());
        }
    }

    /**
     * @return {@code true} on success, {@code false} on failure (logged as a warning either way).
     *         Callers for whom a missing file is tolerable (DAG sync, the sudoers grant) can ignore
     *         the result; callers for whom it isn't (the configured startup script) must check it.
     */
    private boolean copyFileIntoContainer(String containerId, String remoteDir, String relativePath, byte[] content) {
        if (containerId == null) {
            return false;
        }
        try {
            RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), containerId, remoteDir,
                    relativePath, content, 0644);
            return true;
        } catch (Exception e) {
            LOG.warnv("Could not copy {0} into MWAA container {1}: {2}", relativePath, containerId, e.getMessage());
            return false;
        }
    }

    ContainerExec.Result execInContainer(String containerId, String[] cmd) throws Exception {
        return execInContainer(containerId, cmd, 30);
    }

    private ContainerExec.Result execInContainer(String containerId, String[] cmd, int timeoutSeconds)
            throws Exception {
        return ContainerExec.run(lifecycleManager.getDockerClient(), containerId, cmd, timeoutSeconds)
                .throwIfTimedOut(containerId);
    }

    private static String generateSecret(int bytes) {
        byte[] buf = new byte[bytes];
        new SecureRandom().nextBytes(buf);
        return Base64Url.encode(buf);
    }

    /** A Fernet key must be 32 url-safe base64-encoded bytes (Airflow's {@code AIRFLOW__CORE__FERNET_KEY}). */
    private static String generateFernetKey() {
        byte[] buf = new byte[32];
        new SecureRandom().nextBytes(buf);
        return Base64.getUrlEncoder().encodeToString(buf);
    }

}
