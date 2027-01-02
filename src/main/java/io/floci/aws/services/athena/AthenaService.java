package io.floci.aws.services.athena;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorMessages;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CsvParser;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.athena.model.CreateWorkGroupConfigurationRequest;
import io.floci.aws.services.athena.model.CreateWorkGroupRequest;
import io.floci.aws.services.athena.model.DataCatalog;
import io.floci.aws.services.athena.model.ManagedQueryResultsConfiguration;
import io.floci.aws.services.athena.model.ManagedQueryResultsConfigurationUpdates;
import io.floci.aws.services.athena.model.PreparedStatement;
import io.floci.aws.services.athena.model.QueryExecution;
import io.floci.aws.services.athena.model.QueryExecutionContext;
import io.floci.aws.services.athena.model.QueryExecutionState;
import io.floci.aws.services.athena.model.ResultConfiguration;
import io.floci.aws.services.athena.model.ResultConfigurationUpdates;
import io.floci.aws.services.athena.model.ResultSet;
import io.floci.aws.services.athena.model.UpdateWorkGroupRequest;
import io.floci.aws.services.athena.model.WorkGroup;
import io.floci.aws.services.athena.model.WorkGroupConfiguration;
import io.floci.aws.services.athena.model.WorkGroupConfigurationUpdates;
import io.floci.aws.services.athena.model.WorkGroupEngineVersionRequest;
import io.floci.aws.services.athena.model.WorkGroupTag;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.floci.duck.FlociDuckSetup;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.PartitionProjection;
import io.floci.aws.services.glue.model.Column;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.s3.S3Requests;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.core.storage.StorageBackend;
import io.smallrye.common.vertx.VertxContext;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@ApplicationScoped
public class AthenaService {

    private static final Logger LOG = Logger.getLogger(AthenaService.class);
    private static final Pattern DECIMAL_TYPE = Pattern.compile("DECIMAL\\((\\d+),\\s*(\\d+)\\)",
            Pattern.CASE_INSENSITIVE);

