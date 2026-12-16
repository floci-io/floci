package io.floci.aws.services.rds.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.command.LogContainerCmd;
import com.github.dockerjava.api.command.PauseContainerCmd;
import com.github.dockerjava.api.command.UnpauseContainerCmd;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.DockerHostResolver;
import io.floci.aws.core.common.docker.ExecInput;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.testing.ParallelLocks;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.Mockito;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class RdsContainerManagerTest {

    @TempDir
    Path tempDir;

    @Test
    void quotePostgresIdentifierDoublesEmbeddedQuotes() {
        assertEquals("\"appdb\"", RdsContainerManager.quotePostgresIdentifier("appdb"));
        assertEquals("\"app\"\"db\"", RdsContainerManager.quotePostgresIdentifier("app\"db"));
    }

    @Test
    void mysql84UsesSupportedNativePasswordOptions() {
        assertEquals(
                List.of(
                        "--mysql-native-password=ON",
                        "--authentication-policy=mysql_native_password"),
                RdsContainerManager.buildContainerCmd(DatabaseEngine.MYSQL, "mysql:8.4"));
        assertEquals(
                List.of(
                        "--mysql-native-password=ON",
                        "--authentication-policy=mysql_native_password"),
                RdsContainerManager.buildContainerCmd(
                        DatabaseEngine.MYSQL,
                        "registry.example.com:5000/mysql:8.4.3-oracle@sha256:abcdef"));
    }

    @Test
    void olderMysqlKeepsLegacyNativePasswordOption() {
        assertEquals(
                List.of("--default-authentication-plugin=mysql_native_password"),
                RdsContainerManager.buildContainerCmd(DatabaseEngine.MYSQL, "mysql:8.0.36"));
        assertTrue(RdsContainerManager.buildContainerCmd(
                DatabaseEngine.POSTGRES, "postgres:18").isEmpty());
        assertTrue(RdsContainerManager.buildContainerCmd(
                DatabaseEngine.MARIADB, "mariadb:11").isEmpty());
        assertTrue(RdsContainerManager.buildContainerCmd(
                DatabaseEngine.SQLSERVER, "mcr.microsoft.com/mssql/server:2022-CU27-GDR2-ubuntu-22.04").isEmpty());
    }

    @Test
    void parameterGroupOverridesBecomeLooseServerOptionsAheadOfTheAuthenticationOptions() {
        Map<String, String> overrides = new LinkedHashMap<>();
        overrides.put("slow_query_log", "1");
        overrides.put("max_connections", "500");
        overrides.put("aurora_binlog_replication_max_yield_seconds", "0");
        overrides.put("innodb_buffer_pool_size", "{DBInstanceClassMemory*3/4}");
        overrides.put("port", "3307");
        overrides.put("bind-address", "127.0.0.1");
        overrides.put("default_authentication_plugin", "caching_sha2_password");
        overrides.put("max_connections --skip-grant-tables", "1");

        assertEquals(
                List.of(
                        "--loose-aurora_binlog_replication_max_yield_seconds=0",
                        "--loose-default_authentication_plugin=caching_sha2_password",
                        "--loose-max_connections=500",
                        "--loose-slow_query_log=1",
                        "--default-authentication-plugin=mysql_native_password"),
                RdsContainerManager.buildContainerCmd(DatabaseEngine.MYSQL, "mysql:8.0.36", overrides));
        assertEquals(
                List.of(
                        "--loose-max_connections=500",
                        "--mysql-native-password=ON",
                        "--authentication-policy=mysql_native_password"),
                RdsContainerManager.buildContainerCmd(
                        DatabaseEngine.MYSQL, "mysql:8.4", Map.of("max_connections", "500")));
        assertEquals(List.of("--loose-max_connections=500"),
                RdsContainerManager.buildContainerCmd(
                        DatabaseEngine.MARIADB, "mariadb:11", Map.of("max_connections", "500")));
    }

    @Test
    void parameterGroupCannotTurnOnSettingsThatLockTheProxyOut() {
        Map<String, String> overrides = new LinkedHashMap<>();
        overrides.put("require_secure_transport", "ON");
        overrides.put("require-secure-transport", "1");
        overrides.put("skip_grant_tables", "ON");
        overrides.put("skip-grant-tables", "1");
        overrides.put("max_connections", "500");

        assertEquals(List.of("--loose-max_connections=500"),
                RdsContainerManager.engineParameterOptions(DatabaseEngine.MYSQL, overrides));
        assertEquals(List.of("--loose-max_connections=500"),
                RdsContainerManager.engineParameterOptions(DatabaseEngine.MARIADB, overrides));
    }

    @Test
    void timeZoneAndAuroraBinlogOffTakeTheServerOptionsThatSetThem() {
        Map<String, String> overrides = new LinkedHashMap<>();
        overrides.put("time_zone", "UTC");
        overrides.put("binlog_format", "OFF");

        assertEquals(List.of("--skip-log-bin", "--loose-default-time-zone=UTC"),
                RdsContainerManager.engineParameterOptions(DatabaseEngine.MYSQL, overrides));
        assertEquals(List.of("--loose-binlog_format=ROW"),
                RdsContainerManager.engineParameterOptions(DatabaseEngine.MYSQL, Map.of("binlog_format", "ROW")));
    }

    @Test
    void postgresLogicalReplicationParameterStartsTheServerWithLogicalWal() {
        Map<String, String> overrides = new LinkedHashMap<>();
        overrides.put("rds.logical_replication", "1");
        overrides.put("max_connections", "500");

        assertEquals(List.of("-c", "wal_level=logical"),
                RdsContainerManager.buildContainerCmd(DatabaseEngine.POSTGRES, "postgres:16-alpine", overrides));
        assertTrue(RdsContainerManager.engineParameterOptions(
                DatabaseEngine.POSTGRES, Map.of("rds.logical_replication", "0")).isEmpty());
    }

    @Test
    void parameterGroupOverridesAreNotPassedToOtherEngines() {
        assertTrue(RdsContainerManager.buildContainerCmd(
                DatabaseEngine.POSTGRES, "postgres:18", Map.of("max_connections", "500")).isEmpty());
        assertTrue(RdsContainerManager.buildContainerCmd(
                DatabaseEngine.SQLSERVER, "mcr.microsoft.com/mssql/server:2022-CU27-GDR2-ubuntu-22.04",
                Map.of("max_connections", "500")).isEmpty());
    }

    @Test
    void mysqlContainerIsCreatedWithItsParameterGroupOverrides() {
        EmulatorConfig config = config(tempDir.resolve("mysql-params-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "mysql-container", Map.of(3306,
                new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        DockerClient dockerClient = databaseDockerClient("mysql-container");
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(false);
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, detector, config,
                new RegionResolver("us-east-1", "000000000000"), mock(ServiceConfigAccess.class));

        manager.start("db1", "db1", "db1", "floci-rds-db1", DatabaseEngine.MYSQL, "mysql:8.0.36",
                "root", "password", "db", Map.of("max_connections", "500"));

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertEquals(
                List.of("--loose-max_connections=500", "--default-authentication-plugin=mysql_native_password"),
                spec.getValue().cmd());
    }

    @Test
    void aServerThatStopsOnItsParameterGroupLeavesNoContainerAndIsReportedUntilItStarts() {
        EmulatorConfig config = config(tempDir.resolve("mysql-refused-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo("refused-container", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))),
                new ContainerLifecycleManager.ContainerInfo("accepted-container", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        DockerClient dockerClient = databaseDockerClient("accepted-container");
        stubStoppedServer(dockerClient, "refused-container",
                "2026-10-23T10:00:00Z [ERROR] [MY-000077] [Server] mysqld: Error while setting value "
                        + "'NOT_A_MODE' to 'sql_mode'.\n2026-10-23T10:00:01Z [ERROR] [MY-010119] [Server] Aborting\n");
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(false);
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, detector, config,
                new RegionResolver("us-east-1", "000000000000"), mock(ServiceConfigAccess.class));
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";

        assertNull(manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1", DatabaseEngine.MYSQL,
                "mysql:8.0.36", "root", "password", "db", Map.of("sql_mode", "NOT_A_MODE")));

        assertTrue(manager.refusedParameterGroup(runtimeId));
        assertNull(manager.getActiveHandle(runtimeId));
        verify(lifecycleManager).stopAndRemoveStrict(eq("refused-container"), any());

        RdsContainerHandle accepted = manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0.36", "root", "password", "db",
                Map.of("sql_mode", "STRICT_TRANS_TABLES"));

        assertEquals("accepted-container", accepted.getContainerId());
        assertFalse(manager.refusedParameterGroup(runtimeId));
    }

    @Test
    void sqlServerUsesPersistentDataDirectory() {
        assertEquals("/var/opt/mssql",
                RdsContainerManager.engineDefaultDataPath(DatabaseEngine.SQLSERVER,
                        "mcr.microsoft.com/mssql/server:2022-CU27-GDR2-ubuntu-22.04"));
    }

    @Test
    void sqlServerContainerUsesOfficialImageEnvironmentAndPort() {
        EmulatorConfig config = config(tempDir.resolve("sqlserver-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "sqlserver-container", Map.of(1433,
                new ContainerLifecycleManager.EndpointInfo("db1", 1433))));
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(false);
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");

        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, detector, config,
                new RegionResolver("us-east-1", "000000000000"), mock(ServiceConfigAccess.class));

        manager.start("db1", "vol1", DatabaseEngine.SQLSERVER,
                "mcr.microsoft.com/mssql/server:2022-CU27-GDR2-ubuntu-22.04", "sa", "Password123!", null);

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertEquals("mcr.microsoft.com/mssql/server:2022-CU27-GDR2-ubuntu-22.04", spec.getValue().image());
        assertTrue(spec.getValue().env().contains("ACCEPT_EULA=Y"));
        assertTrue(spec.getValue().env().contains("MSSQL_SA_PASSWORD=Password123!"));
        assertEquals(1433, spec.getValue().portBindings().keySet().iterator().next());
        assertEquals("/var/opt/mssql", spec.getValue().binds().getFirst().getVolume().getPath());
    }

    @Test
    void sqlServerMasterLoginDoesNotCreateDatabaseOrGrantSysadmin() {
        String sql = RdsContainerManager.sqlServerMasterLoginSql("admin", "Password123!");

        assertTrue(sql.contains("CREATE LOGIN [admin]"));
        assertFalse(sql.contains("CREATE DATABASE"));
        assertFalse(sql.contains("sysadmin"));
    }

    @Test
    void defersToServerAuthenticationForMysql9AndUnversionedImages() {
        assertTrue(RdsContainerManager.buildContainerCmd(
                DatabaseEngine.MYSQL, "mysql:9.0").isEmpty());
        assertTrue(RdsContainerManager.buildContainerCmd(
                DatabaseEngine.MYSQL, "mysql:latest").isEmpty());
        assertTrue(RdsContainerManager.buildContainerCmd(
                DatabaseEngine.MYSQL, "mysql@sha256:abcdef").isEmpty());
    }

    @Test
    void postgresInitSqlCreatesRdsIamRoleWhenMissing() {
        String sql = RdsContainerManager.postgresIamRoleInitSql();

        assertTrue(sql.contains("pg_roles"));
        assertTrue(sql.contains("rolname = 'rds_iam'"));
        assertTrue(sql.contains("CREATE ROLE rds_iam"));
    }

    @Test
    void postgresInitSqlCreatesRdsReplicationRoleWhenMissing() {
        String sql = RdsContainerManager.postgresIamRoleInitSql();

        assertTrue(sql.contains("rolname = 'rds_replication'"));
        assertTrue(sql.contains("CREATE ROLE rds_replication"));
    }

    @Test
    void postgresIsInitializedAsRdsadminWithTheMasterCreatedByTheInitScript() {
        List<String> env = RdsContainerManager.buildEnvVars(DatabaseEngine.POSTGRES, "admin", "Secret1!", "appdb");

        assertTrue(env.contains("POSTGRES_USER=rdsadmin"));
        assertTrue(env.contains("POSTGRES_DB=appdb"));
        assertFalse(env.contains("POSTGRES_PASSWORD=Secret1!"), "rdsadmin must not get the master user's password");
        assertTrue(env.stream().anyMatch(variable -> variable.matches("POSTGRES_PASSWORD=[0-9a-f]{48}")));
    }

    @Test
    void postgresMasterNamedRdsadminStaysTheBootstrapSuperuser() {
        assertFalse(RdsContainerManager.bootstrapsAsAdminRole("rdsadmin"));
        assertTrue(RdsContainerManager.bootstrapsAsAdminRole("admin"));
        assertTrue(RdsContainerManager.bootstrapsAsAdminRole(null));
        assertEquals(List.of("POSTGRES_USER=rdsadmin", "POSTGRES_PASSWORD=Secret1!", "POSTGRES_DB=rdsadmin",
                        "POSTGRES_HOST_AUTH_METHOD=md5"),
                RdsContainerManager.buildEnvVars(DatabaseEngine.POSTGRES, "rdsadmin", "Secret1!", null));
    }

    @Test
    void postgresMasterInitSqlCreatesTheMasterAsAnOrdinaryRoleThatOwnsItsDatabases() {
        String sql = RdsContainerManager.postgresMasterInitSql("ad\"min", "it's", "appdb");

        assertTrue(sql.startsWith("CREATE ROLE \"ad\"\"min\" WITH LOGIN PASSWORD E'it''s';\n"));
        assertTrue(sql.contains("ALTER ROLE \"ad\"\"min\" WITH LOGIN NOSUPERUSER INHERIT CREATEDB CREATEROLE"
                + " NOREPLICATION NOBYPASSRLS VALID UNTIL 'infinity';"));
        assertTrue(sql.contains("GRANT rds_superuser TO \"ad\"\"min\" WITH ADMIN OPTION;"));
        assertTrue(sql.contains("ALTER DATABASE postgres OWNER TO \"ad\"\"min\";"));
        assertTrue(sql.contains("ALTER DATABASE template1 OWNER TO \"ad\"\"min\";"));
        assertTrue(sql.endsWith("ALTER DATABASE \"appdb\" OWNER TO \"ad\"\"min\";\n"));
        assertFalse(RdsContainerManager.postgresMasterInitSql("admin", "pw", "postgres")
                .contains("ALTER DATABASE \"postgres\""));
        assertTrue(RdsContainerManager.postgresMasterInitSql("admin", "pw", "rdsadmin")
                .endsWith("ALTER DATABASE \"rdsadmin\" OWNER TO \"admin\";\n"),
                "A database requested as rdsadmin must be the master's, which the role setup closes to others");
    }

    @Test
    void postgresRdsRolesSqlGrantsRdsSuperuserWhatRdsGrantsIt() {
        String sql = RdsContainerManager.postgresRdsRolesSql("admin");

        assertTrue(sql.contains("ARRAY['rds_superuser', 'rds_password', 'rds_replication', 'rds_iam']"));
        assertTrue(sql.contains("'pg_monitor', 'pg_read_all_data', 'pg_signal_backend'"));
        assertTrue(sql.contains("GRANT %I TO rds_superuser WITH ADMIN OPTION"));
        assertTrue(sql.contains("GRANT rds_iam TO rds_superuser WITH ADMIN OPTION, INHERIT FALSE, SET FALSE"),
                "The master must be able to grant rds_iam without becoming an IAM-only member of it");
        assertTrue(sql.contains("SELECT 'CREATE DATABASE rdsadmin' WHERE NOT EXISTS"));
        assertTrue(sql.contains("\n\\gexec\n"));
        assertTrue(sql.endsWith("REVOKE ALL ON DATABASE rdsadmin FROM PUBLIC;\n"));
    }

    @Test
    void restoreScriptTakesTheKeptDatabasesFromTheRolesItDropsAndEndsWithTheClosingSql() {
        String script = RdsContainerManager.postgresRestoreScript("SELECT 'closing';\n");

        int owners = script.indexOf("ALTER DATABASE template1 OWNER TO CURRENT_USER");
        int drops = script.indexOf("DROP ROLE IF EXISTS");
        int replay = script.indexOf("-f /tmp/dump.sql");
        assertTrue(script.contains("ALTER DATABASE postgres OWNER TO CURRENT_USER"));
        assertTrue(owners >= 0 && owners < drops, "A kept database must not keep a role from being dropped");
        assertTrue(script.indexOf("SELECT 'closing';") > replay);
    }

    @Test
    void restoreScriptInstallsTheDatabaseFunctionsInEachDatabaseTheDumpConnectsToBeforeItsSchema() throws Exception {
        Files.writeString(tempDir.resolve("dump.sql"), """
                CREATE ROLE other;
                \\connect template1
                SELECT 1;
                \\connect -reuse-previous=on "dbname='app db'"
                CREATE VIEW changes AS SELECT 1;
                """);
        writeStubPsql("""
                while [ $# -gt 0 ]; do
                  if [ "$1" = -f ]; then
                    cp "$2" "$CAPTURE/replayed.sql"
                    cp "$CAPTURE/database-functions.sql" "$CAPTURE/installed.sql"
                  fi
                  shift
                done
                """);

        runStubbedScript(RdsContainerManager.postgresRestoreScript());

        String install = "\\i " + tempDir + "/database-functions.sql\n";
        assertEquals("CREATE ROLE other;\n\\connect template1\n" + install + "SELECT 1;\n"
                        + "\\connect -reuse-previous=on \"dbname='app db'\"\n" + install
                        + "CREATE VIEW changes AS SELECT 1;\n",
                Files.readString(tempDir.resolve("replayed.sql")));
        assertEquals(RdsContainerManager.postgresDatabaseFunctionsSql(),
                Files.readString(tempDir.resolve("installed.sql")));
    }

    @Test
    void databaseFunctionsScriptRunsTheSqlAsTheSuperuserInEveryDatabaseItListsWhateverItsName() throws Exception {
        writeStubPsql("""
                while [ $# -gt 0 ]; do
                  case "$1" in
                    -U) user=$2 ;;
                    -o) out=$2 ;;
                    -c) sql=$2 ;;
                  esac
                  shift
                done
                if [ -n "$out" ]; then
                  printf 'postgres\\0odd\\nname \\0template1\\0' > "$out"
                  exit 0
                fi
                printf '%s:%s\\0' "$user" "$PGDATABASE" >> "$CAPTURE/runs"
                printf '%s' "$sql" > "$CAPTURE/sql"
                """);

        runStubbedScript(RdsContainerManager.postgresDatabaseFunctionsScript());

        assertEquals("admin:postgres\0admin:odd\nname \0admin:template1\0",
                Files.readString(tempDir.resolve("runs")));
        assertEquals(RdsContainerManager.postgresDatabaseFunctionsSql().stripTrailing(),
                Files.readString(tempDir.resolve("sql")));
    }

    @Test
    void untrustedExtensionControlsScriptMarksOnlyTheListedControlsTrustedAndIsRepeatable() throws Exception {
        Path extension = Files.createDirectories(tempDir.resolve("share/extension"));
        Files.writeString(extension.resolve("dblink.control"), "comment = 'x'\nrelocatable = true");
        Files.writeString(extension.resolve("dblink--1.1.control"), "trusted = false\nrelocatable = true\n");
        Files.writeString(extension.resolve("dblink--1.2.control"), "relocatable = true\n");
        Files.writeString(extension.resolve("pg_cron.control"), "relocatable = false\n");
        Files.writeString(extension.resolve("pg_stat_statements.control"), "trusted = false\ntrusted = false\n");
        Files.writeString(extension.resolve("file_fdw.control"), "comment = 'y'\n");
        writeStubPsql("printf '160004\\n'\n");
        writeStubPgConfig();

        assertEquals(0, runControlsScript());
        assertEquals(0, runControlsScript());

        assertEquals("comment = 'x'\nrelocatable = true\ntrusted = true\n",
                Files.readString(extension.resolve("dblink.control")));
        assertEquals("trusted = true\nrelocatable = true\n", Files.readString(extension.resolve("dblink--1.1.control")));
        assertEquals("relocatable = true\n", Files.readString(extension.resolve("dblink--1.2.control")));
        assertEquals("relocatable = false\ntrusted = true\n", Files.readString(extension.resolve("pg_cron.control")));
        assertEquals("trusted = true\n", Files.readString(extension.resolve("pg_stat_statements.control")));
        assertEquals("comment = 'y'\n", Files.readString(extension.resolve("file_fdw.control")));
        assertFalse(Files.exists(extension.resolve("vector.control")));
        try (Stream<Path> files = Files.list(extension)) {
            assertEquals(6, files.count());
        }
    }

    @Test
    void untrustedExtensionControlsScriptLeavesAServerBeforeVersion13Alone() throws Exception {
        Path extension = Files.createDirectories(tempDir.resolve("share/extension"));
        Files.writeString(extension.resolve("dblink.control"), "relocatable = true\n");
        writeStubPsql("printf '120015\\n'\n");
        writeStubPgConfig();

        assertEquals(0, runControlsScript());

        assertEquals("relocatable = true\n", Files.readString(extension.resolve("dblink.control")));
    }

    @Test
    void untrustedExtensionControlsScriptFailsWherePgConfigFails() throws Exception {
        Path extension = Files.createDirectories(tempDir.resolve("share/extension"));
        Files.writeString(extension.resolve("dblink.control"), "relocatable = true\n");
        writeStubPsql("printf '160004\\n'\n");
        Files.writeString(tempDir.resolve("pg_config"), "#!/bin/sh\nexit 1\n");
        assertTrue(tempDir.resolve("pg_config").toFile().setExecutable(true));

        assertNotEquals(0, runControlsScript());
        assertEquals("relocatable = true\n", Files.readString(extension.resolve("dblink.control")));
    }

    @Test
    void untrustedExtensionControlsScriptFailsWhereTheExtensionDirectoryIsReadOnly() throws Exception {
        Path extension = Files.createDirectories(tempDir.resolve("share/extension"));
        Files.writeString(extension.resolve("dblink.control"), "relocatable = true\n");
        writeStubPsql("printf '160004\\n'\n");
        writeStubPgConfig();
        assertTrue(extension.toFile().setWritable(false));
        try {
            Assumptions.assumeFalse(Files.isWritable(extension), "the runner ignores directory permissions");
            assertNotEquals(0, runControlsScript());
            assertEquals("relocatable = true\n", Files.readString(extension.resolve("dblink.control")));
        } finally {
            assertTrue(extension.toFile().setWritable(true));
        }
    }

    @Test
    void controlsFailureLeavesThemUntrustedWarnsAndRunsTheScriptOnce() {
        RdsContainerManager manager = Mockito.spy(new RdsContainerManager(
                mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), mock(EmulatorConfig.class),
                new RegionResolver("us-east-1", "000000000000"), mock(ServiceConfigAccess.class)));
        Mockito.doReturn(new ContainerExec.Result(127, "", "sh: pg_config: not found", false))
                .when(manager).execInContainer(eq("container-id"), any(), ArgumentMatchers.anyInt());
        List<String> warnings = new ArrayList<>();
        Logger logger = Logger.getLogger(RdsContainerManager.class.getName());
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    warnings.add(record.getMessage() + " " + Arrays.toString(record.getParameters()));
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        try {
            assertDoesNotThrow(() -> manager.prepareUntrustedExtensionControls("floci-rds-db1", "container-id", "admin"));
        } finally {
            logger.removeHandler(handler);
        }

        verify(manager, times(1)).execInContainer(eq("container-id"), any(), ArgumentMatchers.anyInt());
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("floci-rds-db1") && warnings.getFirst().contains("pg_config: not found"),
                warnings.getFirst());
    }

    @Test
    void controlsExecExceptionDoesNotFailTheStartEither() {
        RdsContainerManager manager = Mockito.spy(new RdsContainerManager(
                mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), mock(EmulatorConfig.class),
                new RegionResolver("us-east-1", "000000000000"), mock(ServiceConfigAccess.class)));
        Mockito.doThrow(new IllegalStateException("exec refused"))
                .when(manager).execInContainer(eq("container-id"), any(), ArgumentMatchers.anyInt());

        assertDoesNotThrow(() -> manager.prepareUntrustedExtensionControls("floci-rds-db1", "container-id", "admin"));

        verify(manager, times(1)).execInContainer(eq("container-id"), any(), ArgumentMatchers.anyInt());
    }

    @Test
    void extensionGuardNamesExactlyTheUntrustedExtensions() {
        String sql = RdsContainerManager.postgresExtensionPrivilegeSql();

        assertTrue(sql.contains("ANY ('{" + String.join(",", RdsContainerManager.UNTRUSTED_EXTENSIONS)
                + "}'::name[])"));
        assertFalse(sql.contains("@UNTRUSTED_EXTENSIONS@"));
    }

    private void writeStubPgConfig() throws IOException {
        Path pgConfig = tempDir.resolve("pg_config");
        Files.writeString(pgConfig, "#!/bin/sh\nprintf '%s\\n' \"" + tempDir + "/share\"\n");
        assertTrue(pgConfig.toFile().setExecutable(true));
    }

    private int runControlsScript() throws Exception {
        ProcessBuilder builder = new ProcessBuilder("sh", "-c",
                RdsContainerManager.postgresUntrustedExtensionControlsScript(), "sh", "admin")
                .redirectErrorStream(true);
        builder.environment().put("PATH", tempDir + ":" + System.getenv("PATH"));
        Process process = builder.start();
        process.getInputStream().readAllBytes();
        return process.waitFor();
    }

    private void writeStubPsql(String body) throws IOException {
        Path psql = tempDir.resolve("psql");
        Files.writeString(psql, "#!/bin/sh\n" + body + "exit 0\n");
        assertTrue(psql.toFile().setExecutable(true));
    }

    /** Runs {@code script} as the superuser admin, its files under the temp directory and psql stubbed. */
    private void runStubbedScript(String script) throws Exception {
        ProcessBuilder builder = new ProcessBuilder("sh", "-c", script.replace("/tmp/", tempDir + "/"), "sh",
                "admin").redirectErrorStream(true);
        builder.environment().put("CAPTURE", tempDir.toString());
        builder.environment().put("PATH", tempDir + ":" + System.getenv("PATH"));
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
    }

    @Test
    void mysqlMasterGrantSqlGrantsGlobalPrivilegesWithGrantOption() {
        String sql = RdsContainerManager.mysqlMasterGrantSql("admin");

        assertTrue(sql.contains("GRANT ALL PRIVILEGES ON *.*"));
        assertTrue(sql.contains("'admin'@'%'"));
        assertTrue(sql.contains("WITH GRANT OPTION"));
    }

    @Test
    void mysqlMasterGrantSqlEscapesQuotesAndBackslashes() {
        // Floci does not enforce AWS's MasterUsername charset, so a quote must not be able to
        // break out of the string literal in SQL executed as root.
        assertEquals("GRANT ALL PRIVILEGES ON *.* TO 'we\\'ird\\\\'@'%' WITH GRANT OPTION;",
                RdsContainerManager.mysqlMasterGrantSql("we'ird\\"));
    }

    @Test
    void passwordRotationCommandRunsAsTheMasterUserWithTheOldPassword() {
        RdsContainerManager.ExecCommand mysql = RdsContainerManager.passwordRotationCommand(
                DatabaseEngine.MYSQL, "admin", "old-pass", "new-pass");
        assertEquals(List.of("mysql", "-uadmin"), client(mysql));
        assertEquals(List.of("MYSQL_PWD=old-pass", ExecInput.environment("SET PASSWORD = 'new-pass';")),
                mysql.env());

        assertEquals(List.of("mariadb", "-uadmin"), client(RdsContainerManager.passwordRotationCommand(
                DatabaseEngine.MARIADB, "admin", "old-pass", "new-pass")));

        // PostgreSQL: local socket connections are trusted, so no old password appears at all.
        RdsContainerManager.ExecCommand postgres = RdsContainerManager.passwordRotationCommand(
                DatabaseEngine.POSTGRES, "admin", "old-pass", "new-pass");
        assertEquals(List.of("psql", "-X", "-q", "-1", "-v", "ON_ERROR_STOP=1", "-U", "admin", "-d", "postgres",
                "-f", "-"), client(postgres));
        assertEquals(List.of(ExecInput.environment("ALTER ROLE \"admin\" WITH PASSWORD E'new-pass';")),
                postgres.env());

        RdsContainerManager.ExecCommand sqlServer = RdsContainerManager.passwordRotationCommand(
                DatabaseEngine.SQLSERVER, "admin", "old-pass", "new-pass");
        assertEquals(List.of("/opt/mssql-tools18/bin/sqlcmd", "-S", "127.0.0.1", "-C", "-U", "admin",
                "-i", "/dev/stdin"), client(sqlServer));
        assertEquals(List.of("SQLCMDPASSWORD=old-pass", ExecInput.environment(
                "ALTER LOGIN [admin] WITH PASSWORD = N'new-pass' OLD_PASSWORD = N'old-pass';\nGO")),
                sqlServer.env());
    }

    @Test
    void aPostgresBackendsPasswordsStayOffEveryExecCommandLine() {
        ExecCreateCmd execs = mock(ExecCreateCmd.class, RETURNS_SELF);
        RdsContainerManager manager = managerOn(recordingDockerClient(execs, "rdsadmin\n"), 5432);

        RdsContainerHandle handle = manager.start("db1", "vol1", DatabaseEngine.POSTGRES, "postgres:16-alpine",
                "admin", "Master-Secret-1", "db");
        manager.restorePostgresSnapshot("container-id", "admin", "-- dump\n");

        String generated = handle.getPostgresSuperuser().password();
        assertEquals("rdsadmin", handle.getPostgresSuperuser().user());
        assertNoCommandLineNames(execs, generated, "Master-Secret-1");
        assertEquals(2, execEnvironments(execs).stream().filter(env -> env.contains(generated)).count(),
                "the start and the restore each set the generated password");
    }

    @Test
    void aSqlServerMastersPasswordStaysOffEveryExecCommandLine() {
        ExecCreateCmd execs = mock(ExecCreateCmd.class, RETURNS_SELF);
        RdsContainerManager manager = managerOn(recordingDockerClient(execs, ""), 1433);

        manager.start("db1", "vol1", DatabaseEngine.SQLSERVER,
                "mcr.microsoft.com/mssql/server:2022-CU27-GDR2-ubuntu-22.04", "admin", "Master-Secret-1", null);

        assertOnlyInTheEnvironment(execs, "Master-Secret-1");
    }

    @Test
    void aRotationsPasswordsStayOffEveryExecCommandLine() {
        for (DatabaseEngine engine : List.of(DatabaseEngine.POSTGRES, DatabaseEngine.MYSQL, DatabaseEngine.MARIADB,
                DatabaseEngine.SQLSERVER)) {
            ExecCreateCmd execs = mock(ExecCreateCmd.class, RETURNS_SELF);
            RdsContainerManager manager = managerOn(recordingDockerClient(execs, ""), 5432);

            manager.rotateMasterPassword("db1", "container-id", engine, "admin", "Old-Secret-1", "New-Secret-2");

            List<String> secrets = engine == DatabaseEngine.POSTGRES
                    ? List.of("New-Secret-2") : List.of("Old-Secret-1", "New-Secret-2");
            assertOnlyInTheEnvironment(execs, secrets.toArray(String[]::new));
        }
    }

    @Test
    void passwordRotationSqlUsesEngineSyntaxAndEscapes() {
        assertEquals("SET PASSWORD = 'a\\'b';",
                RdsContainerManager.mysqlPasswordRotationSql(DatabaseEngine.MYSQL, "a'b"));
        // MariaDB only accepts the PASSWORD() form.
        assertEquals("SET PASSWORD = PASSWORD('a\\'b');",
                RdsContainerManager.mysqlPasswordRotationSql(DatabaseEngine.MARIADB, "a'b"));
        assertEquals("ALTER ROLE \"we\"\"ird\" WITH PASSWORD E'a''b';",
                RdsContainerManager.postgresPasswordRotationSql("we\"ird", "a'b"));
        // An escape string, so a backslash before the quote cannot end it with standard_conforming_strings off.
        assertEquals("ALTER ROLE \"admin\" WITH PASSWORD E'a\\\\'';\\\\! id';",
                RdsContainerManager.postgresPasswordRotationSql("admin", "a\\';\\! id"));
    }

    @Test
    void needsMasterGrantSkipsRootAndPostgres() {
        assertTrue(RdsContainerManager.needsMasterGrant(DatabaseEngine.MYSQL, "admin"));
        assertTrue(RdsContainerManager.needsMasterGrant(DatabaseEngine.MARIADB, "admin"));
        assertFalse(RdsContainerManager.needsMasterGrant(DatabaseEngine.MYSQL, "root"));
        assertFalse(RdsContainerManager.needsMasterGrant(DatabaseEngine.POSTGRES, "admin"));
        assertFalse(RdsContainerManager.needsMasterGrant(DatabaseEngine.MYSQL, null));
    }

    @Test
    void mysqlRootMasterStartDoesNotInstallAnInitScript() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");

        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.start("db1", "vol1", DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        verify(lifecycleManager, never()).getDockerClient();
    }

    @Test
    void aLogReadThatTimesOutFailsAndClosesTheStream() throws Exception {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        DockerClient dockerClient = mock(DockerClient.class);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        LogContainerCmd logCmd = mock(LogContainerCmd.class);
        when(dockerClient.logContainerCmd("slow")).thenReturn(logCmd);
        when(logCmd.withStdOut(true)).thenReturn(logCmd);
        when(logCmd.withStdErr(true)).thenReturn(logCmd);
        when(logCmd.withTimestamps(true)).thenReturn(logCmd);
        when(logCmd.withTail(RdsContainerManager.MAX_LOG_LINES)).thenReturn(logCmd);
        Closeable stream = mock(Closeable.class);
        // Docker starts the stream and sends one frame, then never completes.
        when(logCmd.exec(any())).thenAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            callback.onStart(stream);
            callback.onNext(new Frame(StreamType.STDOUT,
                    "2026-10-15T10:00:00Z partial\n".getBytes(StandardCharsets.UTF_8)));
            return callback;
        });

        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        IllegalStateException timedOut = assertThrows(IllegalStateException.class,
                () -> manager.readLog("slow", Duration.ofMillis(50)));
        assertTrue(timedOut.getMessage().contains("Timed out"), timedOut.getMessage());
        verify(stream).close();
    }

    @Test
    void mysqlNonRootMasterStartInstallsGrantInitScriptBeforeStart() throws Exception {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        DockerClient dockerClient = mock(DockerClient.class);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class);
        when(dockerClient.copyArchiveToContainerCmd(any())).thenReturn(copyCmd);
        when(copyCmd.withRemotePath(any())).thenReturn(copyCmd);
        when(copyCmd.withTarInputStream(any())).thenReturn(copyCmd);
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");

        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.start("db1", "vol1", DatabaseEngine.MYSQL, "mysql:8.0", "admin", "password", "db");

        verify(copyCmd).withRemotePath("/docker-entrypoint-initdb.d");
        ArgumentCaptor<InputStream> tarCaptor = ArgumentCaptor.forClass(InputStream.class);
        verify(copyCmd).withTarInputStream(tarCaptor.capture());
        try (TarArchiveInputStream tar = new TarArchiveInputStream(tarCaptor.getValue())) {
            TarArchiveEntry entry = tar.getNextEntry();
            assertEquals("floci-master-grants.sql", entry.getName());
            assertEquals(RdsContainerManager.mysqlMasterGrantSql("admin"),
                    new String(tar.readAllBytes(), StandardCharsets.UTF_8));
        }
        // The script lands on the created container before it starts, so the entrypoint's
        // one-time init phase is the thing that runs it.
        InOrder order = Mockito.inOrder(dockerClient, lifecycleManager);
        order.verify(dockerClient).copyArchiveToContainerCmd("container-id");
        order.verify(lifecycleManager).startCreated(ArgumentMatchers.eq("container-id"), any());
    }

    @Test
    void postgres18UsesParentDataMount() {
        assertEquals("/var/lib/postgresql",
                RdsContainerManager.engineDefaultDataPath(DatabaseEngine.POSTGRES, "postgres:18.4-alpine"));
        assertEquals("/var/lib/postgresql",
                RdsContainerManager.engineDefaultDataPath(DatabaseEngine.POSTGRES, "registry.example.com/postgres:18-alpine"));
        assertEquals("/var/lib/postgresql",
                RdsContainerManager.engineDefaultDataPath(DatabaseEngine.POSTGRES,
                        "postgres:18.4-alpine@sha256:1234567890abcdef"));
        assertEquals("/var/lib/postgresql",
                RdsContainerManager.engineDefaultDataPath(DatabaseEngine.POSTGRES,
                        "localhost:5000/postgres:18.4-alpine"));
    }

    @Test
    void olderPostgresUsesLegacyDataMount() {
        assertEquals("/var/lib/postgresql/data",
                RdsContainerManager.engineDefaultDataPath(DatabaseEngine.POSTGRES, "postgres:16-alpine"));
        assertEquals("/var/lib/postgresql/data",
                RdsContainerManager.engineDefaultDataPath(DatabaseEngine.POSTGRES, "postgres:17.6"));
        assertEquals("/var/lib/postgresql/data",
                RdsContainerManager.engineDefaultDataPath(DatabaseEngine.POSTGRES, "postgres:latest"));
        assertEquals("/var/lib/postgresql/data",
                RdsContainerManager.engineDefaultDataPath(DatabaseEngine.POSTGRES, "localhost:5000/postgres"));
    }

    @Test
    void containerizedHostPathModeDoesNotCreateHostDataDirectory() {
        Path hostRoot = tempDir.resolve("host-root");
        Path dbPath = hostRoot.resolve("rds").resolve("db1");
        EmulatorConfig config = config(hostRoot);
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");

        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager,
                logStreamer,
                containerDetector,
                config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.start("db1", "vol1", DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        assertFalse(Files.exists(dbPath));
        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        Bind bind = spec.getValue().binds().getFirst();
        assertEquals(dbPath.toString(), bind.getPath());
        assertEquals("/var/lib/mysql", bind.getVolume().getPath());
    }

    @Test
    void legacyForeignAccountRuntimeReusesBareHostPath() {
        Path hostRoot = tempDir.resolve("host-root");
        Path dbPath = hostRoot.resolve("rds").resolve("db1");
        EmulatorConfig config = config(hostRoot);
        when(config.defaultAccountId()).thenReturn("000000000000");
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-id", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, containerDetector, config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        String runtimeId = "arn:aws:rds:us-west-2:222222222222:db:db1";
        manager.start(runtimeId, "db1", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertEquals(dbPath.toString(), spec.getValue().binds().getFirst().getPath());
        assertEquals("floci-aws-rds-db1", spec.getValue().name());
        verify(logStreamer).attachPolledForAccount(
                "222222222222", "container-id", "/aws/rds/instance/db1/error",
                "log-stream", "us-west-2", "rds:" + runtimeId);
    }

    @Test
    void startLabelsContainerWithResourceIdentityFromRuntimeArn() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, containerDetector, config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.start("arn:aws:rds:us-west-2:222222222222:db:db1", "db1", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertEquals(
                Map.of("io.floci", "aws",
                        "io.floci.service", "rds",
                        "io.floci.resource-id", "db1",
                        "io.floci.account", "222222222222",
                        "io.floci.region", "us-west-2"),
                spec.getValue().labels());
    }

    @Test
    void startLabelsContainerWithResourceIdentityFallingBackToDefaultAccountAndRegion() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, containerDetector, config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.start("db1", "vol1", DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertEquals(
                Map.of("io.floci", "aws",
                        "io.floci.service", "rds",
                        "io.floci.resource-id", "db1",
                        "io.floci.account", "000000000000",
                        "io.floci.region", "us-east-1"),
                spec.getValue().labels());
    }

    @Test
    void sameNamedResourcesKeepIndependentActiveContainerEntries() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))),
                new ContainerLifecycleManager.ContainerInfo(
                        "container-b", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3307))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, containerDetector, config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.start("arn:aws:rds:us-east-1:111111111111:db:db1", "db1",
                "db-RESOURCE-A", "floci-rds-volume-a", DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");
        manager.start("arn:aws:rds:us-east-1:222222222222:db:db1", "db1",
                "db-RESOURCE-B", "floci-rds-volume-b", DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");

        manager.stopAll();

        verify(lifecycleManager, times(2)).stopAndRemoveStrict(
                any(), ArgumentMatchers.isNull());
    }

    @Test
    void sameNamedResourcesWithEqualVolumeIdsUseIndependentNamedVolumes() {
        EmulatorConfig config = config(Path.of("data"));
        when(config.defaultAccountId()).thenReturn("000000000000");
        when(config.storage().mode()).thenReturn("memory");
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))),
                new ContainerLifecycleManager.ContainerInfo(
                        "container-b", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3307))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, containerDetector, config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String runtimeA = "arn:aws:rds:us-east-1:111111111111:db:db1";
        String runtimeB = "arn:aws:rds:us-east-1:222222222222:db:db1";
        String volumeA = "floci-rds-111111111111-us-east-1-db_db1-shared-volume";
        String volumeB = "floci-rds-222222222222-us-east-1-db_db1-shared-volume";

        RdsContainerHandle handleA = manager.start(
                runtimeA, "db1", "db-RESOURCE-A", volumeA, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");
        manager.start(runtimeB, "db1", "db-RESOURCE-B", volumeB, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");

        verify(lifecycleManager).ensureVolume(volumeA);
        verify(lifecycleManager).ensureVolume(volumeB);
        manager.stop(handleA);
        manager.removeVolume(runtimeA, "db-RESOURCE-A", volumeA);
        verify(lifecycleManager).removeVolumeStrict(volumeA);
        verify(lifecycleManager, never()).removeVolumeStrict(volumeB);
    }

    @Test
    void competingLegacyHostPathClaimFailsBeforeTouchingDocker() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, containerDetector, config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.start("arn:aws:rds:us-east-1:111111111111:db:same", "same", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        assertThrows(IllegalStateException.class, () -> manager.start(
                "arn:aws:rds:us-east-1:111111111111:cluster:same", "same", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));
        verify(lifecycleManager, times(1)).removeIfExistsStrict("floci-rds-same");
        verify(lifecycleManager, times(1)).create(any());
    }

    @Test
    void competingLegacyContainerNameClaimFailsBeforeTouchingDocker() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String sharedLegacyName = "floci-rds-shared-volume";

        manager.start("arn:aws:rds:us-east-1:111111111111:db:first", "first",
                "first-storage", sharedLegacyName, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");

        assertThrows(IllegalStateException.class, () -> manager.start(
                "arn:aws:rds:us-east-1:111111111111:db:second", "second",
                "second-storage", sharedLegacyName, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db"));
        verify(lifecycleManager, times(1)).removeIfExistsStrict(sharedLegacyName);
        verify(lifecycleManager, times(1)).create(any());
    }

    @Test
    void activeNamedVolumeIsNotRemovedUntilOwnerStops() {
        EmulatorConfig config = config(Path.of("data"));
        when(config.storage().mode()).thenReturn("memory");
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, containerDetector, config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String runtime = "arn:aws:rds:us-east-1:111111111111:db:db1";
        String volume = "floci-rds-legacy-volume";

        RdsContainerHandle handle = manager.start(
                runtime, "db1", "db1", volume, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");
        assertThrows(IllegalStateException.class, () ->
                manager.removeVolume(runtime, "db1", volume));
        verify(lifecycleManager, never()).removeVolumeStrict(volume);

        manager.stop(handle);
        manager.removeVolume(runtime, "db1", volume);
        verify(lifecycleManager).removeVolumeStrict(volume);
    }

    @Test
    void tryStartReportsUnavailableInsteadOfThrowingWhenNoDockerDaemonIsReachable() {
        // Floci running inside Docker without a mounted daemon socket: the RDS control plane must
        // keep working, so the failure is reported rather than propagated.
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        doThrow(new IllegalStateException("Failed to remove stale container floci-rds-db1"))
                .when(lifecycleManager).removeIfExistsStrict(any());
        doThrow(new IllegalStateException("Failed to remove container floci-rds-db1"))
                .when(lifecycleManager).stopAndRemoveStrict(any(), any());
        when(lifecycleManager.isDockerReachable()).thenReturn(false);
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";

        for (int attempt = 0; attempt < 3; attempt++) {
            assertNull(manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                    DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of()),
                    "attempt " + attempt + " should report unavailable");
        }
        assertFalse(manager.isDockerReachable());
        // No container was created, so no cleanup identity is retained for the runtime.
        assertNull(manager.getActiveHandle(runtimeId));
    }

    @Test
    void tryStartPropagatesFailuresRaisedWhileTheDaemonIsReachable() {
        // A reachable daemon that cannot start the container is a genuine failure, not a
        // degraded mode: CreateDBInstance must still surface it.
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any()))
                .thenThrow(new IllegalStateException("no such image: mysql:8.0"));
        when(lifecycleManager.isDockerReachable()).thenReturn(true);
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager.tryStart("arn:aws:rds:us-east-1:000000000000:db:db1", "db1", "db1",
                        "floci-rds-db1", DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of()));

        assertEquals("no such image: mysql:8.0", failure.getMessage());
        assertTrue(manager.isDockerReachable());
    }

    @Test
    void aRenamedRuntimeKeepsItsPostgresSuperuserLogin() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "blue-container", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("blue", 3306))));
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);
        String blue = "arn:aws:rds:us-east-1:000000000000:db:blue";
        String green = "arn:aws:rds:us-east-1:000000000000:db:green";
        manager.start(blue, "blue", null, DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");
        RdsContainerHandle.PostgresSuperuser login = new RdsContainerHandle.PostgresSuperuser("rdsadmin", "secret");
        manager.getActiveHandle(blue).setPostgresSuperuser(login);

        manager.renameRuntime(blue, green, "green");

        assertSame(login, manager.postgresHandoverLogin(green));
        assertEquals("rdsadmin", manager.postgresSuperuser("blue-container", "admin"));
        assertNull(manager.postgresHandoverLogin(blue));
    }

    @Test
    void tryStartSucceedsForTheSameRuntimeOnceADaemonAppears() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        doThrow(new IllegalStateException("Failed to remove stale container floci-rds-db1"))
                .when(lifecycleManager).removeIfExistsStrict(any());
        doThrow(new IllegalStateException("Failed to remove container floci-rds-db1"))
                .when(lifecycleManager).stopAndRemoveStrict(any(), any());
        when(lifecycleManager.isDockerReachable()).thenReturn(false);
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";

        assertNull(manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of()));

        // A Docker daemon appears.
        Mockito.reset(lifecycleManager);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "late-container", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        when(lifecycleManager.isDockerReachable()).thenReturn(true);

        RdsContainerHandle handle = manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of());

        assertEquals("late-container", handle.getContainerId());
        assertEquals(3306, handle.getPort());
        assertEquals(handle, manager.getActiveHandle(runtimeId));
    }

    @Test
    void tryStartKeepsAndLaterCleansTheIdentityOfAContainerCreatedBeforeTheDaemonWentAway() {
        // Docker answered the create and then went away: the created container must stay known
        // so the retry removes it once the daemon is back, rather than being forgotten.
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenReturn("created-container");
        when(lifecycleManager.startCreated(any(), any()))
                .thenThrow(new IllegalStateException("java.net.SocketException: Connection reset"));
        doThrow(new IllegalStateException("Failed to remove container created-container"))
                .when(lifecycleManager).stopAndRemoveStrict(any(), any());
        when(lifecycleManager.isDockerReachable()).thenReturn(false);
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";

        assertNull(manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of()));
        assertEquals("created-container", manager.getActiveHandle(runtimeId).getContainerId());

        // Still no daemon: the retry keeps the identity rather than dropping it.
        assertNull(manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of()));
        assertEquals("created-container", manager.getActiveHandle(runtimeId).getContainerId());

        // The daemon is back: the leftover is removed first, then the start goes through.
        Mockito.reset(lifecycleManager);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "late-container", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        DockerClient dockerClient = mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);

        RdsContainerHandle handle = manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of());

        assertEquals("late-container", handle.getContainerId());
        verify(lifecycleManager).stopAndRemoveStrict(
                ArgumentMatchers.eq("created-container"), any());
    }

    @Test
    void tryStartKeepsFixedNameWhenCreateResponseAndCleanupAreLost() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any()))
                .thenThrow(new IllegalStateException("connection reset after Docker create"));
        doThrow(new IllegalStateException("fixed-name cleanup unavailable"))
                .when(lifecycleManager).stopAndRemoveStrict(any(), any());
        when(lifecycleManager.isDockerReachable()).thenReturn(false);
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";

        assertNull(manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of()));
        assertEquals("floci-aws-rds-db1", manager.getActiveHandle(runtimeId).getContainerId());

        assertNull(manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of()));
        assertEquals("floci-aws-rds-db1", manager.getActiveHandle(runtimeId).getContainerId());

        Mockito.reset(lifecycleManager);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "late-container", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        DockerClient dockerClient = mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);

        RdsContainerHandle handle = manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of());

        assertEquals("late-container", handle.getContainerId());
        verify(lifecycleManager).stopAndRemoveStrict(eq("floci-aws-rds-db1"), any());
    }

    @Test
    void tryStartRetriesACleanupThatFailedAfterAStop() {
        // The service stops a container whose auth proxy did not start. When that stop fails
        // the handle and claim stay retained, and the runtime's next start must clean them up
        // rather than fail on the claim forever.
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo("first-container",
                        Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))),
                new ContainerLifecycleManager.ContainerInfo("second-container",
                        Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        DockerClient dockerClient = mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        doThrow(new IllegalStateException("Failed to remove container first-container"))
                .doNothing()
                .when(lifecycleManager).stopAndRemoveStrict(
                        ArgumentMatchers.eq("first-container"), any());
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";

        RdsContainerHandle first = manager.start(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");
        assertThrows(IllegalStateException.class, () -> manager.stop(first));
        assertEquals(first, manager.getActiveHandle(runtimeId));

        RdsContainerHandle retried = manager.tryStart(runtimeId, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db", Map.of());

        assertEquals("second-container", retried.getContainerId());
        assertEquals(retried, manager.getActiveHandle(runtimeId));
        verify(lifecycleManager, times(2)).stopAndRemoveStrict(
                ArgumentMatchers.eq("first-container"), any());
    }

    @Test
    void resolveBackendEndpointUsesTheActiveRuntimeContainerAndPreferredNetwork() {
        EmulatorConfig config = config(tempDir.resolve("endpoint-root"));
        when(config.services().rds().dockerNetwork()).thenReturn(Optional.of("rds-network"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-a", Map.of(3306,
                new ContainerLifecycleManager.EndpointInfo("old-address", 3306))));
        ContainerLifecycleManager.EndpointInfo currentEndpoint =
                new ContainerLifecycleManager.EndpointInfo("current-address", 3306);
        when(lifecycleManager.resolveEndpoint("container-a", 3306, "rds-network"))
                .thenReturn(currentEndpoint);
        RdsContainerManager manager = autoPauseManager(config, lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";
        manager.start(runtimeId, "db1", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        ContainerLifecycleManager.EndpointInfo resolved =
                manager.resolveBackendEndpoint(runtimeId, DatabaseEngine.MYSQL);

        assertSame(currentEndpoint, resolved);
        verify(lifecycleManager).resolveEndpoint("container-a", 3306, "rds-network");
        verify(lifecycleManager, never()).probeContainer(any());
    }

    @Test
    void resolveBackendEndpointUsesTheGlobalDockerNetworkFallback() {
        EmulatorConfig config = config(tempDir.resolve("global-network-root"));
        when(config.services().dockerNetwork()).thenReturn(Optional.of("global-network"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-a", Map.of(3306,
                new ContainerLifecycleManager.EndpointInfo("old-address", 3306))));
        ContainerLifecycleManager.EndpointInfo currentEndpoint =
                new ContainerLifecycleManager.EndpointInfo("current-address", 3306);
        when(lifecycleManager.resolveEndpoint("container-a", 3306, "global-network"))
                .thenReturn(currentEndpoint);
        RdsContainerManager manager = autoPauseManager(config, lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:db:db1";
        manager.start(runtimeId, "db1", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        ContainerLifecycleManager.EndpointInfo resolved =
                manager.resolveBackendEndpoint(runtimeId, DatabaseEngine.MYSQL);

        assertSame(currentEndpoint, resolved);
        verify(lifecycleManager).resolveEndpoint("container-a", 3306, "global-network");
    }

    @Test
    void resolveBackendEndpointFailsWhenRuntimeIsInactive() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        RdsContainerManager manager = daemonlessCapableManager(lifecycleManager);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager.resolveBackendEndpoint(
                        "arn:aws:rds:us-east-1:000000000000:db:missing",
                        DatabaseEngine.POSTGRES));

        assertTrue(failure.getMessage().contains("has no active container"));
    }

    private RdsContainerManager daemonlessCapableManager(ContainerLifecycleManager lifecycleManager) {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        return new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager,
                logStreamer,
                mock(ContainerDetector.class),
                config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
    }

    @Test
    void failedStartReleasesClaimsForSameRuntimeRetry() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any()))
                .thenThrow(new IllegalStateException("Docker unavailable"))
                .thenReturn("container-b");
        when(lifecycleManager.startCreated(
                ArgumentMatchers.eq("container-b"), any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo(
                        "container-b", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, containerDetector, config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        String runtimeId = "arn:aws:rds:us-east-1:111111111111:db:legacy";
        assertThrows(IllegalStateException.class, () -> manager.start(
                runtimeId, "legacy", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));
        RdsContainerHandle retried = manager.start(
                runtimeId, "legacy", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        assertEquals("container-b", retried.getContainerId());
        verify(lifecycleManager, times(2)).removeIfExistsStrict("floci-rds-legacy");
    }

    @Test
    void postCreateFailureCleansContainerBeforeReleasingOwnership() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))),
                new ContainerLifecycleManager.ContainerInfo(
                        "container-b", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3307))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        when(logStreamer.attachPolledForAccount(any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("log attach failed"))
                .thenReturn(null);
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String volume = "floci-rds-legacy-volume";

        assertThrows(IllegalStateException.class, () -> manager.start(
                "arn:aws:rds:us-east-1:111111111111:db:legacy", "legacy",
                "legacy", volume, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db"));
        RdsContainerHandle retried = manager.start(
                "arn:aws:rds:us-east-1:222222222222:db:legacy", "legacy",
                "legacy", volume, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");

        assertEquals("container-b", retried.getContainerId());
        verify(lifecycleManager).stopAndRemoveStrict(
                ArgumentMatchers.eq("container-a"),
                ArgumentMatchers.isNull());
    }

    @Test
    void failedPostCreateCleanupRetainsContainerIdentityForRuntimeRetry() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        when(logStreamer.attachPolledForAccount(any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("log attach failed"));
        doThrow(new IllegalStateException("Docker cleanup failed"))
                .doNothing()
                .when(lifecycleManager).stopAndRemoveStrict(any(), any());
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String runtimeId = "arn:aws:rds:us-east-1:111111111111:db:legacy";

        assertThrows(IllegalStateException.class, () -> manager.start(
                runtimeId, "legacy", "legacy", "floci-rds-legacy-volume",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));

        assertEquals("container-a", manager.getActiveHandle(runtimeId).getContainerId());
        manager.stopByRuntimeId(runtimeId);
        assertNull(manager.getActiveHandle(runtimeId));
        verify(lifecycleManager, times(2)).stopAndRemoveStrict(any(), any());
    }

    @Test
    void failedStartCleanupRetainsCreatedContainerIdentityAndOwnership() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenReturn("created-container");
        when(lifecycleManager.startCreated(
                ArgumentMatchers.eq("created-container"), any()))
                .thenThrow(new IllegalStateException("Docker start failed"));
        doThrow(new IllegalStateException("Docker cleanup failed"))
                .doNothing()
                .when(lifecycleManager).stopAndRemoveStrict(any(), any());
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String runtimeId = "arn:aws:rds:us-east-1:111111111111:db:legacy";

        assertThrows(IllegalStateException.class, () -> manager.start(
                runtimeId, "legacy", "legacy", "floci-rds-legacy-volume",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));

        assertEquals("created-container", manager.getActiveHandle(runtimeId).getContainerId());
        assertThrows(IllegalStateException.class, () -> manager.start(
                "arn:aws:rds:us-east-1:222222222222:db:legacy", "legacy",
                "legacy", "floci-rds-legacy-volume", DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db"));
        verify(lifecycleManager, times(1)).create(any());

        manager.stopByRuntimeId(runtimeId);
        assertNull(manager.getActiveHandle(runtimeId));
    }

    @Test
    void failedStaleRemovalRetainsContainerNameAndOwnership() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        doThrow(new IllegalStateException("stale removal failed"))
                .when(lifecycleManager).removeIfExistsStrict("floci-rds-legacy-volume");
        doThrow(new IllegalStateException("cleanup retry failed"))
                .doNothing()
                .when(lifecycleManager).stopAndRemoveStrict(any(), any());
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String runtimeId = "arn:aws:rds:us-east-1:111111111111:db:legacy";

        assertThrows(IllegalStateException.class, () -> manager.start(
                runtimeId, "legacy", "legacy", "floci-rds-legacy-volume",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));

        assertEquals("floci-aws-rds-legacy-volume",
                manager.getActiveHandle(runtimeId).getContainerId());
        verify(lifecycleManager, never()).create(any());
        assertThrows(IllegalStateException.class, () -> manager.start(
                "arn:aws:rds:us-east-1:222222222222:db:legacy", "legacy",
                "legacy", "floci-rds-legacy-volume", DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db"));

        manager.stopByRuntimeId(runtimeId);
        assertNull(manager.getActiveHandle(runtimeId));
    }

    @Test
    void stopForDeleteRemovesPersistedCurrentAndLegacyContainerNames() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.stopForDelete("arn:aws:rds:us-east-1:111111111111:db:legacy",
                "floci-rds-legacy-volume");

        verify(lifecycleManager).removeIfExistsStrict("floci-aws-rds-legacy-volume");
        verify(lifecycleManager).removeIfExistsStrict("floci-rds-legacy-volume");
    }

    @Test
    void failedFixedNameDeleteRetainsOwnershipForRetry() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        doThrow(new IllegalStateException("fixed-name removal failed"))
                .doNothing()
                .when(lifecycleManager).removeIfExistsStrict("floci-aws-rds-legacy-volume");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String runtimeId = "arn:aws:rds:us-east-1:111111111111:db:legacy";

        assertThrows(IllegalStateException.class, () ->
                manager.stopForDelete(runtimeId, "floci-rds-legacy-volume"));
        assertEquals("floci-aws-rds-legacy-volume",
                manager.getActiveHandle(runtimeId).getContainerId());
        assertThrows(IllegalStateException.class, () -> manager.start(
                "arn:aws:rds:us-east-1:222222222222:db:legacy", "legacy", "legacy",
                "floci-rds-legacy-volume", DatabaseEngine.MYSQL, "mysql:8.0",
                "root", "password", "db"));
        verify(lifecycleManager, never()).create(any());

        manager.stopForDelete(runtimeId, "floci-rds-legacy-volume");
        assertNull(manager.getActiveHandle(runtimeId));
        verify(lifecycleManager).stopAndRemoveStrict(eq("floci-aws-rds-legacy-volume"),
                ArgumentMatchers.isNull());
        verify(lifecycleManager, times(2)).removeIfExistsStrict("floci-aws-rds-legacy-volume");
        verify(lifecycleManager).removeIfExistsStrict("floci-rds-legacy-volume");
    }

    @Test
    void inProgressRuntimeClaimRejectsConcurrentDuplicateStart() throws Exception {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        CountDownLatch createEntered = new CountDownLatch(1);
        CountDownLatch allowCreate = new CountDownLatch(1);
        when(lifecycleManager.create(any())).thenAnswer(invocation -> {
            createEntered.countDown();
            if (!allowCreate.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test timed out waiting to create");
            }
            return "container-a";
        });
        when(lifecycleManager.startCreated(
                ArgumentMatchers.eq("container-a"), any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String runtimeId = "arn:aws:rds:us-east-1:111111111111:db:db1";

        CompletableFuture<RdsContainerHandle> first = CompletableFuture.supplyAsync(() ->
                manager.start(runtimeId, "db1", "storage-a", "floci-rds-volume-a",
                        DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));
        assertTrue(createEntered.await(5, TimeUnit.SECONDS));
        assertThrows(IllegalStateException.class, () -> manager.start(
                runtimeId, "db1", "storage-b", "floci-rds-volume-b",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db"));
        allowCreate.countDown();

        RdsContainerHandle handle = first.get(5, TimeUnit.SECONDS);
        verify(lifecycleManager, times(1)).create(any());
        manager.stop(handle);
    }

    @Test
    void stopAllContinuesAfterIndividualCleanupFailure() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))),
                new ContainerLifecycleManager.ContainerInfo(
                        "container-b", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db2", 3307))));
        doAnswer(invocation -> {
            if ("container-a".equals(invocation.getArgument(0))) {
                throw new IllegalStateException("Docker cleanup failed");
            }
            return null;
        }).when(lifecycleManager).stopAndRemoveStrict(any(), any());
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String runtimeA = "arn:aws:rds:us-east-1:111111111111:db:a";
        String runtimeB = "arn:aws:rds:us-east-1:111111111111:db:b";
        manager.start(runtimeA, "a", "storage-a", "floci-rds-volume-a",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");
        manager.start(runtimeB, "b", "storage-b", "floci-rds-volume-b",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        assertDoesNotThrow(manager::stopAll);

        verify(lifecycleManager).stopAndRemoveStrict(
                ArgumentMatchers.eq("container-a"), any());
        verify(lifecycleManager).stopAndRemoveStrict(
                ArgumentMatchers.eq("container-b"), any());
        assertEquals("container-a", manager.getActiveHandle(runtimeA).getContainerId());
        assertNull(manager.getActiveHandle(runtimeB));
    }

    @Test
    void failedStopRetainsOwnershipAndActiveHandle() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo(
                        "container-a", Map.of(3306,
                        new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
        String volume = "floci-rds-legacy-volume";
        String runtimeId = "arn:aws:rds:us-east-1:111111111111:db:legacy";
        RdsContainerHandle handle = manager.start(
                runtimeId, "legacy",
                "legacy", volume, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");
        doThrow(new IllegalStateException("Docker stop failed"))
                .doNothing()
                .when(lifecycleManager).stopAndRemoveStrict(any(), any());

        assertThrows(IllegalStateException.class, () -> manager.stop(handle));
        assertThrows(IllegalStateException.class, () -> manager.start(
                "arn:aws:rds:us-east-1:222222222222:db:legacy", "legacy",
                "legacy", volume, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db"));
        verify(lifecycleManager, times(1)).create(any());

        manager.stopByRuntimeId(runtimeId);
        RdsContainerHandle retried = manager.start(
                "arn:aws:rds:us-east-1:222222222222:db:legacy", "legacy",
                "legacy", volume, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");

        assertEquals("container-a", retried.getContainerId());
        verify(lifecycleManager, times(2)).create(any());
        verify(lifecycleManager, times(2)).stopAndRemoveStrict(any(), any());
    }

    @Test
    void persistedStorageIdentityRejectsPathTraversal() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class),
                        mock(EmbeddedDnsServer.class)),
                lifecycleManager, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        assertThrows(IllegalArgumentException.class, () -> manager.start(
                "arn:aws:rds:us-east-1:111111111111:db:db1", "db1", "../escape",
                "floci-rds-safe", DatabaseEngine.MYSQL, "mysql:8.0",
                "root", "password", "db"));
        verify(lifecycleManager, never()).removeIfExistsStrict(any());
    }

    @Test
    void childContainerNameUsesVolumeIdWhenAvailable() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");

        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager,
                logStreamer,
                containerDetector,
                config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.start("db1", "volume-a", DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).removeIfExistsStrict("floci-rds-volume-a");
        verify(lifecycleManager).create(spec.capture());
        assertEquals("floci-aws-rds-volume-a", spec.getValue().name());
    }

    @Test
    void aLegacyVolumeIsMountedAsIsWhileItsContainerTakesTheCurrentName() {
        // The central asymmetry of the prefix migration. The volume holds the data, so it keeps
        // whatever name it was persisted under; the container is disposable, so it is always
        // normalised. Mounting the current name here would start an empty database.
        EmulatorConfig config = config(Path.of("data"));
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");

        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager,
                logStreamer,
                containerDetector,
                config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        manager.start(null, "db1", "db1", "floci-rds-db1",
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertEquals("floci-aws-rds-db1", spec.getValue().name(),
                "the container is renamed to the current prefix");
        verify(lifecycleManager).ensureVolume("floci-rds-db1");
        verify(lifecycleManager, Mockito.never()).ensureVolume("floci-aws-rds-db1");
        // A pre-migration container under the old name holds the volume's engine lock, so it is
        // cleared too before the new one starts.
        verify(lifecycleManager).removeIfExistsStrict("floci-rds-db1");
        verify(lifecycleManager).removeIfExistsStrict("floci-aws-rds-db1");
    }

    @Test
    void childContainerNameFallsBackToInstanceIdWithoutVolumeId() {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerDetector containerDetector = mock(ContainerDetector.class);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");

        RdsContainerManager manager = new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager,
                logStreamer,
                containerDetector,
                config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));

        RdsContainerHandle handle = manager.start(
                null, "db1", null, DatabaseEngine.MYSQL,
                "mysql:8.0", "root", "password", "db");

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).removeIfExistsStrict("floci-rds-db1");
        verify(lifecycleManager).create(spec.capture());
        assertEquals("floci-aws-rds-db1", spec.getValue().name());
        assertEquals("db1", handle.getRuntimeId());
        manager.stop(handle);
        verify(lifecycleManager).stopAndRemoveStrict(
                ArgumentMatchers.eq("container-id"),
                ArgumentMatchers.isNull());
    }

    @Test
    void restoreScriptConnectsToPostgresDatabase() {
        String script = RdsContainerManager.postgresRestoreScript();

        assertTrue(script.contains("-d postgres"), "Script must connect to postgres, not template1");
        assertTrue(script.contains("-f /tmp/dump.sql"), "Script must replay the dump file");
    }

    @Test
    void restoreScriptDropsNonSystemDatabasesAndRoles() {
        String script = RdsContainerManager.postgresRestoreScript();

        assertTrue(script.contains("WITH (FORCE)"),
                "Restore must terminate sessions such as pg_cron connected to the target database");
        assertTrue(script.contains("datname NOT IN ('postgres', 'template0', 'template1')"),
                "Script must preserve the postgres database and the system templates");
        assertTrue(script.contains("IS_TEMPLATE false"),
                "Script must drop template databases an image created, which the dump creates again");
        assertTrue(script.contains("rolname <> current_user"),
                "Script must not drop the current user");
        assertTrue(script.contains("rolname NOT LIKE 'pg_%'"),
                "Script must not drop system roles");
    }

    @Test
    void restoreScriptCreatesThePredefinedRolesAfterReplayingTheDump() {
        String script = RdsContainerManager.postgresRestoreScript();

        int replay = script.indexOf("-f /tmp/dump.sql");
        int roles = script.indexOf(RdsContainerManager.postgresIamRoleInitSql());
        assertTrue(replay >= 0 && roles > replay, "Roles a dump lacks must be created after it is replayed");
    }

    @Test
    void restoreScriptInterpolatesUser() {
        String script = RdsContainerManager.postgresRestoreScript();

        assertTrue(script.contains("USER=\"$1\""),
                "Script must assign the first argument to the USER variable");
    }

    @Test
    void autoPausedContainerResumesForItsNextClientAndIsThawedBeforeItStops() throws Exception {
        EmulatorConfig config = config(tempDir.resolve("auto-pause-root"));
        when(config.services().rds().auroraAutoPauseEnabled()).thenReturn(true);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "cluster-container", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        DockerClient dockerClient = mock(DockerClient.class);
        PauseContainerCmd pause = mock(PauseContainerCmd.class);
        UnpauseContainerCmd unpause = mock(UnpauseContainerCmd.class);
        when(dockerClient.pauseContainerCmd("cluster-container")).thenReturn(pause);
        when(dockerClient.unpauseContainerCmd("cluster-container")).thenReturn(unpause);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        RdsContainerManager manager = autoPauseManager(config, lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:cluster:paused";
        RdsContainerHandle handle = manager.start(runtimeId, "paused", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");
        manager.configureAutoPause(runtimeId, 300, alwaysMayPause());

        try (RdsBackendGate.Lease client = manager.enterRuntime(runtimeId)) {
            assertFalse(manager.pauseIfIdle(runtimeId), "a client is connected");
        }
        assertTrue(manager.pauseIfIdle(runtimeId));
        verify(pause).exec();

        assertThrows(RdsBackendGate.ResumingException.class,
                () -> manager.enterRuntime(runtimeId, false));
        manager.enterRuntime(runtimeId).close();
        verify(unpause).exec();

        assertTrue(manager.pauseIfIdle(runtimeId));
        manager.stop(handle);
        InOrder order = inOrder(unpause, lifecycleManager);
        order.verify(unpause, times(2)).exec();
        order.verify(lifecycleManager).stopAndRemoveStrict(eq("cluster-container"), any());
        assertSame(RdsBackendGate.Lease.NONE, manager.enterRuntime(runtimeId));
    }

    @Test
    void resetThawsAPausedContainerAndEndsItsAutoPause() throws Exception {
        EmulatorConfig config = config(tempDir.resolve("auto-pause-root"));
        when(config.services().rds().auroraAutoPauseEnabled()).thenReturn(true);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "cluster-container", Map.of(3306, new ContainerLifecycleManager.EndpointInfo("db1", 3306))));
        DockerClient dockerClient = mock(DockerClient.class);
        UnpauseContainerCmd unpause = mock(UnpauseContainerCmd.class);
        when(dockerClient.pauseContainerCmd("cluster-container")).thenReturn(mock(PauseContainerCmd.class));
        when(dockerClient.unpauseContainerCmd("cluster-container")).thenReturn(unpause);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        RdsContainerManager manager = autoPauseManager(config, lifecycleManager);
        String runtimeId = "arn:aws:rds:us-east-1:000000000000:cluster:paused";
        manager.start(runtimeId, "paused", null, DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");
        manager.configureAutoPause(runtimeId, 300, alwaysMayPause());
        assertTrue(manager.pauseIfIdle(runtimeId));

        manager.clear();

        verify(unpause).exec();
        assertSame(RdsBackendGate.Lease.NONE, manager.enterRuntime(runtimeId));
        assertFalse(manager.pauseIfIdle(runtimeId));
    }

    @Test
    void containerStartedOnAnAddressTakesItOverFromOneDockerRemoved() throws Exception {
        EmulatorConfig config = config(tempDir.resolve("auto-pause-root"));
        when(config.services().rds().auroraAutoPauseEnabled()).thenReturn(true);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        ContainerLifecycleManager.EndpointInfo address = new ContainerLifecycleManager.EndpointInfo("db1", 3306);
        stubStarts(lifecycleManager,
                new ContainerLifecycleManager.ContainerInfo("removed-container", Map.of(3306, address)),
                new ContainerLifecycleManager.ContainerInfo("new-container", Map.of(3306, address)));
        DockerClient dockerClient = mock(DockerClient.class);
        when(dockerClient.pauseContainerCmd(any())).thenReturn(mock(PauseContainerCmd.class));
        when(dockerClient.unpauseContainerCmd(any())).thenReturn(mock(UnpauseContainerCmd.class));
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        RdsContainerManager manager = autoPauseManager(config, lifecycleManager);
        String removedRuntime = "arn:aws:rds:us-east-1:000000000000:cluster:removed";
        manager.start(removedRuntime, "removed", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");
        manager.configureAutoPause(removedRuntime, 300, alwaysMayPause());
        assertTrue(manager.pauseIfIdle(removedRuntime));

        String newRuntime = "arn:aws:rds:us-east-1:000000000000:cluster:new";
        manager.start(newRuntime, "new", null,
                DatabaseEngine.MYSQL, "mysql:8.0", "root", "password", "db");
        manager.enterRuntime(newRuntime).close();

        verify(dockerClient, never()).unpauseContainerCmd("new-container");
        assertSame(RdsBackendGate.Lease.NONE, manager.enterRuntime(removedRuntime));
        assertFalse(manager.pauseIfIdle(removedRuntime), "the removed container's auto-pause is gone");
    }

    @Test
    void rejectsMissingRuntimeIdentityAtTheGate() {
        RdsContainerManager manager = autoPauseManager(
                config(tempDir.resolve("missing-runtime-root")), mock(ContainerLifecycleManager.class));

        for (String runtimeId : new String[] {null, "", " "}) {
            assertThrows(IllegalArgumentException.class, () -> manager.enterRuntime(runtimeId));
        }
    }

    private RdsContainerManager autoPauseManager(EmulatorConfig config, ContainerLifecycleManager lifecycleManager) {
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        return new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"),
                mock(ServiceConfigAccess.class));
    }

    private static AutoPauseListener alwaysMayPause() {
        return new AutoPauseListener() {
            @Override
            public boolean mayPause() {
                return true;
            }

            @Override
            public void onAutoPause(Event event, Instant at) {
            }
        };
    }

    private static EmulatorConfig config(Path hostRoot) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.RdsServiceConfig rds = mock(EmulatorConfig.RdsServiceConfig.class);
        EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);
        when(config.services()).thenReturn(services);
        when(services.rds()).thenReturn(rds);
        when(services.dockerNetwork()).thenReturn(Optional.empty());
        when(rds.dockerNetwork()).thenReturn(Optional.empty());
        when(config.docker()).thenReturn(docker);
        when(docker.resourceNamespace()).thenReturn(Optional.empty());
        when(docker.logMaxSize()).thenReturn("10m");
        when(docker.logMaxFile()).thenReturn("3");
        when(config.storage()).thenReturn(storage);
        when(storage.hostPersistentPath()).thenReturn(hostRoot.toString());
        when(storage.mode()).thenReturn("persistent");
        return config;
    }

    /**
     * A Docker client on which {@code runningContainerId} runs and every exec succeeds, so a
     * server started with a parameter group is seen listening at once.
     */
    private static DockerClient databaseDockerClient(String runningContainerId) {
        DockerClient dockerClient = mock(DockerClient.class);
        stubContainerState(dockerClient, runningContainerId, true);
        ExecCreateCmd createCmd = mock(ExecCreateCmd.class, RETURNS_SELF);
        ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
        when(created.getId()).thenReturn("probe");
        when(createCmd.exec()).thenReturn(created);
        when(dockerClient.execCreateCmd(anyString())).thenReturn(createCmd);
        ExecStartCmd startCmd = mock(ExecStartCmd.class);
        when(startCmd.exec(any())).thenAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            callback.onComplete();
            return callback;
        });
        when(dockerClient.execStartCmd(anyString())).thenReturn(startCmd);
        InspectExecCmd inspectExec = mock(InspectExecCmd.class);
        InspectExecResponse inspected = mock(InspectExecResponse.class);
        when(inspected.getExitCodeLong()).thenReturn(0L);
        when(inspectExec.exec()).thenReturn(inspected);
        when(dockerClient.inspectExecCmd(anyString())).thenReturn(inspectExec);
        return dockerClient;
    }

    /** A manager whose backend, {@code container-id}, listens on {@code port} and runs on {@code dockerClient}. */
    private RdsContainerManager managerOn(DockerClient dockerClient, int port) {
        EmulatorConfig config = config(tempDir.resolve("host-root"));
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        stubStarts(lifecycleManager, new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(port, new ContainerLifecycleManager.EndpointInfo("db1", port))));
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        ContainerLogStreamer logStreamer = mock(ContainerLogStreamer.class);
        lenient().when(logStreamer.generateLogStreamName(any())).thenReturn("log-stream");
        return new RdsContainerManager(
                new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                lifecycleManager, logStreamer, mock(ContainerDetector.class), config,
                new RegionResolver("us-east-1", "000000000000"), mock(ServiceConfigAccess.class));
    }

    /**
     * A Docker client on which every exec prints {@code stdout} and succeeds and every copy into a container is
     * read in full, which leaves each exec it creates on {@code execs}.
     */
    private static DockerClient recordingDockerClient(ExecCreateCmd execs, String stdout) {
        DockerClient dockerClient = mock(DockerClient.class);
        ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
        when(created.getId()).thenReturn("exec");
        when(execs.exec()).thenReturn(created);
        when(dockerClient.execCreateCmd(anyString())).thenReturn(execs);
        ExecStartCmd startCmd = mock(ExecStartCmd.class);
        when(startCmd.exec(any())).thenAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            if (!stdout.isEmpty()) {
                callback.onNext(new Frame(StreamType.STDOUT, stdout.getBytes(StandardCharsets.UTF_8)));
            }
            callback.onComplete();
            return callback;
        });
        when(dockerClient.execStartCmd(anyString())).thenReturn(startCmd);
        InspectExecCmd inspectExec = mock(InspectExecCmd.class);
        InspectExecResponse inspected = mock(InspectExecResponse.class);
        when(inspected.getExitCodeLong()).thenReturn(0L);
        when(inspectExec.exec()).thenReturn(inspected);
        when(dockerClient.inspectExecCmd(anyString())).thenReturn(inspectExec);
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        List<InputStream> archives = new ArrayList<>();
        when(copyCmd.withTarInputStream(any())).thenAnswer(invocation -> {
            archives.add(invocation.getArgument(0));
            return copyCmd;
        });
        when(copyCmd.exec()).thenAnswer(invocation -> {
            archives.getLast().transferTo(OutputStream.nullOutputStream());
            return null;
        });
        when(dockerClient.copyArchiveToContainerCmd(any())).thenReturn(copyCmd);
        return dockerClient;
    }

    /** No exec created on {@code execs} names any of {@code secrets} on its command line. */
    private static void assertNoCommandLineNames(ExecCreateCmd execs, String... secrets) {
        List<String> commandLines = execCommandLines(execs);
        assertFalse(commandLines.isEmpty(), "no exec was created");
        for (String secret : secrets) {
            assertNotNull(secret);
            for (String commandLine : commandLines) {
                assertFalse(commandLine.contains(secret), commandLine);
            }
        }
    }

    /** As {@link #assertNoCommandLineNames}, each of {@code secrets} reaching an exec through its environment. */
    private static void assertOnlyInTheEnvironment(ExecCreateCmd execs, String... secrets) {
        assertNoCommandLineNames(execs, secrets);
        List<String> environments = execEnvironments(execs);
        for (String secret : secrets) {
            assertTrue(environments.stream().anyMatch(environment -> environment.contains(secret)),
                    secret + " reached no exec");
        }
    }

    private static List<String> execCommandLines(ExecCreateCmd execs) {
        return Mockito.mockingDetails(execs).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("withCmd"))
                .map(invocation -> String.join(" ", (String[]) invocation.getRawArguments()[0]))
                .toList();
    }

    private static List<String> execEnvironments(ExecCreateCmd execs) {
        return Mockito.mockingDetails(execs).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("withEnv"))
                .map(invocation -> String.join("\n", invocation.<List<String>>getArgument(0)))
                .toList();
    }

    /** The client {@code command} pipes its input into, once it is checked to run through {@link ExecInput}. */
    private static List<String> client(RdsContainerManager.ExecCommand command) {
        List<String> cmd = List.of(command.cmd());
        assertEquals(List.of(ExecInput.command()), cmd.subList(0, 4));
        return cmd.subList(4, cmd.size());
    }

    /** {@code containerId} has stopped after writing {@code log}. */
    private static void stubStoppedServer(DockerClient dockerClient, String containerId, String log) {
        stubContainerState(dockerClient, containerId, false);
        LogContainerCmd logCmd = mock(LogContainerCmd.class, RETURNS_SELF);
        when(dockerClient.logContainerCmd(containerId)).thenReturn(logCmd);
        when(logCmd.exec(any())).thenAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            callback.onNext(new Frame(StreamType.STDERR, log.getBytes(StandardCharsets.UTF_8)));
            callback.onComplete();
            return callback;
        });
    }

    private static void stubContainerState(DockerClient dockerClient, String containerId, boolean running) {
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        when(state.getRunning()).thenReturn(running);
        InspectContainerResponse response = mock(InspectContainerResponse.class);
        when(response.getState()).thenReturn(state);
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        when(inspectCmd.exec()).thenReturn(response);
        when(dockerClient.inspectContainerCmd(containerId)).thenReturn(inspectCmd);
    }

    private static void stubStarts(
            ContainerLifecycleManager lifecycleManager,
            ContainerLifecycleManager.ContainerInfo... infos) {
        int[] next = {0};
        when(lifecycleManager.create(any())).thenAnswer(invocation ->
                infos[Math.min(next[0]++, infos.length - 1)].containerId());
        when(lifecycleManager.startCreated(any(), any())).thenAnswer(invocation -> {
            String containerId = invocation.getArgument(0);
            for (ContainerLifecycleManager.ContainerInfo info : infos) {
                if (info.containerId().equals(containerId)) {
                    return info;
                }
            }
            return infos[infos.length - 1];
        });
    }
}
