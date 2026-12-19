package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.DmsDataType.Name;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.SourceDatabase;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.rds.container.RdsBackendConnector.BackendConnection;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.redshift.RedshiftJdbcTargets.Backend;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.S3Object;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MySqlToRedshiftWorkerTest {

    private static final TableName ORDERS = new TableName("shop", "orders");
    private static final TableName BROKEN = new TableName("shop", "broken");

    private DmsEndpointResolver endpointResolver;
    private S3Service s3Service;
    private ServiceRoleAuthorizer roleAuthorizer;
    private List<String> executedSql;

    @BeforeEach
    void setUp() throws Exception {
        endpointResolver = mock(DmsEndpointResolver.class);
        s3Service = mock(S3Service.class);
        roleAuthorizer = mock(ServiceRoleAuthorizer.class);
        executedSql = Collections.synchronizedList(new ArrayList<>());
        when(endpointResolver.resolveMySqlSource(any())).thenReturn(
                new SourceDatabase("rds-src", DatabaseEngine.MYSQL, "", "dms", "secret"));
        when(endpointResolver.resolveRedshiftTarget(any())).thenReturn(
                new RedshiftTarget(new Backend("cluster dw", "127.0.0.1", 5439, "dev", "admin"),
                        "dev", "admin", "secret"));
        when(endpointResolver.openSource(any())).thenAnswer(invocation ->
                new BackendConnection(mock(Connection.class), () -> { }));
        when(roleAuthorizer.refusal(anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(Optional.empty());
        when(s3Service.putObject(anyString(), anyString(), any(byte[].class), anyString(), anyMap(),
                any(PutObjectOptions.class))).thenReturn(new S3Object());
    }

    @Test
    void supportsMySqlMariaDbAndAuroraMySqlToRedshiftOnly() {
        MySqlToRedshiftWorker worker = worker();
        assertTrue(worker.supports("mysql", "redshift"));
        assertTrue(worker.supports("mariadb", "redshift"));
        assertTrue(worker.supports("aurora", "redshift"));
        assertFalse(worker.supports("aurora-postgresql", "redshift"));
        assertFalse(worker.supports("postgres", "redshift"));
        assertFalse(worker.supports("mysql", "s3"));
    }

    @Test
    void loadsEachTableThroughTheMySqlSourceAndReportsAFailingTableAlone() throws Exception {
        FakeMigrationRun run = new FakeMigrationRun(
                TaskSettings.parse("{\"FullLoadSettings\":{\"MaxFullLoadSubTasks\":1}}"), Set.of());

        worker().fullLoad(run);

        verify(endpointResolver).resolveMySqlSource(run);
        verify(endpointResolver, never()).resolvePostgresSource(any());
        assertEquals(List.of(ORDERS), run.completed);
        assertEquals(List.of(2L), run.completedRows);
        assertEquals(List.of(BROKEN), run.failed);
        assertTrue(executedSql.contains("CREATE SCHEMA IF NOT EXISTS \"shop\""));
        assertTrue(executedSql.stream().anyMatch(sql -> sql.startsWith("CREATE TABLE \"shop\".\"orders\" ("
                + "\"id\" NUMERIC(20,0) NOT NULL, \"token\" VARCHAR(32), PRIMARY KEY (\"id\"))")), executedSql::toString);
        assertTrue(executedSql.stream().anyMatch(sql -> sql.startsWith("COPY \"shop\".\"orders\" ")));
    }

    private MySqlToRedshiftWorker worker() {
        RedshiftTableLoader loader = new RedshiftTableLoader(roleAuthorizer, mock(IamService.class),
                (url, props) -> {
                    Connection conn = mock(Connection.class);
                    Statement statement = mock(Statement.class);
                    when(conn.createStatement()).thenReturn(statement);
                    when(statement.execute(anyString())).thenAnswer(invocation -> {
                        executedSql.add(invocation.getArgument(0));
                        return false;
                    });
                    return conn;
                });
        return new MySqlToRedshiftWorker(endpointResolver, new RedshiftCsvStager(s3Service, roleAuthorizer), loader,
                (conn, mappings) -> List.of(
                        new SourceTable(ORDERS, false, 1, List.of(
                                new SourceColumn("id", "bigint", DmsDataType.of(Name.UINT8), false, 1),
                                new SourceColumn("token", "binary", new DmsDataType(Name.BYTES, 16, 0, 0), true,
                                        0))),
                        new SourceTable(BROKEN, false, 0, List.of(
                                new SourceColumn("id", "int", DmsDataType.of(Name.INT4), false, 1)))),
                (conn, table, lobMaxSizeKb) -> out -> {
                    if (table.name().equals(BROKEN)) {
                        throw new SQLException("SELECT command denied to user 'dms'");
                    }
                    out.write("1,00ff\n18446744073709551615,\n".getBytes(StandardCharsets.UTF_8));
                    return 2L;
                });
    }
}