    /**
     * A timestamp as DuckDB writes it to a result CSV: the seconds, then an optional fraction. Anything
     * else ({@code infinity}, a BC date) is not one {@link #athenaTimestamp} pads.
     */
    private static final Pattern DUCKDB_TIMESTAMP = Pattern.compile(
            "(\\d{4,}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2})(?:\\.(\\d+))?");
    private static final String DUCKDB_UTC_OFFSET = "+00";
    private static final DateTimeFormatter DUCKDB_SECONDS = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss");
    public static final String DEFAULT_CATALOG = "AwsDataCatalog";
    /** The database of a query that names none, which nobody need have created in Glue. */
    private static final String DEFAULT_DATABASE = "default";
    private static final String DEFAULT_OUTPUT_BUCKET = "floci-athena-results";
    private static final String DEFAULT_WORKGROUP = "primary";
    /** The page size of a list request without MaxResults, for which AWS documents no default. */
    static final int DEFAULT_PAGE_SIZE = 50;
    /** Athena's IAM namespace, whose StartQueryExecution runs the statements of a query as the caller. */
    private static final String SERVICE = "athena";
    private static final String DEFAULT_ENGINE_VERSION = "Athena engine version 3";
    /** The engine version a workgroup selects when its request names none: AWS picks the version. */
    private static final String AUTO_ENGINE_VERSION = "AUTO";
    /** The engine version whose queries are DuckDB SQL, spelled as {@code ListEngineVersions} returns it. */
    private static final String DUCKDB_ENGINE_VERSION = "DuckDB";
    private static final long MIN_BYTES_SCANNED_CUTOFF_PER_QUERY = 10_000_000L;
    private static final String WORKGROUP_RESOURCE = "workgroup/";
    private static final String DATA_CATALOG_RESOURCE = "datacatalog/";
    private static final Set<String> CATALOG_TYPES = Set.of("LAMBDA", "GLUE", "HIVE", "FEDERATED");
    private static final Set<String> CONNECTION_TYPES = Set.of(
            "DYNAMODB", "MYSQL", "POSTGRESQL", "REDSHIFT", "ORACLE", "SYNAPSE", "SQLSERVER", "DB2",
            "OPENSEARCH", "BIGQUERY", "GOOGLECLOUDSTORAGE", "HBASE", "DOCUMENTDB", "CMDB", "TPCDS",
            "TIMESTREAM", "SAPHANA", "SNOWFLAKE", "DATALAKEGEN2", "DB2AS400");
    private static final Pattern CREATE_DATABASE_PATTERN = Pattern.compile(
            "^\\s*CREATE\\s+(?:DATABASE|SCHEMA)\\s+"
                    + "(IF\\s+NOT\\s+EXISTS\\s+)?"
                    + "(?:`([^`]+)`|\\\"([^\\\"]+)\\\"|([a-zA-Z0-9_-]+))"
                    + "(?:\\s+COMMENT\\s+'((?:''|[^'])*)')?"
                    + "(?:\\s+LOCATION\\s+'((?:''|[^'])*)')?"
                    + "(?:\\s+WITH\\s+DBPROPERTIES\\s*\\((.*?)\\))?"
                    + "\\s*;?\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern CREATE_DATABASE_PREFIX_PATTERN = Pattern.compile(
            "^\\s*CREATE\\s+(?:DATABASE|SCHEMA)\\b",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern DATABASE_PROPERTY_PATTERN = Pattern.compile(
            "\\s*'((?:''|[^'])*)'\\s*=\\s*'((?:''|[^'])*)'\\s*");
    private static final Pattern RESULT_STATEMENT_PATTERN = Pattern.compile(
            "^(?:SELECT|WITH|SHOW|DESCRIBE|DESC|EXPLAIN|VALUES)\\b",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    /** The other starts of a statement that returns rows in DuckDB SQL. */
    private static final Pattern DUCKDB_RESULT_STATEMENT_PATTERN = Pattern.compile(
            "^(?:\\(|(?:FROM|SUMMARIZE|TABLE|PIVOT|UNPIVOT|PIVOT_WIDER|PIVOT_LONGER)\\b)", Pattern.CASE_INSENSITIVE);
    private static final Pattern SUMMARIZE_PATTERN = Pattern.compile("^SUMMARIZE\\b", Pattern.CASE_INSENSITIVE);
    /**
     * The writes to an Iceberg table the engine runs, by their first word, with the type floci-duck admits each as.
     * The C API names no type for {@code MERGE INTO}, so floci-duck calls it {@code MERGE_INTO}. A {@code CREATE} is
     * admitted only as a {@code CREATE TABLE AS} (see {@link #engineStatementTypes}).
     */
    private static final Map<String, String> ENGINE_STATEMENT_TYPES = Map.of(
            "INSERT", "INSERT",
            "UPDATE", "UPDATE",
            "DELETE", "DELETE",
            "MERGE", "MERGE_INTO");
    private static final Pattern FIRST_WORD = Pattern.compile("^([A-Za-z]+)\\b");

    private final StorageBackend<String, QueryExecution> queryStore;
    private final StorageBackend<String, WorkGroup> workGroupStore;
    private final StorageBackend<String, DataCatalog> dataCatalogStore;
    private final StorageBackend<String, List<String>> resultColumnTypeStore;
    // The Region each query execution was started in, by its id: the execution's own record is the API's shape, which
    // carries none. Athena answers the execution in that Region alone, and IAM checks a request naming it on its
    // workgroup there.
    private final StorageBackend<String, String> queryRegionStore;
    private final FlociDuckClient duckClient;
    private final GlueService glueService;
    private final S3Service s3Service;
    private final EmulatorConfig config;
    private final Vertx vertx;
    private final GlueViewDdlBuilder ddlBuilder;
    private final RegionResolver regionResolver;
    private final AthenaHiveDdlExecutor hiveDdlExecutor;
    private final AthenaCreateTableAsExecutor createTableAsExecutor;
    private final AthenaIcebergStatements icebergStatements;
    private final IamEnforcementFilter iamEnforcementFilter;
    private final AthenaPreparedStatements preparedStatements;
    /** Bounded by the length Athena's model allows a token, as a Glue database or table name may take more. */
    private final SignedMarkers metadataListingMarkers = new SignedMarkers(1024);

    @Inject
    public AthenaService(StorageFactory storageFactory,
                         FlociDuckClient duckClient,
                         GlueService glueService,
                         S3Service s3Service,
                         EmulatorConfig config,
                         Vertx vertx,
                         GlueViewDdlBuilder ddlBuilder,
                         RegionResolver regionResolver,
                         AthenaIcebergStatements icebergStatements,
                         IamEnforcementFilter iamEnforcementFilter,
                         AthenaPreparedStatements preparedStatements) {
        this.queryStore = storageFactory.create("athena", "queries.json",
                new TypeReference<>() {});
        this.workGroupStore = storageFactory.create("athena", "workgroups.json",
                new TypeReference<>() {});
        this.dataCatalogStore = storageFactory.create("athena", "data-catalogs.json",
                new TypeReference<>() {});
        this.resultColumnTypeStore = storageFactory.create("athena", "query-result-column-types.json",
                new TypeReference<>() {});
        this.queryRegionStore = storageFactory.create("athena", "query-regions.json",
                new TypeReference<>() {});
        this.duckClient = duckClient;
        this.glueService = glueService;
        this.s3Service = s3Service;
        this.config = config;
        this.vertx = vertx;
        this.ddlBuilder = ddlBuilder;
        this.regionResolver = regionResolver;
        this.icebergStatements = icebergStatements;
        this.iamEnforcementFilter = iamEnforcementFilter;
        this.preparedStatements = preparedStatements;
        this.hiveDdlExecutor = new AthenaHiveDdlExecutor(glueService, s3Service, icebergStatements);
        this.createTableAsExecutor = new AthenaCreateTableAsExecutor(glueService, s3Service, duckClient,
                hiveDdlExecutor);
    }

    public String startQueryExecution(String submitted,
                                      String workGroup,
                                      QueryExecutionContext context,
                                      ResultConfiguration resultConfiguration) {
        return startQueryExecution(submitted, workGroup, context, resultConfiguration, List.of());
    }

    /**
     * Starts a query, binding {@code executionParameters} to its {@code ?} placeholders when it runs on the
     * engine. They are not kept on the execution: AWS documents that "the list of parameters is not returned
     * in the response". {@code EXECUTE} runs the prepared statement it names, with the values of its {@code USING}
     * or, without one, {@code executionParameters}, and is recorded as it was written.
     */
    public String startQueryExecution(String submitted,
                                      String workGroup,
                                      QueryExecutionContext context,
                                      ResultConfiguration resultConfiguration,
                                      List<String> executionParameters) {
        // Athena looks the work group up before it reads the statement: a query with two statements in a work
        // group that does not exist is refused for the work group.
        WorkGroup queryWorkGroup = enabledWorkGroup(workGroup);
        // Read once, so an update of the work group while the query runs does not change what it is run as.
        boolean duckDbSql = queryWorkGroup.getConfiguration() != null
                && isDuckDb(queryWorkGroup.getConfiguration().getEngineVersion());
        // Athena takes one statement per query and rejects any other before an execution exists, with the
        // AthenaErrorCode its InvalidRequestException carries for malformed SQL. The engine would otherwise run
        // every statement of one that returns no rows, so a query that failed could still have written a table.
        requireOneStatement(submitted);
        // Athena records, returns and runs the statement without the semicolons around it, so everything below,
        // the execution's record included, reads that form.
        String recorded = TrinoSqlCompatibility.recordedForm(submitted);
        AthenaPreparedSql.Statement preparedSql = AthenaPreparedSql.parse(recorded);
        String query = statementToRun(preparedSql, queryWorkGroup.getName(), recorded);
        // Read when the query runs, on another thread, so a caller changing its list later changes nothing.
        List<String> parameters = parametersToBind(preparedSql, executionParameters);
        boolean managesPrepared = preparedSql instanceof AthenaPreparedSql.Prepare
                || preparedSql instanceof AthenaPreparedSql.Deallocate;
        String id = UUID.randomUUID().toString();
        String database = context != null && context.getDatabase() != null ? context.getDatabase() : DEFAULT_DATABASE;
        QueryExecutionContext resolvedContext = context != null ? context : new QueryExecutionContext();
        resolvedContext.setDatabase(database);
        if (resolvedContext.getCatalog() == null || resolvedContext.getCatalog().isBlank()) {
            resolvedContext.setCatalog(DEFAULT_CATALOG);
        }

        boolean createDatabaseStatement = CREATE_DATABASE_PREFIX_PATTERN.matcher(statementText(query)).find();
        // Hive DDL runs against the Glue catalog, not the query engine. A statement that starts like one but
        // does not parse fails the query with the parser's reason rather than reaching DuckDB.
        AthenaHiveDdl.Statement hiveDdl = null;
        AwsException invalidHiveDdl = null;
        try {
            hiveDdl = AthenaHiveDdl.parse(query, duckDbSql);
        } catch (AwsException e) {
            invalidHiveDdl = e;
        }
        String s3TablesBucket = AthenaIcebergStatements.s3TablesBucket(resolvedContext.getCatalog());
        // VACUUM reads the table's manifests, so it runs on the query engine like a query; in an S3 Tables catalog
        // the executor refuses it at once.
        AthenaHiveDdl.Vacuum vacuum = hiveDdl instanceof AthenaHiveDdl.Vacuum statement && s3TablesBucket == null
                ? statement : null;
        boolean hiveDdlStatement = (hiveDdl != null && vacuum == null) || invalidHiveDdl != null;
        boolean ddl = createDatabaseStatement || hiveDdlStatement;
        boolean producesRows = producesResultRows(query, duckDbSql);
        // AWS reports the result object itself as the OutputLocation, not a directory prefix, for every statement:
        // the same key is written and returned to the client.
        ConfiguredLocation configured = configuredOutputLocation(queryWorkGroup, resultConfiguration);
        String configuredLocation = configured.location();
        String reportedLocation = outputObject(configuredLocation,
                id + resultFileExtension(producesRows, ddl || managesPrepared));
        // Statements that do not return rows must not be wrapped in a result COPY.
        String outputLocation = producesRows ? reportedLocation : null;

        QueryExecution execution = new QueryExecution(id, recorded, workGroup, new ResultConfiguration(reportedLocation),
                resolvedContext);
        if (duckDbSql) {
            QueryExecution.EngineVersion engineVersion = new QueryExecution.EngineVersion();
            engineVersion.setSelectedEngineVersion(DUCKDB_ENGINE_VERSION);
            engineVersion.setEffectiveEngineVersion(DUCKDB_ENGINE_VERSION);
            execution.setEngineVersion(engineVersion);
        }
        if (ddl) {
            execution.setStatementType("DDL");
        } else if (managesPrepared) {
            // The API reference calls every statement that is neither DDL nor DML a UTILITY one.
            execution.setStatementType("UTILITY");
        }
        if (preparedSql instanceof AthenaPreparedSql.Execute) {
            execution.setSubstatementType("EXECUTE");
        }
        execution.getStatus().setState(QueryExecutionState.RUNNING);
        // Recorded before the execution, so no lookup finds the execution without its Region.
        String startedIn = regionResolver.getRegion();
        if (startedIn != null) {
            queryRegionStore.put(id, startedIn);
        }
        queryStore.put(id, execution);

        if (managesPrepared) {
            try {
                requireResultWrite(configuredLocation, reportedLocation);
                changePreparedStatement(preparedSql, startedIn, queryWorkGroup.getName());
                writeEmptyResult(reportedLocation);
                markSucceeded(id, execution);
            } catch (Exception e) {
                markFailed(id, execution, e);
            }
            return id;
        }

        if (hiveDdlStatement) {
            try {
                if (invalidHiveDdl != null) {
                    throw invalidHiveDdl;
                }
                if (s3TablesBucket == null) {
                    requireGluePermissions(hiveDdl, database);
                }
                requireResultWrite(configuredLocation, reportedLocation);
                List<String> rows = hiveDdlExecutor.execute(hiveDdl, resolvedContext.getCatalog(), database);
                if (outputLocation != null) {
                    writeSingleColumnResult(id, outputLocation, "partition", rows);
                } else {
                    writeEmptyResult(reportedLocation);
                }
                markSucceeded(id, execution);
            } catch (Exception e) {
                markFailed(id, execution, e);
            }
            return id;
        }

        if (createDatabaseStatement) {
            try {
                CreateDatabaseDdl createDatabaseDdl = parseCreateDatabase(query);
                if (createDatabaseDdl == null) {
                    throw new AwsException("InvalidRequestException", "Invalid CREATE DATABASE statement", 400);
                }
                if (s3TablesBucket == null) {
                    requireGluePermissions("CREATE DATABASE",
                            Map.of("database", GlueService.normalizeName(createDatabaseDdl.name())), false);
                }
                requireResultWrite(configuredLocation, reportedLocation);
                if (s3TablesBucket != null) {
                    // In an S3 Tables catalog a database is a namespace of the table bucket.
                    icebergStatements.createNamespace(s3TablesBucket, createDatabaseDdl.name(),
                            createDatabaseDdl.ifNotExists());
                } else {
                    createGlueDatabase(createDatabaseDdl);
                }
                writeEmptyResult(reportedLocation);
                markSucceeded(id, execution);
            } catch (Exception e) {
                markFailed(id, execution, e);
            }
            return id;
        }

        if (config.services().athena().mock()) {
            markSucceeded(id, execution);
            LOG.infov("Query {0} accepted (mock mode)", id);
            return id;
        }

        // Read here, in the caller's request, since the caller's permissions on the table's location are checked in it.
        AthenaCreateTableAs createTableAs;
        AthenaCreateTableAsExecutor.Target createTarget;
        try {
            createTableAs = hiveDdl == null && AthenaHiveDdl.isCreateTableAs(query)
                    ? AthenaCreateTableAs.parse(TrinoSqlCompatibility.bindParameters(query, parameters),
                            resolvedContext.getCatalog())
                    : null;
            createTarget = createTableAs == null ? null : new AthenaCreateTableAsExecutor.Target(id, database,
                    reportedLocation, configured.enforced(), duckDbSql,
                    tableWriteCheck(createTableAs, configuredLocation));
            if (createTableAs != null) {
                requireResultWrite(configuredLocation, reportedLocation);
                if (createTableAs.properties().location() != null) {
                    // What the location holds decides whether the statement runs, so the caller needs to list it.
                    String bucket = TableLocation.of(createTableAs.properties().location()).bucket();
                    requireS3Permission(S3Requests.action(S3Requests.listing(bucket, null)), bucket);
                }
            }
        } catch (AwsException e) {
            markFailed(id, execution, e);
            return id;
        }

        // Submit async: the caller gets the ID immediately while execution runs in the background. The
        // query outlives this request and must not share its CDI context, so it runs in a context of its
        // own, as ReplayDispatcher runs a replay, as the account and in the Region it was started in: they
        // decide the Glue catalog it reads and the stores its record and result column types go to.
        String accountId = regionResolver.getAccountId();
        String region = regionResolver.getRegion();
        VertxContext.createNewDuplicatedContext(vertx.getOrCreateContext()).executeBlocking(() ->
                RequestScopes.callAsChecked(accountId, region, () -> {
                    // Athena fails a query that reads a table with an incomplete location template, or that
                    // leaves an injected partition column unconstrained. It fails the query rather than the
                    // submission, which is what throwing here produces.
                    if (vacuum != null) {
                        icebergStatements.vacuum(vacuum.ref(), database);
                        return null;
                    }
                    // The parameters are bound into the statement, so the Iceberg rewrite and the engine both read
                    // literals. A count that doesn't match fails the query here, before the checks below, as Trino
                    // checks parameters before it analyzes a statement. Hive DDL never gets this far, and binds none.
                    // Everything after this reads the bound statement, as if the values had been written in place: a
                    // value bound as an expression can name a column, which must not pass the projection checks as
                    // the `?` would, or a table, whose view the engine needs.
                    String statement = TrinoSqlCompatibility.bindParameters(query, parameters);
                    // A value bound as Athena binds it cannot add a statement (see bindParameters). The engine runs
                    // every statement of a write, so the bound statement is checked again rather than trusted.
                    if (TrinoSqlCompatibility.holdsSeveralStatements(statement)) {
                        throw new AwsException("InvalidRequestException",
                                "Only one sql statement is allowed. Got: " + statement, 400);
                    }
                    if (createTableAs != null && createTableAsExecutor.keepsExisting(createTableAs, database)) {
                        return null;
                    }
                    // A DuckDB work group reads no table with partition projection: its view fails the query.
                    if (!duckDbSql) {
                        List<Table> projectionTables = tablesForProjectionCheck(database);
                        PartitionProjection.assertLocationTemplatesComplete(statement, projectionTables);
                        PartitionProjection.assertInjectedColumnsFiltered(statement, projectionTables);
                    }
                    // S3 Tables catalogs the query names are attached under their own names; a write to an Iceberg
                    // table of the default catalog goes through the engine's attachment of Glue's Iceberg catalog.
                    AthenaIcebergStatements.S3TablesAttachment s3Tables = icebergStatements.s3TablesAttachment(
                            statement, resolvedContext.getCatalog(), database);
                    AthenaIcebergStatements.IcebergWrite icebergWrite = null;
                    try {
                        icebergWrite = icebergStatements.write(statement, resolvedContext.getCatalog(), database);
                        FlociDuckSetup setup = ddlBuilder.build(database, statement, duckDbSql).around(
                                (s3Tables != null ? s3Tables.attachSql() : "")
                                        + (icebergWrite != null ? icebergWrite.setupSql() : "")
                                        + (duckDbSql ? TrinoSqlCompatibility.SESSION_TIME_ZONE
                                                : TrinoSqlCompatibility.FUNCTION_MACROS),
                                s3Tables != null ? s3Tables.searchPathSql() : "");
                        if (createTableAs != null) {
                            ensureOutputBucket(reportedLocation);
                            createTableAsExecutor.execute(createTableAs, createTarget, setup, accountId);
                            return null;
                        }
                        String engineStatement = icebergWrite != null ? icebergWrite.query() : statement;
                        String duckQuery;
                        if (duckDbSql) {
                            duckQuery = describable(engineStatement);
                        } else if (outputLocation != null) {
                            duckQuery = withColumnNames(statement, setup, accountId);
                        } else {
                            duckQuery = TrinoSqlCompatibility.translate(engineStatement);
                        }
                        if (outputLocation != null) {
                            ensureOutputBucket(outputLocation);
                        }
                        // floci-duck runs a query that returns rows as COPY (<query>) TO ... on one line, so a line
                        // comment ending the query would comment out the ) TO ... after it; a line break ends it.
                        duckClient.executeWithViews(duckQuery + "\n", setup, outputLocation, accountId,
                                outputLocation != null ? List.of() : engineStatementTypes(duckQuery));
                        if (outputLocation != null) {
                            resultColumnTypeStore.put(id, describeColumnTypes(duckQuery, setup, accountId));
                        }
                    } finally {
                        if (icebergWrite != null) {
                            icebergStatements.finished(icebergWrite);
                        }
                        if (s3Tables != null) {
                            icebergStatements.finished(s3Tables);
                        }
                    }
                    return null;
                })
        ).onSuccess(v -> RequestScopes.runAs(accountId, region, () -> {
            markSucceeded(id, execution);
            LOG.infov("Query {0} succeeded", id);
        })).onFailure(e -> RequestScopes.runAs(accountId, region, () -> {
            markFailed(id, execution, e);
            LOG.warnv("Query {0} failed: {1}", id, e.getMessage());
        }));

        return id;
    }

    /**
     * The statement a query runs: the prepared one an {@code EXECUTE} names, and otherwise {@code query} itself.
     * Athena refuses an {@code EXECUTE} of a statement the query's workgroup does not hold before an execution exists.
     */
    private String statementToRun(AthenaPreparedSql.Statement preparedSql, String workGroup, String query) {
        return switch (preparedSql) {
            case AthenaPreparedSql.Execute execute -> {
                String stored = requirePreparedStatement(workGroup, execute.name()).queryStatement();
                requireOneStatement(stored);
                yield TrinoSqlCompatibility.recordedForm(stored);
            }
            case AthenaPreparedSql.Deallocate deallocate -> {
                requirePreparedStatement(workGroup, deallocate.name());
                yield query;
            }
            case AthenaPreparedSql.Prepare prepare -> query;
            case AthenaPreparedSql.Other other -> query;
        };
    }

    private PreparedStatement requirePreparedStatement(String workGroup, String name) {
        return preparedStatements.find(regionResolver.getRegion(), workGroup, name)
                .orElseThrow(() -> AthenaErrors.invalidInput("PreparedStatement was not found in workGroup"));
    }

    private static void requireOneStatement(String sql) {
        if (TrinoSqlCompatibility.holdsSeveralStatements(sql)) {
            throw new AwsException("InvalidRequestException", "Only one sql statement is allowed. Got: " + sql,
                    400, Map.of("AthenaErrorCode", "MALFORMED_QUERY"));
        }
    }

    private static List<String> parametersToBind(AthenaPreparedSql.Statement preparedSql,
                                                 List<String> executionParameters) {
        if (preparedSql instanceof AthenaPreparedSql.Execute execute && !execute.values().isEmpty()) {
            return execute.values();
        }
        return executionParameters == null ? List.of() : List.copyOf(executionParameters);
    }

    private void changePreparedStatement(AthenaPreparedSql.Statement preparedSql, String region, String workGroup) {
        if (preparedSql instanceof AthenaPreparedSql.Prepare prepare) {
            changeInWorkGroup(region, workGroup, () -> preparedStatements.prepare(region, workGroup, prepare.name(),
                    prepare.statement()));
        } else if (preparedSql instanceof AthenaPreparedSql.Deallocate deallocate) {
            changeInWorkGroup(region, workGroup, () -> preparedStatements.delete(region, workGroup,
                    deallocate.name()));
        }
    }

    /** Runs {@code change} on what the workgroup holds, which cannot be deleted before the change ends. */
    synchronized void changeInWorkGroup(String region, String workGroup, Runnable change) {
        requireStoredWorkGroup(region, workGroup);
        change.run();
    }

    /** Tables of the query's database, or none when the catalog cannot answer. */
    private List<Table> tablesForProjectionCheck(String database) {
        if (database == null || database.isBlank()) {
            return List.of();
        }
        try {
            List<Table> tables = glueService.getTables(database);
            return tables == null ? List.of() : tables;
        } catch (Exception e) {
            LOG.debugv("Could not fetch tables for projection check on {0}: {1}", database, e.getMessage());
            return List.of();
        }
    }

    /** The stored query execution of the id; empty for one Athena holds none of. */
    public Optional<QueryExecution> findQueryExecution(String id) {
        return id == null ? Optional.empty() : queryStore.get(id);
    }

    /** The Region the query execution of the id was started in; empty for one whose Region Athena did not record. */
    public Optional<String> findQueryExecutionRegion(String id) {
        return id == null ? Optional.empty() : queryRegionStore.get(id);
    }

    /**
     * The query execution of the id, as Athena answers a request sent to the Region: one started there, or one stored
     * before Athena recorded each execution's Region, which it answers in every Region as it did then. AWS keeps query
     * executions per account and Region, so one started in another Region is not found.
     */
    public QueryExecution getQueryExecution(String region, String id) {
        return queryStore.get(id)
                .filter(execution -> answeredIn(id, region))
                .orElseThrow(() -> new AwsException("InvalidRequestException",
                        "QueryExecution " + id + " was not found", 400));
    }

    /**
     * The query executions of the ids the Region answers, and those it does not. Athena refuses a batch that names one
     * twice or finds none.
     */
    public BatchedQueryExecutions batchGetQueryExecution(String region, List<String> ids) {
        if (Set.copyOf(ids).size() != ids.size()) {
            throw AthenaErrors.invalidInput("Duplicate keys in queryExecutionIds");
        }
        List<QueryExecution> found = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String id : ids) {
            queryStore.get(id).filter(execution -> answeredIn(id, region))
                    .ifPresentOrElse(found::add, () -> missing.add(id));
        }
        if (found.isEmpty()) {
            throw AthenaErrors.invalidInput("At least one valid query execution Id is required.");
        }
        return new BatchedQueryExecutions(found, missing);
    }

    public record BatchedQueryExecutions(List<QueryExecution> found, List<String> missing) {
    }

    /** Whether Athena answers the query execution of the id in the Region: started there, or in one it did not record. */
    private boolean answeredIn(String id, String region) {
        return queryRegionStore.get(id).map(startedIn -> startedIn.equals(region)).orElse(true);
    }

    public List<QueryExecution> listQueryExecutions() {
        return queryStore.scan(k -> true);
    }

    public PaginatedResult<QueryExecution> listQueryExecutionsPage(String region, String workGroup,
                                                                   Integer maxResults, String nextToken) {
        if (maxResults != null && (maxResults < 0 || maxResults > 50)) {
            throw new AwsException("InvalidRequestException", "MaxResults must be between 0 and 50.", 400);
        }
        if (nextToken != null && (nextToken.isEmpty() || nextToken.length() > 1024)) {
            throw new AwsException("InvalidRequestException", "NextToken must contain 1 to 1024 characters.", 400);
        }
        String group = workGroup == null ? DEFAULT_WORKGROUP : workGroup;
        validateWorkGroupName(group);
        getWorkGroup(group, region);
        List<QueryExecution> executions = listQueryExecutions().stream()
                .filter(execution -> group.equals(Objects.requireNonNullElse(execution.getWorkGroup(), DEFAULT_WORKGROUP)))
                .filter(execution -> answeredIn(execution.getQueryExecutionId(), region))
                .toList();
        int limit = maxResults == null || maxResults == 0 ? DEFAULT_PAGE_SIZE : maxResults;
        return Pagination.paginate(executions, QueryExecution::getQueryExecutionId, limit, nextToken,
                "ListQueryExecutions:" + regionResolver.getAccountId() + ":" + region + ":" + group,
                AthenaService::invalidNextToken);
    }

    public void stopQueryExecution(String region, String id) {
        QueryExecution execution = getQueryExecution(region, id);
        synchronized (execution) {
            if (isTerminal(execution.getStatus().getState())) {
                return;
            }
            execution.getStatus().setState(QueryExecutionState.CANCELLED);
            execution.getStatus().setCompletionDateTime(Instant.now());
            queryStore.put(id, execution);
        }
    }

    /** A terminal query is never rewritten: a late stop cannot cancel a finished query. */
    private static boolean isTerminal(QueryExecutionState state) {
        return state == QueryExecutionState.SUCCEEDED
                || state == QueryExecutionState.FAILED
                || state == QueryExecutionState.CANCELLED;
    }

    public WorkGroup createWorkGroup(CreateWorkGroupRequest request, String region) {
        validateWorkGroupName(request.getName());
        if (DEFAULT_WORKGROUP.equals(request.getName())) {
            throw new AwsException("InvalidRequestException",
                    DEFAULT_WORKGROUP + " workGroup could not be created", 400);
        }
        String key = workGroupKey(region, request.getName());
        if (workGroupStore.get(key).isPresent()) {
            throw new AwsException("InvalidRequestException", "WorkGroup already exists", 400);
        }

        WorkGroup workGroup = new WorkGroup();
        workGroup.setName(request.getName());
        workGroup.setDescription(request.getDescription());
        workGroup.setState("ENABLED");
        workGroup.setCreationTime(Instant.now());
        workGroup.setTags(normalizeTags(request.getTags()));
        workGroup.setConfiguration(normalizeWorkGroupConfiguration(request.getConfiguration()));
        workGroupStore.put(key, workGroup);
        return workGroup;
    }

    public Map<String, Object> getWorkGroup(String name, String region) {
        String resolved = name == null || name.isBlank() ? DEFAULT_WORKGROUP : name;
        if (DEFAULT_WORKGROUP.equals(resolved)) {
            return toWorkGroupDetail(primaryWorkGroup(region));
        }
        return toWorkGroupDetail(requireWorkGroup(region, resolved));
    }

    public synchronized void updateWorkGroup(UpdateWorkGroupRequest request, String region) {
        validateWorkGroupName(request.getWorkGroup());
        validateWorkGroupDescription(request.getDescription());
        validateWorkGroupState(request.getState());
        validateWorkGroupConfigurationUpdates(request.getConfigurationUpdates());

        WorkGroup workGroup = DEFAULT_WORKGROUP.equals(request.getWorkGroup())
                ? primaryWorkGroup(region)
                : requireWorkGroup(region, request.getWorkGroup());
        if (request.getDescription() != null) {
            workGroup.setDescription(request.getDescription());
        }
        if (request.getState() != null) {
            workGroup.setState(request.getState());
        }
        WorkGroupConfiguration configuration = workGroup.getConfiguration();
        if (configuration == null) {
            configuration = defaultWorkGroupConfiguration();
            workGroup.setConfiguration(configuration);
        }
        mergeWorkGroupConfiguration(configuration, request.getConfigurationUpdates());
        workGroupStore.put(workGroupKey(region, workGroup.getName()), workGroup);
    }

    /** Deletes a workgroup and its prepared statements. */
    synchronized void removeWorkGroup(String name, String region) {
        workGroupStore.delete(workGroupKey(region, name));
        preparedStatements.deleteAll(region, name);
    }

    /**
     * github.com/floci-io/floci/issues/2791: terraform-provider-aws calls this on every
     * aws_athena_workgroup refresh, tags or not. Athena tags a workgroup or a data catalog and
     * nothing else, so any other resource type is rejected. The built-in primary workgroup and
     * AwsDataCatalog are synthesized rather than stored here and always answer with an empty
     * list (CreateWorkGroup and CreateDataCatalog both reject those names, so neither can ever
     * carry real tags).
     */
    public List<WorkGroupTag> listTagsForResource(String resourceArn) {
        AwsArnUtils.Arn arn = parseAthenaResourceArn(resourceArn);
        if (arn.resource().startsWith(WORKGROUP_RESOURCE)) {
            String name = arn.resource().substring(WORKGROUP_RESOURCE.length());
            if (DEFAULT_WORKGROUP.equals(name)) {
                return List.of();
            }
            return requireWorkGroup(arn.region(), name).getTags();
        }
        String name = arn.resource().substring(DATA_CATALOG_RESOURCE.length());
        if (DEFAULT_CATALOG.equals(name)) {
            return List.of();
        }
        return requireTaggedDataCatalog(arn.region(), name, resourceArn).getTags();
    }

    /**
     * The tags of the workgroup or the data catalog stored under {@code arn} in the account and Region it names, read
     * in place and matched on the whole ARN; empty for an ARN naming nothing stored, the built-in {@code primary}
     * workgroup and {@code AwsDataCatalog} included, which carry none.
     */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "athena")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String resource = parsed.resource();
        if (!arn.equals(AwsArnUtils.Arn.of("athena", parsed.region(), parsed.accountId(), resource).toString())) {
            return Map.of();
        }
        List<WorkGroupTag> tags = null;
        if (resource.startsWith(WORKGROUP_RESOURCE) && resource.indexOf('/', WORKGROUP_RESOURCE.length()) < 0) {
            tags = AccountAwareStorageBackend.readInAccount(workGroupStore, parsed.accountId(),
                            workGroupKey(parsed.region(), resource.substring(WORKGROUP_RESOURCE.length())))
                    .map(WorkGroup::getTags)
                    .orElse(null);
        } else if (resource.startsWith(DATA_CATALOG_RESOURCE)) {
            tags = AccountAwareStorageBackend.readInAccount(dataCatalogStore, parsed.accountId(),
                            catalogKey(parsed.region(), resource.substring(DATA_CATALOG_RESOURCE.length())))
                    .map(DataCatalog::getTags)
                    .orElse(null);
        }
        Map<String, String> byKey = new LinkedHashMap<>();
        if (tags != null) {
            for (WorkGroupTag tag : tags) {
                if (tag.getKey() != null && tag.getValue() != null) {
                    byKey.put(tag.getKey(), tag.getValue());
                }
            }
        }
        return byKey;
    }

    public synchronized void tagResource(String resourceArn, List<WorkGroupTag> tags) {
        if (tags == null || tags.isEmpty()) {
            throw new AwsException("InvalidRequestException", "Tags is required.", 400);
        }
        AwsArnUtils.Arn arn = parseAthenaResourceArn(resourceArn);
        if (arn.resource().startsWith(WORKGROUP_RESOURCE)) {
            String name = requireTaggableWorkGroupName(arn.resource());
            WorkGroup workGroup = requireWorkGroup(arn.region(), name);
            workGroup.setTags(mergeTags(workGroup.getTags(), tags));
            workGroupStore.put(workGroupKey(arn.region(), name), workGroup);
            return;
        }
        String name = requireTaggableCatalogName(arn.resource());
        DataCatalog catalog = requireTaggedDataCatalog(arn.region(), name, resourceArn);
        catalog.setTags(mergeTags(catalog.getTags(), tags));
        dataCatalogStore.put(catalogKey(arn.region(), name), catalog);
    }

    public synchronized void untagResource(String resourceArn, List<String> tagKeys) {
        if (tagKeys == null || tagKeys.isEmpty()) {
            throw new AwsException("InvalidRequestException", "TagKeys is required.", 400);
        }
        AwsArnUtils.Arn arn = parseAthenaResourceArn(resourceArn);
        if (arn.resource().startsWith(WORKGROUP_RESOURCE)) {
            String name = requireTaggableWorkGroupName(arn.resource());
            WorkGroup workGroup = requireWorkGroup(arn.region(), name);
            workGroup.setTags(removeTags(workGroup.getTags(), tagKeys));
            workGroupStore.put(workGroupKey(arn.region(), name), workGroup);
            return;
        }
        String name = requireTaggableCatalogName(arn.resource());
        DataCatalog catalog = requireTaggedDataCatalog(arn.region(), name, resourceArn);
        catalog.setTags(removeTags(catalog.getTags(), tagKeys));
        dataCatalogStore.put(catalogKey(arn.region(), name), catalog);
    }

    public List<Map<String, Object>> listWorkGroups(String region) {
        List<Map<String, Object>> workGroups = new ArrayList<>();
        workGroups.add(toWorkGroupSummary(primaryWorkGroup(region)));
        workGroups.addAll(workGroupStore.scan(k -> k.startsWith(region + ":")).stream()
                .filter(workGroup -> !DEFAULT_WORKGROUP.equals(workGroup.getName()))
                .sorted(Comparator.comparing(WorkGroup::getName))
                .map(this::toWorkGroupSummary)
                .toList());
        return workGroups;
    }

    public PaginatedResult<Map<String, Object>> listWorkGroupsPage(String region, int maxResults, String nextToken) {
        if (maxResults < 1 || maxResults > 50) {
            throw new AwsException("InvalidRequestException", "MaxResults must be between 1 and 50", 400);
        }
        if (nextToken != null && nextToken.isEmpty()) {
            throw new AwsException("InvalidRequestException", "Invalid NextToken", 400);
        }
        return Pagination.paginate(listWorkGroups(region), workGroup -> {
            String name = (String) workGroup.get("Name");
            return DEFAULT_WORKGROUP.equals(name) ? "0" : "1" + name;
        }, maxResults, nextToken, "ListWorkGroups:" + region,
                token -> new AwsException("InvalidRequestException", "Invalid NextToken", 400));
    }

    /**
     * The account's built-in Glue catalog first, then the catalogs registered through
     * {@code CreateDataCatalog}, sorted by name.
     */
    public List<Map<String, Object>> listDataCatalogs(String region) {
        List<Map<String, Object>> summaries = new ArrayList<>();
        summaries.add(Map.of("CatalogName", DEFAULT_CATALOG, "Type", "GLUE"));
        summaries.addAll(dataCatalogStore.scan(k -> k.startsWith(region + ":")).stream()
                .sorted(Comparator.comparing(DataCatalog::getName))
                .map(this::toCatalogSummary)
                .toList());
        return summaries;
    }

    public PaginatedResult<Map<String, Object>> listDataCatalogsPage(String region, Integer maxResults, String nextToken) {
        int limit = maxResults == null ? DEFAULT_PAGE_SIZE : maxResults;
        if (limit < 2 || limit > 50) {
            throw new AwsException("InvalidRequestException", "MaxResults must be between 2 and 50.", 400);
        }
        if (nextToken != null && (nextToken.isEmpty() || nextToken.length() > 1024)) {
            throw new AwsException("InvalidRequestException", "NextToken must contain 1 to 1024 characters.", 400);
        }
        return Pagination.paginate(listDataCatalogs(region), catalog -> {
            String name = (String) catalog.get("CatalogName");
            return DEFAULT_CATALOG.equals(name) ? "0" : "1" + name;
        }, limit, nextToken, "ListDataCatalogs:" + regionResolver.getAccountId() + ":" + region,
                AthenaService::invalidNextToken);
    }

    public Map<String, Object> getDataCatalog(String region, String name) {
        String resolved = name == null || name.isBlank() ? DEFAULT_CATALOG : name;
        if (DEFAULT_CATALOG.equals(resolved)) {
            return Map.of("Name", DEFAULT_CATALOG, "Type", "GLUE");
        }
        return toCatalogDetail(requireDataCatalog(region, resolved));
    }

    public Map<String, Object> createDataCatalog(String region,
                                                 String name,
                                                 String type,
                                                 String description,
                                                 Map<String, String> parameters,
                                                 List<WorkGroupTag> tags) {
        validateCatalogName(name);
        if (DEFAULT_CATALOG.equals(name)) {
            throw new AwsException("InvalidRequestException",
                    DEFAULT_CATALOG + " is a reserved data catalog name.", 400);
        }
        validateCatalogType(type);
        if (findDataCatalog(region, name).isPresent()) {
            throw new AwsException("InvalidRequestException",
                    "DataCatalog " + name + " already exists.", 400);
        }

        DataCatalog catalog = new DataCatalog();
        catalog.setName(name);
        catalog.setType(type);
        catalog.setDescription(description);
        catalog.setParameters(normalizeParameters(parameters));
        // AWS creates LAMBDA, GLUE and HIVE catalogs synchronously and FEDERATED ones
        // asynchronously. Registration is instantaneous here, so all four report the terminal
        // status rather than a CREATE_IN_PROGRESS that no worker would ever advance.
        catalog.setStatus("CREATE_COMPLETE");
        catalog.setConnectionType(resolveConnectionType(type, catalog.getParameters()));
        catalog.setTags(normalizeTags(tags));
        dataCatalogStore.put(catalogKey(region, name), catalog);
        return toCatalogDetail(catalog);
    }

    /**
     * UpdateDataCatalog replaces Type, Description and Parameters wholesale, the way AWS does.
     * Tags are untouched: they move only through TagResource and UntagResource.
     */
    public void updateDataCatalog(String region,
                                  String name,
                                  String type,
                                  String description,
                                  Map<String, String> parameters) {
        validateCatalogName(name);
        if (DEFAULT_CATALOG.equals(name)) {
            throw new AwsException("InvalidRequestException",
                    DEFAULT_CATALOG + " cannot be modified.", 400);
        }
        validateCatalogType(type);
        DataCatalog catalog = requireDataCatalog(region, name);
        catalog.setType(type);
        catalog.setDescription(description);
        catalog.setParameters(normalizeParameters(parameters));
        catalog.setConnectionType(resolveConnectionType(type, catalog.getParameters()));
        dataCatalogStore.put(catalogKey(region, name), catalog);
    }

    public Map<String, Object> deleteDataCatalog(String region, String name) {
        validateCatalogName(name);
        if (DEFAULT_CATALOG.equals(name)) {
            throw new AwsException("InvalidRequestException",
                    DEFAULT_CATALOG + " cannot be deleted.", 400);
        }
        DataCatalog catalog = requireDataCatalog(region, name);
        dataCatalogStore.delete(catalogKey(region, name));
        return toCatalogDetail(catalog);
    }

    /**
     * A page of the databases in name order, each with its name alone when {@code attributesToGet} asks for
     * {@code NAME}. A token continues the listing whatever attributes the next request asks for.
     */
    public PaginatedResult<Map<String, Object>> listDatabases(String region, String catalog,
                                                              List<String> attributesToGet, Integer maxResults,
                                                              String nextToken) {
        boolean nameOnly = attributesToGet.contains("NAME");
        return metadataPage(glueService.getDatabases(), Database::getName, maxResults, nextToken,
                metadataListingScope("ListDatabases", region, catalog),
                database -> nameOnly ? Map.of("Name", database.getName()) : databaseMetadata(database));
    }

    public Map<String, Object> getDatabase(String name) {
        try {
            return databaseMetadata(glueService.getDatabase(name));
        } catch (AwsException e) {
            throw relayedFromGlue(e);
        }
    }

    /** A database with the members Athena has for one, each left out where Glue holds none. */
    private static Map<String, Object> databaseMetadata(Database database) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("Name", database.getName());
        if (database.getDescription() != null) {
            metadata.put("Description", database.getDescription());
        }
        if (database.getParameters() != null) {
            metadata.put("Parameters", database.getParameters());
        }
        return metadata;
    }

    /**
     * A page of the tables whose name {@code expression} finds, of all of them without one. AWS relays Glue's
     * refusals on this call, from which Floci infers that the pattern is read as Glue's GetTables reads its own.
     * A database Glue does not hold is refused, except {@link #DEFAULT_DATABASE}, which lists no tables.
     *
     * <p>Each table has all its metadata, or only what {@code attributesToGet} asks for when it is not empty. It then
     * has to ask for {@code NAME}. A token continues the listing whatever attributes the next request asks for.
     */
    public PaginatedResult<Map<String, Object>> listTableMetadata(String region, String catalog, String database,
                                                                  String expression, List<String> attributesToGet,
                                                                  Integer maxResults, String nextToken) {
        List<Table> tables;
        try {
            if (!DEFAULT_DATABASE.equals(GlueService.normalizeName(database))) {
                glueService.getDatabase(database);
            }
            if (!attributesToGet.isEmpty()) {
                GlueService.requireNameAttribute(attributesToGet);
            }
            tables = glueService.getTables(database, expression);
        } catch (AwsException e) {
            throw relayedFromGlue(e);
        }
        return metadataPage(tables, Table::getName, maxResults, nextToken,
                tableListingScope(region, catalog, database, expression),
                table -> attributesToGet.isEmpty() ? tableMetadata(catalog, database, table)
                        : tableAttributes(table, attributesToGet));
    }

    /** A page of {@code items} in name order, each as {@code metadata} gives it. */
    private <T> PaginatedResult<Map<String, Object>> metadataPage(List<T> items, Function<T, String> name,
                                                                  Integer maxResults, String nextToken, String scope,
                                                                  Function<T, Map<String, Object>> metadata) {
        PaginatedResult<T> page = Pagination.slice(items, name, maxResults == null ? DEFAULT_PAGE_SIZE : maxResults,
                nextToken, metadataListingMarkers, scope, AthenaService::invalidNextToken);
        return new PaginatedResult<>(page.items().stream().map(metadata).toList(), page.nextToken());
    }

    static AwsException invalidNextToken(String token) {
        return new AwsException("InvalidRequestException", "Invalid NextToken.", 400);
    }

    /** The database is length-prefixed, as it may hold the separator. */
    private String tableListingScope(String region, String catalog, String database, String expression) {
        String databaseName = GlueService.normalizeName(database);
        return metadataListingScope("ListTableMetadata", region, catalog)
                + databaseName.length() + ":" + databaseName + ":" + (expression == null ? "" : expression);
    }

    /** The catalog is length-prefixed, as it may hold the separator. */
    private String metadataListingScope(String action, String region, String catalog) {
        return action + ":" + regionResolver.getAccountId() + ":" + region + ":"
                + catalog.length() + ":" + catalog + ":";
    }

    public Map<String, Object> getTableMetadata(String catalog, String database, String tableName) {
        Table table;
        try {
            table = glueService.getTableEntity(database, tableName);
        } catch (AwsException e) {
            throw relayedFromGlue(e);
        }
        return tableMetadata(catalog, database, table);
    }

    /** Glue's refusal of a metadata read, as Athena relays it. */
    private static AwsException relayedFromGlue(AwsException e) {
        return new AwsException("MetadataException", AwsErrorMessages.relayedBySdkV1(
                e.getMessage(), "AmazonDataCatalog", e.getHttpStatus(), e.getErrorCode()), 400);
    }

    public ResultSet getQueryResults(String region, String id) {
        QueryExecution execution = getQueryExecution(region, id);

        QueryExecutionState state = execution.getStatus().getState();
        if (state != QueryExecutionState.SUCCEEDED) {
            throw new AwsException("InvalidRequestException", unreadResults(state), 400);
        }

        // DDL rows (SHOW PARTITIONS) come from the Glue catalog, not the query engine, so mock mode keeps them.
        if (config.services().athena().mock() && !"DDL".equals(execution.getStatementType())
                || !producedRows(execution)
                || execution.getResultConfiguration() == null
                || execution.getResultConfiguration().getOutputLocation() == null) {
            return new ResultSet(List.of(), new ResultSet.ResultSetMetadata(List.of()));
        }

        List<String> columnTypes = resultColumnTypeStore.get(id).orElse(List.of());
        return readResultsFromS3(execution.getResultConfiguration().getOutputLocation(), id, columnTypes,
                isDuckDb(execution.getEngineVersion()));
    }

    /**
     * Whether the query wrote rows. An {@code EXECUTE} is recorded as written and its prepared statement may have
     * changed since, so it is told by the column types kept of every result the engine writes.
     */
    private boolean producedRows(QueryExecution execution) {
        return "EXECUTE".equals(execution.getSubstatementType())
                ? resultColumnTypeStore.get(execution.getQueryExecutionId()).isPresent()
                : producesResultRows(execution.getQuery(), isDuckDb(execution.getEngineVersion()));
    }

    /** Whether queries of the engine version are DuckDB SQL, which Athena runs as written. */
    private static boolean isDuckDb(QueryExecution.EngineVersion engineVersion) {
        return engineVersion != null && DUCKDB_ENGINE_VERSION.equals(engineVersion.getEffectiveEngineVersion());
    }

    /**
     * Why Athena refuses the results of a query in the state, which is not {@code SUCCEEDED}, as AWS words it: one still
     * queued or running has not finished, a failed one did not finish successfully, and a cancelled one has none.
     */
    private static String unreadResults(QueryExecutionState state) {
        return switch (state) {
            case QUEUED, RUNNING -> "Query has not yet finished. Current state: " + state.name();
            case FAILED -> "Query did not finish successfully. Final query state: " + state.name();
            case CANCELLED -> "Could not find results";
            case SUCCEEDED -> throw new IllegalStateException("a succeeded query's results are read, not refused");
        };
    }

    // ── private helpers ───────────────────────────────────────────────────────

    private CreateDatabaseDdl parseCreateDatabase(String query) {
        Matcher matcher = CREATE_DATABASE_PATTERN.matcher(statementText(query));
        if (!matcher.matches()) {
            return null;
        }
        String name = firstNonNull(matcher.group(2), matcher.group(3), matcher.group(4));
        return new CreateDatabaseDdl(
                name,
                matcher.group(1) != null,
                unescapeSqlString(matcher.group(5)),
                unescapeSqlString(matcher.group(6)),
                parseDatabaseProperties(matcher.group(7)));
    }

    private void createGlueDatabase(CreateDatabaseDdl statement) {
        Database database = new Database(statement.name());
        database.setDescription(statement.comment());
        database.setLocationUri(statement.location());
        database.setParameters(statement.properties());
        try {
            glueService.createDatabase(database);
        } catch (AwsException e) {
            if (!statement.ifNotExists() || !"AlreadyExistsException".equals(e.getErrorCode())) {
                throw e;
            }
        }
    }

    private static Map<String, String> parseDatabaseProperties(String clause) {
        if (clause == null) {
            return null;
        }
        Map<String, String> properties = new LinkedHashMap<>();
        int cursor = 0;
        while (cursor < clause.length()) {
            Matcher matcher = DATABASE_PROPERTY_PATTERN.matcher(clause);
            matcher.region(cursor, clause.length());
            if (!matcher.lookingAt()) {
                throw new AwsException("InvalidRequestException", "Invalid database properties", 400);
            }
            properties.put(unescapeSqlString(matcher.group(1)), unescapeSqlString(matcher.group(2)));
            cursor = matcher.end();
            if (cursor == clause.length()) {
                break;
            }
            if (clause.charAt(cursor) != ',') {
                throw new AwsException("InvalidRequestException", "Invalid database properties", 400);
            }
            cursor++;
            if (clause.substring(cursor).isBlank()) {
                throw new AwsException("InvalidRequestException", "Invalid database properties", 400);
            }
        }
        return properties;
    }

    private static boolean producesResultRows(String query, boolean duckDbSql) {
        String statement = statementText(query);
        return RESULT_STATEMENT_PATTERN.matcher(statement).find()
                || duckDbSql && DUCKDB_RESULT_STATEMENT_PATTERN.matcher(statement).find();
    }

    /** {@code statement}, in DuckDB SQL, in a form DuckDB describes: it takes a {@code SUMMARIZE} only in a query. */
    private static String describable(String statement) {
        return SUMMARIZE_PATTERN.matcher(statementText(statement)).find()
                ? "SELECT * FROM (" + statement + "\n)" : statement;
    }

    /**
     * The type floci-duck has to admit {@code statement} as, when it returns no rows and so runs on its own rather than
     * inside a result {@code COPY}: none for a statement of another kind, which floci-duck then admits only as a
     * {@code SELECT} and otherwise refuses, failing the query.
     */
    static List<String> engineStatementTypes(String statement) {
        String text = statementText(statement);
        Matcher word = FIRST_WORD.matcher(text);
        if (!word.find()) {
            return List.of();
        }
        String first = word.group(1).toUpperCase(Locale.ROOT);
        if (first.equals("CREATE")) {
            // Only a CREATE TABLE AS reaches the engine as Athena SQL; any other CREATE (a schema, a macro, a
            // secret) is DuckDB's own and stays refused.
            return AthenaHiveDdl.isCreateTableAs(text) ? List.of("CREATE") : List.of();
        }
        String type = ENGINE_STATEMENT_TYPES.get(first);
        return type == null ? List.of() : List.of(type);
    }

    private static int lineEnd(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n' || text.charAt(i) == '\r') {
                return i;
            }
        }
        return -1;
    }

    static String statementText(String query) {
        String statement = query == null ? "" : query.stripLeading();
        while (true) {
            if (statement.startsWith("--")) {
                // A line comment ends at a carriage return as at a line feed, in Trino as in DuckDB.
                int lineEnd = lineEnd(statement);
                statement = lineEnd >= 0 ? statement.substring(lineEnd + 1).stripLeading() : "";
                continue;
            }
            if (statement.startsWith("/*")) {
                int commentEnd = statement.indexOf("*/", 2);
                if (commentEnd < 0) {
                    return statement;
                }
                statement = statement.substring(commentEnd + 2).stripLeading();
                continue;
            }
            return statement;
        }
    }

    private static String firstNonNull(String... values) {
        for (String value : values) {
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String unescapeSqlString(String value) {
        return value == null ? null : value.replace("''", "'");
    }

    private void markSucceeded(String id, QueryExecution execution) {
        synchronized (execution) {
            if (isTerminal(execution.getStatus().getState())) {
                return;
            }
            execution.getStatus().setState(QueryExecutionState.SUCCEEDED);
            execution.getStatus().setCompletionDateTime(Instant.now());
            queryStore.put(id, execution);
        }
    }

    /**
     * Fails the query as Athena does when the caller may not make the Glue requests a statement of the default catalog
     * makes. Athena runs a DDL statement against the Glue Data Catalog with the caller's identity, and a denial fails
     * the query rather than the request, its reason as AWS reports it: "Insufficient permissions to execute the query.
     * User: <caller> is not authorized to perform: glue:GetDatabase on resource: arn:aws:glue:<region>:<account>:catalog
     * because no identity-based policy allows the glue:GetDatabase action ". The requests each statement makes are
     * the IAM table's, read from the permissions Athena's user guide gives each DDL statement, named as the guide
     * names the statement; one it gives none makes none, and only a partitioned table's makes partition requests.
     */
    private void requireGluePermissions(AthenaHiveDdl.Statement statement, String contextDatabase) {
        String documented = switch (statement) {
            case AthenaHiveDdl.CreateTable create -> "CREATE TABLE";
            case AthenaHiveDdl.CreateIcebergTable create -> "CREATE TABLE";
            case AthenaHiveDdl.DropTable drop -> "DROP TABLE";
            case AthenaHiveDdl.RepairTable repair -> "MSCK REPAIR TABLE";
            default -> null;
        };
        if (documented == null) {
            return;
        }
        // Glue names a database and a table in an ARN as it stores them, lowercase, however the query spells them.
        String database = GlueService.normalizeName(
                statement.ref().database() != null ? statement.ref().database() : contextDatabase);
        String table = GlueService.normalizeName(statement.ref().table());
        boolean partitioned = statement instanceof AthenaHiveDdl.DropTable && isPartitioned(database, table);
        requireGluePermissions(documented, Map.of("database", database, "table", table), partitioned);
    }

    private void requireGluePermissions(String statement, Map<String, String> names, boolean partitioned) {
        String refusal = iamEnforcementFilter.statementRefusal(RequestResources.statementOperation(SERVICE), statement,
                names, partitioned).orElse(null);
        if (refusal != null) {
            throw insufficientPermissions(refusal);
        }
    }

    /**
     * Fails a DDL statement, before it changes anything, when the caller may not write its result to the location
     * configured for it. With none configured Floci chose where the result goes, so it needs no permission.
     */
    private void requireResultWrite(String configuredLocation, String location) {
        if (configuredLocation == null) {
            return;
        }
        String bucket = extractBucket(location);
        String key = extractKey(location);
        requireS3Permission(S3Requests.action(S3Requests.objectWrite(bucket, key)), bucket + "/" + key);
    }

    /**
     * Fails a {@code CREATE TABLE AS} when the caller of this request may not write a file of the table, asked while
     * the query runs; null when it needs no permission, as for a location Floci chose.
     */
    private BiConsumer<String, String> tableWriteCheck(AthenaCreateTableAs create, String configuredLocation) {
        if (!iamEnforcementFilter.enforces()
                || create.properties().location() == null && configuredLocation == null) {
            return null;
        }
        BiFunction<String, String, Optional<String>> check = iamEnforcementFilter.serviceRequestCheck();
        return (bucket, key) -> check.apply(S3Requests.action(S3Requests.objectWrite(bucket, key)),
                        regionResolver.buildGlobalArn("s3", "", bucket + "/" + key))
                .ifPresent(refusal -> {
                    throw insufficientPermissions(refusal);
                });
    }

    private void requireS3Permission(String action, String resource) {
        String refusal = iamEnforcementFilter.serviceRequestRefusal(action,
                regionResolver.buildGlobalArn("s3", "", resource)).orElse(null);
        if (refusal != null) {
            throw insufficientPermissions(refusal);
        }
    }

    private static AwsException insufficientPermissions(String refusal) {
        return new AwsException("AccessDeniedException",
                "Insufficient permissions to execute the query. " + refusal + " ", 400);
    }

    /**
     * Whether the catalog holds the table with partition keys. A table it does not hold has none, so dropping it makes
     * no partition request; any other failure to read the table fails the query, as the drop itself would.
     */
    private boolean isPartitioned(String database, String table) {
        try {
            Table held = glueService.getTable(database, table);
            return held.getPartitionKeys() != null && !held.getPartitionKeys().isEmpty();
        } catch (AwsException e) {
            if (!"EntityNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            return false;
        }
    }

    private void markFailed(String id, QueryExecution execution, Throwable failure) {
        synchronized (execution) {
            if (isTerminal(execution.getStatus().getState())) {
                return;
            }
            execution.getStatus().setState(QueryExecutionState.FAILED);
            execution.getStatus().setStateChangeReason(failure.getMessage());
            queryStore.put(id, execution);
        }
    }

    private record CreateDatabaseDdl(String name, boolean ifNotExists, String comment,
                                     String location, Map<String, String> properties) {
    }

    /**
     * The work group a query runs in, {@code primary} when the request names none. Athena refuses a query in a
     * work group that does not exist or is disabled, and does not name the one it could not find.
     */
    private WorkGroup enabledWorkGroup(String name) {
        WorkGroup workGroup = requireStoredWorkGroup(regionResolver.getRegion(), name);
        if ("DISABLED".equals(workGroup.getState())) {
            throw AthenaErrors.invalidInput("WorkGroup " + workGroup.getName() + " is disabled.");
        }
        return workGroup;
    }

    /** The workgroup of the name, {@code primary} for none, worded as Athena words one it cannot find. */
    WorkGroup requireStoredWorkGroup(String region, String name) {
        return name == null || name.isBlank() || DEFAULT_WORKGROUP.equals(name)
                ? primaryWorkGroup(region)
                : workGroupStore.get(workGroupKey(region, name))
                        .orElseThrow(() -> AthenaErrors.invalidInput("WorkGroup is not found."));
    }

    /**
     * Where a query's result is written: the query's own location, else its work group's, and the work group's
     * first when it enforces its configuration.
     *
     * <p>Athena refuses a query that has a location in neither, for which this is null.
     *
     * <p>Synchronized with {@link #updateWorkGroup}, which changes the location and the enforce flag in place:
     * a read between the two would pair one configuration's location with the other's flag.
     */
    private synchronized ConfiguredLocation configuredOutputLocation(WorkGroup workGroup, ResultConfiguration rc) {
        String queryLocation = outputLocation(rc);
        WorkGroupConfiguration configuration = workGroup.getConfiguration();
        String workGroupLocation = configuration == null ? null : outputLocation(configuration.getResultConfiguration());
        boolean enforced = configuration != null && workGroupLocation != null
                && Boolean.TRUE.equals(configuration.getEnforceWorkGroupConfiguration());
        return new ConfiguredLocation(queryLocation == null || enforced ? workGroupLocation : queryLocation, enforced);
    }

    /** The location configured for a query's result, null for none, and whether its work group enforces it. */
    private record ConfiguredLocation(String location, boolean enforced) {
    }

    /**
     * The object of a result under the location configured for its query, or in a bucket of Floci's own when none is,
     * so a query needs no setup.
     */
    private static String outputObject(String configuredLocation, String fileName) {
        String base = configuredLocation != null ? configuredLocation : "s3://" + DEFAULT_OUTPUT_BUCKET + "/results/";
        return base.endsWith("/") ? base + fileName : base + "/" + fileName;
    }

    /**
     * The extension of the object a query's OutputLocation names: {@code .csv} for rows, {@code .txt} for DDL, and none
     * for a statement that only writes a table, such as {@code INSERT INTO}.
     */
    private static String resultFileExtension(boolean producesRows, boolean ddl) {
        if (producesRows) {
            return ".csv";
        }
        return ddl ? ".txt" : "";
    }

    private static String outputLocation(ResultConfiguration rc) {
        return rc == null || rc.getOutputLocation() == null || rc.getOutputLocation().isBlank()
                ? null : rc.getOutputLocation();
    }

    private WorkGroupConfiguration normalizeWorkGroupConfiguration(CreateWorkGroupConfigurationRequest configuration) {
        WorkGroupConfiguration normalized = defaultWorkGroupConfiguration();
        if (configuration == null) {
            return normalized;
        }

        if (configuration.getResultConfiguration() != null
                && configuration.getResultConfiguration().getOutputLocation() != null
                && !configuration.getResultConfiguration().getOutputLocation().isBlank()) {
            normalized.setResultConfiguration(
                    new ResultConfiguration(configuration.getResultConfiguration().getOutputLocation()));
        }
        if (configuration.getEnforceWorkGroupConfiguration() != null) {
            normalized.setEnforceWorkGroupConfiguration(configuration.getEnforceWorkGroupConfiguration());
        }
        if (configuration.getPublishCloudWatchMetricsEnabled() != null) {
            normalized.setPublishCloudWatchMetricsEnabled(configuration.getPublishCloudWatchMetricsEnabled());
        }
        if (configuration.getRequesterPaysEnabled() != null) {
            normalized.setRequesterPaysEnabled(configuration.getRequesterPaysEnabled());
        }
        if (configuration.getBytesScannedCutoffPerQuery() != null) {
            normalized.setBytesScannedCutoffPerQuery(configuration.getBytesScannedCutoffPerQuery());
        }
        if (configuration.getManagedQueryResultsConfiguration() != null) {
            ManagedQueryResultsConfiguration requested = configuration.getManagedQueryResultsConfiguration();
            ManagedQueryResultsConfiguration managed = new ManagedQueryResultsConfiguration();
            managed.setEnabled(Boolean.TRUE.equals(requested.getEnabled()));
            managed.setEncryptionConfiguration(copyOf(requested.getEncryptionConfiguration()));
            normalized.setManagedQueryResultsConfiguration(managed);
        }
        if (configuration.getEnableMinimumEncryptionConfiguration() != null) {
            normalized.setEnableMinimumEncryptionConfiguration(configuration.getEnableMinimumEncryptionConfiguration());
        }
        if (configuration.getEngineVersion() != null) {
            String selectedEngineVersion = configuration.getEngineVersion().getSelectedEngineVersion();
            boolean hasSelectedEngineVersion = selectedEngineVersion != null && !selectedEngineVersion.isBlank();

            if (hasSelectedEngineVersion) {
                QueryExecution.EngineVersion engineVersion = new QueryExecution.EngineVersion();
                engineVersion.setSelectedEngineVersion(selectedEngineVersion);
                engineVersion.setEffectiveEngineVersion(resolveEffectiveEngineVersion(selectedEngineVersion));
                normalized.setEngineVersion(engineVersion);
            }
        }
        return normalized;
    }

    private void mergeWorkGroupConfiguration(WorkGroupConfiguration configuration,
                                             WorkGroupConfigurationUpdates updates) {
        if (updates == null) {
            return;
        }

        ResultConfigurationUpdates resultUpdates = updates.getResultConfigurationUpdates();
        if (resultUpdates != null) {
            if (Boolean.TRUE.equals(resultUpdates.getRemoveOutputLocation())) {
                configuration.setResultConfiguration(null);
            } else if (resultUpdates.getOutputLocation() != null) {
                configuration.setResultConfiguration(new ResultConfiguration(resultUpdates.getOutputLocation()));
            }
        }
        if (updates.getEnforceWorkGroupConfiguration() != null) {
            configuration.setEnforceWorkGroupConfiguration(updates.getEnforceWorkGroupConfiguration());
        }
        if (updates.getPublishCloudWatchMetricsEnabled() != null) {
            configuration.setPublishCloudWatchMetricsEnabled(updates.getPublishCloudWatchMetricsEnabled());
        }
        if (updates.getRequesterPaysEnabled() != null) {
            configuration.setRequesterPaysEnabled(updates.getRequesterPaysEnabled());
        }
        if (Boolean.TRUE.equals(updates.getRemoveBytesScannedCutoffPerQuery())) {
            configuration.setBytesScannedCutoffPerQuery(null);
        } else if (updates.getBytesScannedCutoffPerQuery() != null) {
            configuration.setBytesScannedCutoffPerQuery(updates.getBytesScannedCutoffPerQuery());
        }
        mergeManagedQueryResults(configuration, updates.getManagedQueryResultsConfigurationUpdates());
        if (updates.getEnableMinimumEncryptionConfiguration() != null) {
            configuration.setEnableMinimumEncryptionConfiguration(updates.getEnableMinimumEncryptionConfiguration());
        }
        if (updates.getEngineVersion() != null) {
            String selectedEngineVersion = updates.getEngineVersion().getSelectedEngineVersion();
            if (selectedEngineVersion != null) {
                QueryExecution.EngineVersion engineVersion = new QueryExecution.EngineVersion();
                engineVersion.setSelectedEngineVersion(selectedEngineVersion);
                engineVersion.setEffectiveEngineVersion(resolveEffectiveEngineVersion(selectedEngineVersion));
                configuration.setEngineVersion(engineVersion);
            }
        }
    }

    private static void mergeManagedQueryResults(WorkGroupConfiguration configuration,
                                                 ManagedQueryResultsConfigurationUpdates updates) {
        if (updates == null) {
            return;
        }
        ManagedQueryResultsConfiguration managed = configuration.getManagedQueryResultsConfiguration();
        if (managed == null) {
            managed = new ManagedQueryResultsConfiguration();
            managed.setEnabled(false);
        }
        if (updates.getEnabled() != null) {
            managed.setEnabled(updates.getEnabled());
        }
        if (Boolean.TRUE.equals(updates.getRemoveEncryptionConfiguration())) {
            managed.setEncryptionConfiguration(null);
        } else if (updates.getEncryptionConfiguration() != null) {
            managed.setEncryptionConfiguration(copyOf(updates.getEncryptionConfiguration()));
        }
        configuration.setManagedQueryResultsConfiguration(managed);
    }

    private static ManagedQueryResultsConfiguration.EncryptionConfiguration copyOf(
            ManagedQueryResultsConfiguration.EncryptionConfiguration encryption) {
        return encryption == null ? null : new ManagedQueryResultsConfiguration.EncryptionConfiguration(
                encryption.getKmsKey());
    }

    private String resolveEffectiveEngineVersion(String selectedEngineVersion) {
        if (selectedEngineVersion == null || selectedEngineVersion.isBlank() || "AUTO".equals(selectedEngineVersion)) {
            return DEFAULT_ENGINE_VERSION;
        }
        return selectedEngineVersion;
    }

    /**
     * What a workgroup reports for the members its request leaves out, as AWS does: no result
     * location (a query names its own, or the workgroup uses managed results), the engine version
     * {@code AUTO} resolved to the current one, and minimum encryption off.
     */
    private WorkGroupConfiguration defaultWorkGroupConfiguration() {
        WorkGroupConfiguration configuration = new WorkGroupConfiguration();
        configuration.setEnforceWorkGroupConfiguration(false);
        configuration.setPublishCloudWatchMetricsEnabled(false);
        configuration.setRequesterPaysEnabled(false);
        configuration.setEngineVersion(defaultEngineVersion());
        configuration.setEnableMinimumEncryptionConfiguration(false);
        return configuration;
    }

    private QueryExecution.EngineVersion defaultEngineVersion() {
        QueryExecution.EngineVersion engineVersion = new QueryExecution.EngineVersion();
        engineVersion.setSelectedEngineVersion(AUTO_ENGINE_VERSION);
        engineVersion.setEffectiveEngineVersion(DEFAULT_ENGINE_VERSION);
        return engineVersion;
    }

    private WorkGroup primaryWorkGroup(String region) {
        return workGroupStore.get(workGroupKey(region, DEFAULT_WORKGROUP)).orElseGet(() -> {
            WorkGroup workGroup = new WorkGroup();
            workGroup.setName(DEFAULT_WORKGROUP);
            workGroup.setState("ENABLED");
            WorkGroupConfiguration configuration = defaultWorkGroupConfiguration();
            // AWS reports primary's result configuration as an empty object until a location is set.
            configuration.setResultConfiguration(new ResultConfiguration());
            workGroup.setConfiguration(configuration);
            return workGroup;
        });
    }

    private Map<String, Object> toWorkGroupDetail(WorkGroup workGroup) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("Name", workGroup.getName());
        detail.put("State", workGroup.getState());
        if (workGroup.getDescription() != null) {
            detail.put("Description", workGroup.getDescription());
        }
        if (workGroup.getCreationTime() != null) {
            detail.put("CreationTime", workGroup.getCreationTime().getEpochSecond());
        }
        if (workGroup.getConfiguration() != null) {
            detail.put("Configuration", workGroup.getConfiguration());
        }
        return detail;
    }

    private Map<String, Object> toWorkGroupSummary(WorkGroup workGroup) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("Name", workGroup.getName());
        result.put("State", workGroup.getState());
        // AWS lists a work group that has no description with an empty one.
        result.put("Description", workGroup.getDescription() == null ? "" : workGroup.getDescription());
        if (workGroup.getCreationTime() != null) {
            result.put("CreationTime", workGroup.getCreationTime().getEpochSecond());
        }
        WorkGroupConfiguration configuration = workGroup.getConfiguration();
        result.put("EngineVersion", configuration == null || configuration.getEngineVersion() == null
                ? defaultEngineVersion()
                : configuration.getEngineVersion());
        return result;
    }

    private List<WorkGroupTag> normalizeTags(List<WorkGroupTag> tags) {
        if (tags == null || tags.isEmpty()) {
            return List.of();
        }
        return tags.stream()
                .filter(Objects::nonNull)
                .map(tag -> new WorkGroupTag(tag.getKey(), tag.getValue()))
                .toList();
    }

    private List<WorkGroupTag> mergeTags(List<WorkGroupTag> current, List<WorkGroupTag> added) {
        Map<String, String> merged = currentTagsByKey(current);
        for (WorkGroupTag tag : added) {
            if (tag == null || tag.getKey() == null || tag.getKey().isBlank()) {
                throw new AwsException("InvalidRequestException", "Tag keys must not be empty.", 400);
            }
            merged.put(tag.getKey(), tag.getValue() == null ? "" : tag.getValue());
        }
        return toTagList(merged);
    }

    private List<WorkGroupTag> removeTags(List<WorkGroupTag> current, List<String> tagKeys) {
        Map<String, String> remaining = currentTagsByKey(current);
        tagKeys.forEach(remaining::remove);
        return toTagList(remaining);
    }

    private Map<String, String> currentTagsByKey(List<WorkGroupTag> current) {
        Map<String, String> byKey = new LinkedHashMap<>();
        for (WorkGroupTag tag : normalizeTags(current)) {
            if (tag.getKey() != null && !tag.getKey().isBlank()) {
                byKey.put(tag.getKey(), tag.getValue());
            }
        }
        return byKey;
    }

    private List<WorkGroupTag> toTagList(Map<String, String> values) {
        List<WorkGroupTag> tags = new ArrayList<>();
        values.forEach((key, value) -> tags.add(new WorkGroupTag(key, value)));
        return tags;
    }

    /**
     * Parses a ResourceARN for the tag operations and rejects anything Athena does not tag.
     *
     * <p>pgermosen (review, #3242): the service check matters. Without it, an ARN naming a
     * completely different service (a Neptune workgroup/-shaped resource that happens to share
     * this region and name, say) would resolve instead of being rejected the way a live account
     * rejects a ResourceARN naming the wrong service.
     */
    private AwsArnUtils.Arn parseAthenaResourceArn(String resourceArn) {
        if (resourceArn == null || resourceArn.isBlank()) {
            throw new AwsException("InvalidRequestException", "ResourceARN is required.", 400);
        }
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceArn);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidRequestException", "Invalid ResourceARN: " + resourceArn, 400);
        }
        boolean taggable = "athena".equals(arn.service())
                && (arn.resource().startsWith(WORKGROUP_RESOURCE)
                        || arn.resource().startsWith(DATA_CATALOG_RESOURCE));
        if (!taggable) {
            throw new AwsException("InvalidRequestException",
                    "ResourceARN " + resourceArn + " is not an Athena workgroup or data catalog.", 400);
        }
        return arn;
    }

    private WorkGroup requireWorkGroup(String region, String name) {
        return workGroupStore.get(workGroupKey(region, name))
                .orElseThrow(() -> new AwsException("InvalidRequestException",
                        "WorkGroup " + name + " is not found.", 400));
    }

    /**
     * Refuses a metadata read of a data catalog whose metadata is not the account's Glue Data Catalog, which Floci
     * reads them from: a catalog of another type, or a Glue one registered for another account's catalog. Athena
     * answers {@code MetadataException} when it cannot read a catalog's metastore, and {@code InvalidRequestException}
     * for one it does not hold.
     */
    public void requireGlueCatalog(String region, String name) {
        if (DEFAULT_CATALOG.equals(name)) {
            return;
        }
        DataCatalog catalog = findDataCatalog(region, name)
                .orElseThrow(() -> AthenaErrors.invalidInput("Cannot find catalog " + name + "."));
        String catalogId = catalog.getParameters() == null ? null : catalog.getParameters().get("catalog-id");
        if (!"GLUE".equals(catalog.getType()) || (catalogId != null && !catalogId.equals(regionResolver.getAccountId()))) {
            throw new AwsException("MetadataException", "Unable to read the metadata of data catalog " + name + ".", 400);
        }
    }

    private Optional<DataCatalog> findDataCatalog(String region, String name) {
        return dataCatalogStore.get(catalogKey(region, name));
    }

    private DataCatalog requireDataCatalog(String region, String name) {
        return findDataCatalog(region, name)
                .orElseThrow(() -> new AwsException("InvalidRequestException",
                        "DataCatalog " + name + " was not found.", 400));
    }

    /**
     * The tag operations answer ResourceNotFoundException, which is the error the Athena API
     * model declares for them. GetDataCatalog, UpdateDataCatalog and DeleteDataCatalog declare
     * only InvalidRequestException, so they keep {@link #requireDataCatalog}.
     */
    private DataCatalog requireTaggedDataCatalog(String region, String name, String resourceArn) {
        return findDataCatalog(region, name)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Resource " + resourceArn + " was not found.", 400));
    }

    private String requireTaggableWorkGroupName(String resource) {
        String name = resource.substring(WORKGROUP_RESOURCE.length());
        if (DEFAULT_WORKGROUP.equals(name)) {
            throw new AwsException("InvalidRequestException",
                    "The " + DEFAULT_WORKGROUP + " workgroup cannot be tagged.", 400);
        }
        return name;
    }

    private String requireTaggableCatalogName(String resource) {
        String name = resource.substring(DATA_CATALOG_RESOURCE.length());
        if (DEFAULT_CATALOG.equals(name)) {
            throw new AwsException("InvalidRequestException",
                    DEFAULT_CATALOG + " cannot be tagged.", 400);
        }
        return name;
    }

    private Map<String, Object> toCatalogSummary(DataCatalog catalog) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("CatalogName", catalog.getName());
        summary.put("Type", catalog.getType());
        summary.put("Status", catalog.getStatus());
        if (catalog.getConnectionType() != null) {
            summary.put("ConnectionType", catalog.getConnectionType());
        }
        return summary;
    }

    private Map<String, Object> toCatalogDetail(DataCatalog catalog) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("Name", catalog.getName());
        detail.put("Type", catalog.getType());
        detail.put("Status", catalog.getStatus());
        if (catalog.getDescription() != null) {
            detail.put("Description", catalog.getDescription());
        }
        detail.put("Parameters", catalog.getParameters() == null ? Map.of() : catalog.getParameters());
        if (catalog.getConnectionType() != null) {
            detail.put("ConnectionType", catalog.getConnectionType());
        }
        return detail;
    }

    private static Map<String, String> normalizeParameters(Map<String, String> parameters) {
        return parameters == null ? new LinkedHashMap<>() : new LinkedHashMap<>(parameters);
    }

    /**
     * A FEDERATED catalog carries its connection type in the {@code connection-type} parameter.
     * The other catalog types have none.
     */
    private static String resolveConnectionType(String type, Map<String, String> parameters) {
        if (!"FEDERATED".equals(type) || parameters == null) {
            return null;
        }
        String connectionType = parameters.get("connection-type");
        if (connectionType == null) {
            return null;
        }
        String normalized = connectionType.toUpperCase(Locale.ROOT);
        return CONNECTION_TYPES.contains(normalized) ? normalized : null;
    }

    private static void validateCatalogName(String name) {
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidRequestException", "Name is required.", 400);
        }
        if (name.length() > 256) {
            throw new AwsException("InvalidRequestException", "Name must be 1 to 256 characters.", 400);
        }
    }

    private static void validateCatalogType(String type) {
        if (type == null || type.isBlank()) {
            throw new AwsException("InvalidRequestException", "Type is required.", 400);
        }
        if (!CATALOG_TYPES.contains(type)) {
            throw new AwsException("InvalidRequestException",
                    "Invalid data catalog type: " + type + ". Valid values are " + CATALOG_TYPES + ".", 400);
        }
    }

    private String catalogKey(String region, String name) {
        return region + ":" + name;
    }

    private String workGroupKey(String region, String name) {
        return region + ":" + name;
    }

    private void validateWorkGroupName(String name) {
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidRequestException", "WorkGroup name is required", 400);
        }
        if (!name.matches("[A-Za-z0-9._-]{1,128}")) {
            throw new AwsException("InvalidRequestException", "Invalid WorkGroup name: " + name, 400);
        }
    }

    private void validateWorkGroupDescription(String description) {
        if (description != null && description.length() > 1024) {
            throw new AwsException("InvalidRequestException",
                    "Description must be 0 to 1024 characters.", 400);
        }
    }

    private void validateWorkGroupState(String state) {
        if (state != null && !Set.of("ENABLED", "DISABLED").contains(state)) {
            throw new AwsException("InvalidRequestException",
                    "State must be ENABLED or DISABLED.", 400);
        }
    }

    private void validateWorkGroupConfigurationUpdates(WorkGroupConfigurationUpdates updates) {
        if (updates == null) {
            return;
        }
        Long bytesScannedCutoff = updates.getBytesScannedCutoffPerQuery();
        if (bytesScannedCutoff != null && bytesScannedCutoff < MIN_BYTES_SCANNED_CUTOFF_PER_QUERY) {
            throw new AwsException("InvalidRequestException",
                    "BytesScannedCutoffPerQuery must be at least "
                            + MIN_BYTES_SCANNED_CUTOFF_PER_QUERY + ".", 400);
        }
        WorkGroupEngineVersionRequest engineVersion = updates.getEngineVersion();
        if (engineVersion != null && engineVersion.getSelectedEngineVersion() != null
                && engineVersion.getSelectedEngineVersion().isBlank()) {
            throw new AwsException("InvalidRequestException",
                    "SelectedEngineVersion must not be empty.", 400);
        }
    }

    /** Writes {@code rows} as a one-column result CSV, the shape the query engine writes, typed varchar. */
    private void writeSingleColumnResult(String id, String outputLocation, String column, List<String> rows) {
        ensureOutputBucket(outputLocation);
        StringBuilder csv = new StringBuilder(column).append('\n');
        for (String row : rows) {
            csv.append('"').append(row.replace("\"", "\"\"")).append("\"\n");
        }
        s3Service.putObject(extractBucket(outputLocation), extractKey(outputLocation),
                csv.toString().getBytes(StandardCharsets.UTF_8), "text/csv", null);
        resultColumnTypeStore.put(id, List.of("VARCHAR"));
    }

    /** Writes the empty text file Athena leaves for DDL that returns nothing, which clients read back. */
    private void writeEmptyResult(String location) {
        ensureOutputBucket(location);
        s3Service.putObject(extractBucket(location), extractKey(location), new byte[0], "text/plain", null);
    }

    private void ensureOutputBucket(String s3Path) {
        String bucket = extractBucket(s3Path);
        if (bucket != null) {
            try {
                s3Service.createBucket(bucket, config.defaultRegion());
            } catch (Exception ignored) {}
        }
    }

    /** {@code query}, one that returns rows, for the engine, its unnamed columns named as Athena names them. */
    private String withColumnNames(String query, FlociDuckSetup setup, String accountId) {
        AthenaColumnNames.Named named = AthenaColumnNames.name(query);
        String duckQuery = TrinoSqlCompatibility.translate(named.sql());
        if (named.placeholder() == null) {
            return duckQuery;
        }
        List<String> columns = duckClient.queryWithViews("DESCRIBE " + duckQuery, setup, accountId).stream()
                .map(column -> String.valueOf(column.get("column_name")))
                .toList();
        return AthenaColumnNames.renamed(duckQuery, columns, named.placeholder());
    }

    /**
     * The DuckDB type of each result column, in order. The result CSV carries only the column names,
     * so the types come from DuckDB describing the same query, as the account that ran it. The query has already succeeded, so a
     * failure here only costs the types: its columns are reported as varchar.
     */
    private List<String> describeColumnTypes(String query, FlociDuckSetup setup, String accountId) {
        try {
            return duckClient.queryWithViews("DESCRIBE " + query, setup, accountId).stream()
                    .map(column -> String.valueOf(column.get("column_type")))
                    .toList();
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not describe the result columns of {0}; reporting them as varchar", query);
            return List.of();
        }
    }

    private static ResultSet.ColumnInfo columnInfo(String name, String duckType, boolean duckDbSql) {
        ResultSet.ColumnInfo column = new ResultSet.ColumnInfo(DEFAULT_CATALOG, "", "", name,
                duckDbSql ? duckType : athenaType(duckType));
        Matcher decimal = DECIMAL_TYPE.matcher(duckType.trim());
        if (decimal.matches()) {
            column.setPrecision(Integer.parseInt(decimal.group(1)));
            column.setScale(Integer.parseInt(decimal.group(2)));
        }
        return column;
    }

    static String athenaType(String duckType) {
        if (ZonedTimestampTypes.zoneOf(duckType.trim()) != null) {
            return "timestamp with time zone";
        }
        String type = duckType.toUpperCase(Locale.ROOT).trim();
        if (type.endsWith("[]")) {
            return "array";
        }
        int parameters = type.indexOf('(');
        return switch (parameters < 0 ? type : type.substring(0, parameters)) {
            // DuckDB widens COUNT_IF and SUM over a BIGINT to HUGEINT, where Trino keeps BIGINT.
            // TODO: Athena (engine v3) fails a sum past BIGINT's range with NUMERIC_VALUE_OUT_OF_RANGE;
            // DuckDB's HUGEINT holds it, so floci returns the out-of-range value typed bigint instead.
            // Casting HUGEINT result columns back to BIGINT would make DuckDB fail the query too.
            case "BIGINT", "HUGEINT", "UBIGINT" -> "bigint";
            case "INTEGER" -> "integer";
            case "SMALLINT" -> "smallint";
            case "TINYINT" -> "tinyint";
            case "DOUBLE" -> "double";
            case "FLOAT" -> "float";
            case "DECIMAL" -> "decimal";
            case "BOOLEAN" -> "boolean";
            case "DATE" -> "date";
            case "TIMESTAMP", "TIMESTAMP_S", "TIMESTAMP_MS", "TIMESTAMP_NS" -> "timestamp";
            case "TIMESTAMP WITH TIME ZONE" -> "timestamp with time zone";
            case "TIME" -> "time";
            case "TIME WITH TIME ZONE" -> "time with time zone";
            case "BLOB" -> "varbinary";
            case "STRUCT" -> "row";
            case "MAP" -> "map";
            case "JSON" -> "json";
            default -> "varchar";
        };
    }

    private ResultSet readResultsFromS3(String outputLocation, String queryId, List<String> columnTypes,
                                        boolean duckDbSql) {
        try {
            String bucket = extractBucket(outputLocation);
            String prefix = extractKey(outputLocation);
            if (bucket == null) {
                return emptyResultSet();
            }

            List<S3Object> objects = s3Service.listObjects(bucket, prefix, null, 10);
            Optional<S3Object> csv = objects.stream()
                    .filter(o -> o.getKey().endsWith(".csv"))
                    .findFirst()
                    .map(o -> s3Service.getObject(bucket, o.getKey()));

            if (csv.isEmpty()) {
                return emptyResultSet();
            }

            return parseCsv(csv.get().getData(), columnTypes, duckDbSql);
        } catch (Exception e) {
            LOG.warnv("Could not read query results for {0}: {1}", queryId, e.getMessage());
            return emptyResultSet();
        }
    }

    /**
     * The result set of a result CSV. A DuckDB work group's results keep DuckDB's type names and the text it writes
     * for each value; any other's are given Athena engine version 3's.
     */
    private ResultSet parseCsv(byte[] data, List<String> columnTypes, boolean duckDbSql) {
        List<List<String>> records = CsvParser.parseRecordsWithNulls(new String(data, StandardCharsets.UTF_8));
        if (records.isEmpty()) {
            return emptyResultSet();
        }

        List<ResultSet.Row> rows = new ArrayList<>();
        List<ResultSet.ColumnInfo> columns = new ArrayList<>();
        String[] headers = records.getFirst().toArray(String[]::new);
        List<String> athenaTypes = new ArrayList<>();
        List<ZoneId> zones = new ArrayList<>();
        for (int i = 0; i < headers.length; i++) {
            String duckType = i < columnTypes.size() ? columnTypes.get(i) : "VARCHAR";
            ResultSet.ColumnInfo column = columnInfo(headers[i], duckType, duckDbSql);
            columns.add(column);
            if (!duckDbSql) {
                athenaTypes.add(column.getType());
                zones.add(displayZone(duckType));
            }
        }

        // Header row is included in GetQueryResults per AWS spec
        rows.add(toRow(headers, List.of(), List.of()));

        for (List<String> values : records.subList(1, records.size())) {
            rows.add(toRow(values.toArray(String[]::new), athenaTypes, zones));
        }
        return new ResultSet(rows, new ResultSet.ResultSetMetadata(columns));
    }

    private Map<String, Object> tableMetadata(String catalog, String database, Table table) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("Name", table.getName());
        metadata.put("CreateTime", (table.getCreateTime() != null ? table.getCreateTime() : Instant.now()).getEpochSecond());
        metadata.put("LastAccessTime", (table.getLastAccessTime() != null ? table.getLastAccessTime() : Instant.now()).getEpochSecond());
        metadata.put("TableType", tableType(table));
        metadata.put("Columns", athenaColumns(table));
        metadata.put("Parameters", table.getParameters() != null ? table.getParameters() : Map.of());
        metadata.put("PartitionKeys", athenaColumns(table.getPartitionKeys()));
        return metadata;
    }

    /**
     * A table with its name and, when {@code attributesToGet} asks for it, its type. AWS answers {@code Parameters}
     * as an empty map for {@code NAME} alone. That it does so with {@code TABLE_TYPE} too, and for a table that has
     * parameters, is inferred.
     */
    private static Map<String, Object> tableAttributes(Table table, List<String> attributesToGet) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("Name", table.getName());
        if (attributesToGet.contains("TABLE_TYPE")) {
            metadata.put("TableType", tableType(table));
        }
        metadata.put("Parameters", Map.of());
        return metadata;
    }

    private static String tableType(Table table) {
        return table.getTableType() != null ? table.getTableType() : "EXTERNAL_TABLE";
    }

    private List<Map<String, String>> athenaColumns(Table table) {
        if (table.getStorageDescriptor() == null) {
            return List.of();
        }
        return athenaColumns(table.getStorageDescriptor().getColumns());
    }

    private List<Map<String, String>> athenaColumns(List<Column> columns) {
        if (columns == null) {
            return List.of();
        }
        return columns.stream()
                .map(column -> Map.of(
                        "Name", column.getName(),
                        "Type", glueTypeToAthena(column)
                ))
                .toList();
    }

    private String glueTypeToAthena(Column column) {
        String type = column.getType() == null ? "string" : column.getType().toLowerCase(Locale.ROOT);
        if (type.equals("string") || type.equals("char") || type.equals("varchar")
                || type.startsWith("struct<") || type.startsWith("array<") || type.startsWith("map<")) {
            return "varchar";
        }
        return type;
    }

    /**
     * One result row, each value rendered as Athena renders a value of its column's type, and in the zone its
     * column's type carries: {@code zones} holds that zone, or null, for each column.
     */
    private ResultSet.Row toRow(String[] values, List<String> athenaTypes, List<ZoneId> zones) {
        List<ResultSet.Datum> data = new ArrayList<>();
        for (int i = 0; i < values.length; i++) {
            String type = i < athenaTypes.size() ? athenaTypes.get(i) : "varchar";
            ZoneId zone = i < zones.size() ? zones.get(i) : null;
            data.add(new ResultSet.Datum(switch (type) {
                case "timestamp" -> athenaTimestamp(values[i]);
                case "timestamp with time zone" -> athenaTimestampWithTimeZone(values[i], zone);
                default -> values[i];
            }));
        }
        return new ResultSet.Row(data);
    }

    /**
     * A {@code timestamp} value as Athena renders it: with at least three fractional digits.
     *
     * <p>DuckDB writes the shortest form, {@code 2026-03-14 09:30:00}, where Athena writes
     * {@code 2026-03-14 09:30:00.000}. A timestamp's rendering follows its precision, and on Athena
     * nearly every timestamp has precision 3: a Hive table's columns, {@code CAST(... AS timestamp)},
     * {@code current_timestamp}, and what {@code date_trunc} and interval arithmetic make of them.
     * DuckDB's types don't carry that precision through expressions, so every {@code timestamp}
     * result is padded alike. A value with more digits keeps them.
     *
     * <p>TODO: a literal has the precision it is written with, so Athena renders
     * {@code TIMESTAMP '2026-03-14 09:30:00'} without a fraction, and this pads it. An Iceberg
     * table's {@code timestamp} is {@code timestamp(6)} on Athena, which presumably renders six
     * digits (unchecked). The result CSV object itself is written by floci-duck and keeps DuckDB's
     * form, as does {@code CAST(ts AS varchar)} inside a query.
     */
    static String athenaTimestamp(String value) {
        if (value == null) {
            return null;
        }
        Matcher timestamp = DUCKDB_TIMESTAMP.matcher(value);
        if (!timestamp.matches()) {
            return value;
        }
        String fraction = timestamp.group(2) == null ? "" : timestamp.group(2);
        return fraction.length() >= 3
                ? value
                : timestamp.group(1) + "." + fraction + "000".substring(fraction.length());
    }

    /**
     * A {@code timestamp with time zone} value as Athena renders it: the time as {@link #athenaTimestamp}
     * pads it, then the zone, {@code 2026-03-14 09:30:00.000 UTC}.
     *
     * <p>DuckDB writes the session's offset, {@code 2026-03-14 09:30:00+00}. A query's session is pinned to
     * UTC, Athena's own zone ({@link TrinoSqlCompatibility#FUNCTION_MACROS}), so that is the only offset
     * read; a value with another one keeps DuckDB's form. Trino renders a value in the zone it was written
     * with, {@code 17:22:50.000 Asia/Tokyo} or {@code 17:22:50.000 +09:00}. DuckDB's value holds the instant
     * alone, so that zone is {@code zone}, the one the column's type carries ({@link ZonedTimestampTypes}), and
     * the time is moved to it here. A column whose type carries none (null) is shown in UTC.
     */
    static String athenaTimestampWithTimeZone(String value, ZoneId zone) {
        if (value == null || !value.endsWith(DUCKDB_UTC_OFFSET)) {
            return value;
        }
        String time = value.substring(0, value.length() - DUCKDB_UTC_OFFSET.length());
        if (!DUCKDB_TIMESTAMP.matcher(time).matches()) {
            return value;
        }
        String zoned = zone == null ? null : atZone(time, zone);
        return zoned != null ? athenaTimestamp(zoned) + " " + zone.getId() : athenaTimestamp(time) + " UTC";
    }

    /**
     * The zone the DuckDB type {@code duckType} carries, to show its values in; null when it carries none or
     * this JVM knows no such zone, which leaves the column in UTC. A name is matched in any letter case, as
     * floci-duck and Trino match it, and shown as the zone database spells it.
     */
    static ZoneId displayZone(String duckType) {
        String zone = ZonedTimestampTypes.zoneOf(duckType.trim());
        if (zone == null) {
            return null;
        }
        try {
            return ZoneId.of(zone);
        } catch (DateTimeException e) {
            Optional<String> known = ZonedTimestampTypes.databaseSpelling(zone);
            if (known.isEmpty()) {
                LOG.debugv(e, "Showing a {0} column in UTC: {1} is not a zone this JVM knows", duckType, zone);
            }
            return known.map(ZoneId::of).orElse(null);
        }
    }

    /** The UTC wall time {@code time}, in DuckDB's form, as the wall time of {@code zone}; null when it cannot be read. */
    private static String atZone(String time, ZoneId zone) {
        int fractionAt = time.indexOf('.');
        String seconds = fractionAt < 0 ? time : time.substring(0, fractionAt);
        try {
            LocalDateTime moved = LocalDateTime.parse(seconds, DUCKDB_SECONDS)
                    .atOffset(ZoneOffset.UTC)
                    .atZoneSameInstant(zone)
                    .toLocalDateTime();
            return DUCKDB_SECONDS.format(moved) + (fractionAt < 0 ? "" : time.substring(fractionAt));
        } catch (DateTimeException e) {
            LOG.debugv(e, "Showing {0} in UTC: the time is out of range in {1}", time, zone);
            return null;
        }
    }

    private String extractBucket(String s3Path) {
        if (s3Path == null || !s3Path.startsWith("s3://")) {
            return null;
        }
        String without = s3Path.substring(5);
        int slash = without.indexOf('/');
        return slash < 0 ? without : without.substring(0, slash);
    }

    private String extractKey(String s3Path) {
        if (s3Path == null || !s3Path.startsWith("s3://")) {
            return "";
        }
        String without = s3Path.substring(5);
        int slash = without.indexOf('/');
        return slash < 0 ? "" : without.substring(slash + 1);
    }

    private ResultSet emptyResultSet() {
        return new ResultSet(List.of(), new ResultSet.ResultSetMetadata(List.of()));
    }
}
