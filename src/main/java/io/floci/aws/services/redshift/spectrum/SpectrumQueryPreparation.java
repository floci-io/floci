package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SqlParameterParser;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.glue.model.Partition;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.proxy.RedshiftRoleAccess;
import io.floci.aws.services.redshift.proxy.S3CopySimulator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@ApplicationScoped
public class SpectrumQueryPreparation {
    private static final Logger LOG = Logger.getLogger(SpectrumQueryPreparation.class);
    private static final String DUPLICATE_SCHEMA = "42P06";
    private static final String UNDEFINED_FUNCTION = "42883";
    private static final String INVALID_SCHEMA_NAME = "3F000";
    /** PostgreSQL's NAMEDATALEN less its terminator. */
    private static final int MAX_IDENTIFIER_BYTES = 63;
    /** Fallback when checking an unqualified DROP FUNCTION without a live backend session. */
    private static final String DEFAULT_FUNCTION_SCHEMA = "public";
    static final String CURRENT_SCHEMA_SQL = "SELECT pg_catalog.current_schema()";
    private static final Pattern JOIN = Pattern.compile("\\bJOIN\\b", Pattern.CASE_INSENSITIVE);
    // Each batch is inserted on its own, so a view that groups or aggregates would keep a partial row per batch.
    private static final Pattern AGGREGATE = Pattern.compile(
            "\\b(?:GROUP\\s+BY|HAVING|DISTINCT)\\b|\\b(?:COUNT|SUM|AVG|MIN|MAX|MEDIAN|LISTAGG|STDDEV\\w*|VAR_\\w+|VARIANCE"
                    + "|BOOL_AND|BOOL_OR|ARRAY_AGG|APPROXIMATE|PERCENTILE_\\w+)\\s*\\(",
            Pattern.CASE_INSENSITIVE);
    private static final DateTimeFormatter MODEL_CREATED_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);
    private final ExternalCatalogRegistry registry;
    private final KinesisSchemaRegistry kinesisSchemas;
    private final MskSchemaRegistry mskSchemas;
    private final FederatedSchemaRegistry federatedSchemas;
    private final ExternalFunctionRegistry functions;
    private final ModelRegistry models;
    private final LambdaUdfEvaluator udfEvaluator;
    private final KinesisStreamingViews views;
    private final MskStreamingViews mskViews;
    private final ExternalTableMaterializer materializer;
    private final FederatedMaterializer federatedMaterializer;
    private final ExternalStatementParser parser;
    private final ExternalGlueCatalog glue;
    private final ExternalMetadataWriter metadata;
    private final ExternalCatalogLocks catalogLocks;
    /** The Region of an account's cluster, by its identifier; null when it isn't known. */
    private final BiFunction<String, String, String> clusterRegion;
    /** The default IAM role ARN of an account's cluster, by its identifier; null when none is associated. */
    private final BiFunction<String, String, String> clusterDefaultIamRole;
    private final IntegrationDatabaseCreator integrationDatabases;
    /** Serialises creating a federated schema with dropping it, by account, cluster, database and schema. */
    private final Map<String, ReentrantLock> federatedSchemaLocks = new ConcurrentHashMap<>();
    /** Serialises CREATE MODEL, DROP MODEL, and DROP SCHEMA with models, by account, cluster, database and schema. */
    private final Map<String, ReentrantLock> modelSchemaLocks = new ConcurrentHashMap<>();
    /** Serialises database renames per account and cluster so concurrent renames cannot interleave with registry moves. */
    private final Map<String, ReentrantLock> databaseRenameLocks = new ConcurrentHashMap<>();
    /** Bumped each time a cluster's runtime is forgotten, so a schema created meanwhile is not bound under it. */
    private final Map<String, Long> runtimeGenerations = new ConcurrentHashMap<>();
    private final Object runtimeFence = new Object();
    /** What to bind once the statement that created each schema has committed, by backend. */
    private final Map<BackendSql, List<Runnable>> pendingBindings = new ConcurrentHashMap<>();

    SpectrumQueryPreparation(ExternalCatalogRegistry registry, ExternalTableMaterializer materializer,
                             ExternalStatementParser parser, ExternalGlueCatalog glue, ExternalMetadataWriter metadata) {
        this(registry, materializer, parser, glue, metadata, new ExternalCatalogLocks());
    }

    SpectrumQueryPreparation(ExternalCatalogRegistry registry, ExternalTableMaterializer materializer,
                             ExternalStatementParser parser, ExternalGlueCatalog glue, ExternalMetadataWriter metadata,
                             ExternalCatalogLocks catalogLocks) {
        this(registry, new KinesisSchemaRegistry(AccountAwareStorageBackend.<KinesisSchemaBinding>inMemory("000000000000")),
                materializer, parser, glue, metadata, catalogLocks, (accountId, clusterIdentifier) -> null);
    }

    @Inject
    public SpectrumQueryPreparation(ExternalCatalogRegistry registry, KinesisSchemaRegistry kinesisSchemas,
                                    MskSchemaRegistry mskSchemas, FederatedSchemaRegistry federatedSchemas,
                                    ExternalFunctionRegistry functions, ModelRegistry models,
                                    LambdaUdfEvaluator udfEvaluator,
                                    ExternalTableMaterializer materializer,
                                    FederatedMaterializer federatedMaterializer,
                                    ExternalStatementParser parser,
                                    ExternalGlueCatalog glue, ExternalMetadataWriter metadata,
                                    ExternalCatalogLocks catalogLocks, KinesisStreamingViews views,
                                    MskStreamingViews mskViews, Instance<RedshiftService> redshift,
                                    Instance<IntegrationDatabaseCreator> integrationDatabases) {
        this(registry, kinesisSchemas, mskSchemas, federatedSchemas, functions, models, udfEvaluator, materializer,
                federatedMaterializer, parser, glue, metadata, catalogLocks, views, mskViews,
                (accountId, clusterIdentifier) -> redshift.get().clusterRegion(accountId, clusterIdentifier).orElse(null),
                (accountId, clusterIdentifier) -> redshift.get().clusterDefaultIamRoleArn(accountId, clusterIdentifier).orElse(null),
                (statement, session, backend) -> integrationDatabases.get().create(statement, session, backend));
    }

    SpectrumQueryPreparation(ExternalCatalogRegistry registry, ExternalTableMaterializer materializer,
                             ExternalStatementParser parser, ExternalGlueCatalog glue, ExternalMetadataWriter metadata,
                             ExternalCatalogLocks catalogLocks, BiFunction<String, String, String> clusterRegion) {
        this(registry, new KinesisSchemaRegistry(AccountAwareStorageBackend.<KinesisSchemaBinding>inMemory("000000000000")),
                materializer, parser, glue, metadata, catalogLocks, clusterRegion);
    }

    SpectrumQueryPreparation(ExternalCatalogRegistry registry, KinesisSchemaRegistry kinesisSchemas,
                             ExternalTableMaterializer materializer, ExternalStatementParser parser,
                             ExternalGlueCatalog glue, ExternalMetadataWriter metadata, ExternalCatalogLocks catalogLocks,
                             BiFunction<String, String, String> clusterRegion) {
        this(registry, kinesisSchemas,
                new MskSchemaRegistry(AccountAwareStorageBackend.<MskSchemaBinding>inMemory("000000000000")),
                inMemoryFunctions(), materializer, parser, glue, metadata, catalogLocks,
                KinesisStreamingViews.inMemory(), clusterRegion);
    }

    SpectrumQueryPreparation(ExternalCatalogRegistry registry, KinesisSchemaRegistry kinesisSchemas,
                             ExternalTableMaterializer materializer, ExternalStatementParser parser,
                             ExternalGlueCatalog glue, ExternalMetadataWriter metadata, ExternalCatalogLocks catalogLocks,
                             KinesisStreamingViews views, BiFunction<String, String, String> clusterRegion) {
        this(registry, kinesisSchemas,
                new MskSchemaRegistry(AccountAwareStorageBackend.<MskSchemaBinding>inMemory("000000000000")),
                inMemoryFunctions(), materializer, parser, glue, metadata, catalogLocks, views, clusterRegion);
    }

    SpectrumQueryPreparation(ExternalCatalogRegistry registry, KinesisSchemaRegistry kinesisSchemas,
                             MskSchemaRegistry mskSchemas, FederatedSchemaRegistry federatedSchemas,
                             ExternalFunctionRegistry functions, ExternalTableMaterializer materializer,
                             ExternalStatementParser parser, ExternalGlueCatalog glue, ExternalMetadataWriter metadata,
                             ExternalCatalogLocks catalogLocks, KinesisStreamingViews views,
                             BiFunction<String, String, String> clusterRegion) {
        this(registry, kinesisSchemas, mskSchemas, federatedSchemas, functions,
                unconfiguredEvaluator(functions), materializer, parser, glue, metadata,
                catalogLocks, views, MskStreamingViews.inMemory(), clusterRegion,
                (statement, session, backend) -> {
                    throw new SpectrumSqlException("0A000", "CREATE DATABASE ... FROM INTEGRATION is not supported");
                });
    }

    private static FederatedSchemaRegistry inMemoryFederatedSchemas() {
        return new FederatedSchemaRegistry(AccountAwareStorageBackend.<FederatedSchemaBinding>inMemory("000000000000"));
    }

    private static ExternalFunctionRegistry inMemoryFunctions() {
        return new ExternalFunctionRegistry(AccountAwareStorageBackend.<ExternalFunctionBinding>inMemory("000000000000"));
    }

    private static ModelRegistry inMemoryModels() {
        return new ModelRegistry(AccountAwareStorageBackend.<ModelBinding>inMemory("000000000000"));
    }

    SpectrumQueryPreparation(ExternalCatalogRegistry registry, KinesisSchemaRegistry kinesisSchemas,
                             MskSchemaRegistry mskSchemas, ExternalFunctionRegistry functions,
                             ExternalTableMaterializer materializer, ExternalStatementParser parser,
                             ExternalGlueCatalog glue, ExternalMetadataWriter metadata, ExternalCatalogLocks catalogLocks,
                             KinesisStreamingViews views, BiFunction<String, String, String> clusterRegion) {
        this(registry, kinesisSchemas, mskSchemas, functions, materializer, parser, glue, metadata, catalogLocks,
                views, MskStreamingViews.inMemory(), clusterRegion);
    }

    SpectrumQueryPreparation(ExternalCatalogRegistry registry, KinesisSchemaRegistry kinesisSchemas,
                             MskSchemaRegistry mskSchemas, ExternalFunctionRegistry functions,
                             ExternalTableMaterializer materializer, ExternalStatementParser parser,
                             ExternalGlueCatalog glue, ExternalMetadataWriter metadata, ExternalCatalogLocks catalogLocks,
                             KinesisStreamingViews views, MskStreamingViews mskViews,
                             BiFunction<String, String, String> clusterRegion) {
        this(registry, kinesisSchemas, mskSchemas, functions,
                unconfiguredEvaluator(functions),
                materializer, parser, glue, metadata, catalogLocks, views, mskViews, clusterRegion);
    }

    private static LambdaUdfEvaluator unconfiguredEvaluator(ExternalFunctionRegistry functions) {
        return new LambdaUdfEvaluator(functions, inMemoryModels(), unconfiguredUdfInvoker(), unconfiguredMlInvoker());
    }

    private static RedshiftMlInvoker unconfiguredMlInvoker() {
        return new RedshiftMlInvoker(null, null, null) {
            @Override
            public List<String> invoke(ModelBinding model, SpectrumSession session, String clusterRegion,
                                       List<List<String>> rows) {
                throw new SpectrumSqlException("XX000", "Redshift ML invoker is not configured");
            }
        };
    }

    private static LambdaUdfInvoker unconfiguredUdfInvoker() {
        return new LambdaUdfInvoker(null, null, null, null) {
            @Override
            public List<String> invoke(ExternalFunctionBinding function, SpectrumSession session, String clusterRegion,
                                       String user, long queryId, List<List<String>> rows) {
                throw new SpectrumSqlException("XX000", "Lambda UDF invoker is not configured");
            }
        };
    }

    SpectrumQueryPreparation(ExternalCatalogRegistry registry, KinesisSchemaRegistry kinesisSchemas,
                             MskSchemaRegistry mskSchemas, ExternalFunctionRegistry functions,
                             LambdaUdfEvaluator udfEvaluator,
                             ExternalTableMaterializer materializer, ExternalStatementParser parser,
                             ExternalGlueCatalog glue, ExternalMetadataWriter metadata, ExternalCatalogLocks catalogLocks,
                             KinesisStreamingViews views, MskStreamingViews mskViews,
                             BiFunction<String, String, String> clusterRegion) {
        this(registry, kinesisSchemas, mskSchemas, inMemoryFederatedSchemas(), functions, udfEvaluator, materializer,
                parser, glue, metadata, catalogLocks, views, mskViews, clusterRegion, (statement, session, backend) -> {
                    throw new SpectrumSqlException("0A000", "CREATE DATABASE ... FROM INTEGRATION is not supported");
                });
    }

    SpectrumQueryPreparation(ExternalCatalogRegistry registry, KinesisSchemaRegistry kinesisSchemas,
                             MskSchemaRegistry mskSchemas, FederatedSchemaRegistry federatedSchemas,
                             ExternalFunctionRegistry functions, LambdaUdfEvaluator udfEvaluator,
                             ExternalTableMaterializer materializer, ExternalStatementParser parser,
                             ExternalGlueCatalog glue, ExternalMetadataWriter metadata, ExternalCatalogLocks catalogLocks,
                             KinesisStreamingViews views, MskStreamingViews mskViews,
                             BiFunction<String, String, String> clusterRegion,
                             IntegrationDatabaseCreator integrationDatabases) {
        this(registry, kinesisSchemas, mskSchemas, federatedSchemas, functions, udfEvaluator, materializer,
                FederatedMaterializer.unconfigured(), parser, glue, metadata, catalogLocks, views,
                mskViews, clusterRegion, integrationDatabases);
    }

    SpectrumQueryPreparation(ExternalCatalogRegistry registry, KinesisSchemaRegistry kinesisSchemas,
                             MskSchemaRegistry mskSchemas, FederatedSchemaRegistry federatedSchemas,
                             ExternalFunctionRegistry functions, LambdaUdfEvaluator udfEvaluator,
                             ExternalTableMaterializer materializer,
                             FederatedMaterializer federatedMaterializer,
                             ExternalStatementParser parser,
                             ExternalGlueCatalog glue, ExternalMetadataWriter metadata, ExternalCatalogLocks catalogLocks,
                             KinesisStreamingViews views, MskStreamingViews mskViews,
                             BiFunction<String, String, String> clusterRegion,
                             IntegrationDatabaseCreator integrationDatabases) {
        this(registry, kinesisSchemas, mskSchemas, federatedSchemas, functions, udfEvaluator.models(), udfEvaluator,
                materializer, federatedMaterializer, parser, glue, metadata, catalogLocks,
                views, mskViews, clusterRegion, (accountId, clusterIdentifier) -> null, integrationDatabases);
    }

    SpectrumQueryPreparation(ExternalCatalogRegistry registry, KinesisSchemaRegistry kinesisSchemas,
                             MskSchemaRegistry mskSchemas, FederatedSchemaRegistry federatedSchemas,
                             ExternalFunctionRegistry functions, ModelRegistry models,
                             LambdaUdfEvaluator udfEvaluator,
                             ExternalTableMaterializer materializer,
                             FederatedMaterializer federatedMaterializer,
                             ExternalStatementParser parser,
                             ExternalGlueCatalog glue, ExternalMetadataWriter metadata, ExternalCatalogLocks catalogLocks,
                             KinesisStreamingViews views, MskStreamingViews mskViews,
                             BiFunction<String, String, String> clusterRegion,
                             BiFunction<String, String, String> clusterDefaultIamRole,
                             IntegrationDatabaseCreator integrationDatabases) {
        this.integrationDatabases = integrationDatabases;
        this.functions = functions;
        this.models = models;
        this.udfEvaluator = Objects.requireNonNull(udfEvaluator, "udfEvaluator must not be null");
        this.views = views;
        this.mskViews = mskViews;
        this.clusterRegion = clusterRegion;
        this.clusterDefaultIamRole = clusterDefaultIamRole;
        this.registry = registry;
        this.kinesisSchemas = kinesisSchemas;
        this.mskSchemas = mskSchemas;
        this.federatedSchemas = federatedSchemas;
        this.materializer = materializer;
        this.federatedMaterializer = Objects.requireNonNull(federatedMaterializer,
                "federatedMaterializer must not be null");
        this.parser = parser;
        this.glue = glue;
        this.metadata = metadata;
        this.catalogLocks = catalogLocks;
    }

    /**
     * The Region whose Glue catalog the session's cluster reads: the cluster's own, as on AWS. Null when the
     * cluster isn't a provisioned one Floci knows, which leaves the Region the call already runs in, such as a
     * Data API request's.
     */
    private String catalogRegion(SpectrumSession session) {
        String clusterIdentifier = session.clusterIdentifier();
        return clusterIdentifier == null ? null : clusterRegion.apply(session.accountId(), clusterIdentifier);
    }

    public boolean prepare(String sql, SpectrumSession session, BackendSql backend) {
        return prepare(sql, session, backend, List.of());
    }

    /**
     * Prepares a statement that has bind parameters. {@code parameters} is the text of each bound value, a null
     * where it is unusable; null {@code parameters} means the statement is only being parsed, with no values yet.
     */
    public boolean prepare(String sql, SpectrumSession session, BackendSql backend, List<String> parameters) {
        return prepare(sql, session, backend, parameters, true);
    }

    /**
     * Prepares Spectrum external tables and DDL without running external function collect passes, used during Extended
     * Query {@code Bind} so UDF preparation runs per portal at {@code Execute} time.
     */
    public boolean prepareTables(String sql, SpectrumSession session, BackendSql backend, List<String> parameters) {
        return prepare(sql, session, backend, parameters, false);
    }

    /**
     * Evaluates Lambda UDF and Redshift ML prediction function calls for a bound Extended Query portal right before
     * {@code Execute}.
     */
    public boolean prepareExternalFunctions(String sql, SpectrumSession session, BackendSql backend,
                                            List<String> parameters, BackendSql.RawParameters rawParameters) {
        try {
            return RequestScopes.callAs(session.accountId(), catalogRegion(session),
                    () -> udfEvaluator.prepare(sql, session, backend, parameters, rawParameters,
                            catalogRegion(session)));
        } catch (AwsException exception) {
            throw toSpectrumSqlException(exception);
        }
    }

    public boolean referencesExternalFunction(String sql, SpectrumSession session) {
        return udfEvaluator.referencesExternalFunction(sql, session);
    }

    public boolean referencesFederatedTable(String sql, SpectrumSession session) {
        if (!ExternalReferenceScanner.hasNoTransactionControl(sql)) {
            return false;
        }
        Map<String, FederatedSchemaBinding> federated = bindingsOf(federatedSchemas, session);
        if (federated.isEmpty()) {
            return false;
        }
        return !ExternalReferenceScanner.scan(sql, federated.keySet()).isEmpty();
    }

    public void resetUdfState(BackendSql backend) {
        udfEvaluator.resetState(backend);
    }

    private boolean prepare(String sql, SpectrumSession session, BackendSql backend, List<String> parameters,
                            boolean includeUdfs) {
        try {
            return RequestScopes.callAs(session.accountId(), catalogRegion(session),
                    () -> prepareInScope(sql, session, backend, parameters, includeUdfs));
        } catch (AwsException exception) {
            throw toSpectrumSqlException(exception);
        }
    }

    private static SpectrumSqlException toSpectrumSqlException(AwsException exception) {
        String state = switch (exception.getErrorCode()) {
            case "AlreadyExistsException" -> "42P07";
            case "EntityNotFoundException" -> "42P01";
            case "ResourceNotFoundException" -> "42P01";
            case "AccessDenied", "AccessDeniedException" -> "42501";
            case "InvalidInputException" -> "42601";
            default -> "58030";
        };
        return new SpectrumSqlException(state, exception.getMessage());
    }

    public boolean referencesExternal(String sql, SpectrumSession session) {
        Set<String> schemas = bindingsOf(registry, session).keySet();
        Set<String> kinesisSchemaNames = bindingsOf(kinesisSchemas, session).keySet();
        Set<String> mskSchemaNames = bindingsOf(mskSchemas, session).keySet();
        Set<String> federatedSchemaNames = bindingsOf(federatedSchemas, session).keySet();
        return !ExternalReferenceScanner.scan(sql, schemas).isEmpty()
                || !ExternalReferenceScanner.scan(sql, kinesisSchemaNames).isEmpty()
                || !ExternalReferenceScanner.scan(sql, mskSchemaNames).isEmpty()
                || !ExternalReferenceScanner.scan(sql, federatedSchemaNames).isEmpty()
                || ExternalReferenceScanner.schemaChangeTarget(sql, federatedSchemaNames).isPresent()
                || !federatedSchemaNames.isEmpty() && (ExternalReferenceScanner.createsUnqualifiedObject(sql)
                        || !ExternalReferenceScanner.unqualifiedTables(sql).isEmpty())
                || ExternalReferenceScanner.writeTarget(sql, externalSchemaNames(schemas, kinesisSchemaNames,
                        mskSchemaNames, federatedSchemaNames)).isPresent()
                || udfEvaluator.referencesExternalFunction(sql, session);
    }

    public boolean needsBackendForDdl(String sql, SpectrumSession session) {
        ExternalStatement statement = parser.parse(sql).orElse(null);
        return statement instanceof ExternalStatement.DropFunction function
                && function.schemaName() == null
                && (functions.hasFunctionNamed(session, function.functionName(), function.argumentTypes())
                || models.hasModelFunctionNamed(session, function.functionName(), function.argumentTypes()));
    }

    public boolean handlesDdl(String sql, SpectrumSession session) {
        return handlesDdl(sql, session, null);
    }

    public boolean handlesDdl(String sql, SpectrumSession session, BackendSql backend) {
        ExternalStatement statement = parser.parse(sql).orElse(null);
        return switch (statement) {
            case ExternalStatement.CreateSchema ignored -> true;
            case ExternalStatement.CreateKinesisSchema ignored -> true;
            case ExternalStatement.CreateMskSchema ignored -> true;
            case ExternalStatement.CreateFederatedSchema ignored -> true;
            case ExternalStatement.CreateFunction ignored -> true;
            case ExternalStatement.CreateModel ignored -> true;
            case ExternalStatement.DropModel ignored -> true;
            case ExternalStatement.ShowModel ignored -> false;
            case ExternalStatement.CreateIntegrationDatabase ignored -> true;
            case ExternalStatement.RenameDatabase rename ->
                    hasDatabaseBindings(session.accountId(), session.clusterKey(), truncatePgIdentifier(rename.from()));
            case ExternalStatement.DropFunction function -> findFunctionToDrop(function, session, backend).isPresent()
                    || findModelByFunction(function, session, backend).isPresent();
            case ExternalStatement.CreateTable table -> session.inTransaction()
                    || bindingsOf(registry, session).containsKey(table.schemaName())
                    || bindingsOf(kinesisSchemas, session).containsKey(table.schemaName())
                    || bindingsOf(mskSchemas, session).containsKey(table.schemaName())
                    || bindingsOf(federatedSchemas, session).containsKey(table.schemaName());
            case ExternalStatement.AddPartitions partitions ->
                    bindingsOf(registry, session).containsKey(partitions.schemaName());
            case ExternalStatement.DropTable table -> bindingsOf(registry, session).containsKey(table.schemaName());
            case ExternalStatement.DropSchema schema -> bindingsOf(registry, session).containsKey(schema.schemaName())
                    || bindingsOf(kinesisSchemas, session).containsKey(schema.schemaName())
                    || bindingsOf(mskSchemas, session).containsKey(schema.schemaName())
                    || bindingsOf(federatedSchemas, session).containsKey(schema.schemaName())
                    || models.hasModelsInSchema(session, schema.schemaName());
            case ExternalStatement.CreateStreamingView view -> streamSource(view.select(), session).isPresent()
                    || !ExternalReferenceScanner.scan(view.select(), bindingsOf(mskSchemas, session).keySet()).isEmpty();
            case ExternalStatement.RefreshView view ->
                    views.find(session, view.viewSchema(), view.viewName()).isPresent()
                            || mskViews.find(session, view.viewSchema(), view.viewName()).isPresent();
            case ExternalStatement.DropView view ->
                    views.find(session, view.viewSchema(), view.viewName()).isPresent()
                            || mskViews.find(session, view.viewSchema(), view.viewName()).isPresent();
            case null -> false;
        };
    }

    public String commandTag(String sql) {
        return switch (parser.parse(sql).orElse(null)) {
            case ExternalStatement.AddPartitions ignored -> "ALTER TABLE";
            case ExternalStatement.DropTable ignored -> "DROP TABLE";
            case ExternalStatement.DropSchema ignored -> "DROP SCHEMA";
            case ExternalStatement.CreateStreamingView ignored -> "CREATE MATERIALIZED VIEW";
            case ExternalStatement.RefreshView ignored -> "REFRESH MATERIALIZED VIEW";
            case ExternalStatement.DropView ignored -> "DROP MATERIALIZED VIEW";
            case ExternalStatement.CreateFunction ignored -> "CREATE FUNCTION";
            case ExternalStatement.DropFunction ignored -> "DROP FUNCTION";
            case ExternalStatement.CreateModel ignored -> "CREATE MODEL";
            case ExternalStatement.DropModel ignored -> "DROP MODEL";
            case ExternalStatement.CreateIntegrationDatabase ignored -> "CREATE DATABASE";
            case ExternalStatement.RenameDatabase ignored -> "ALTER DATABASE";
            case null, default -> "CREATE EXTERNAL";
        };
    }

    private boolean prepareInScope(String sql, SpectrumSession session, BackendSql backend, List<String> parameters,
                                   boolean includeUdfs) {
        Optional<ExternalStatement> statement = parser.parse(sql);
        Map<String, FederatedSchemaBinding> federated = bindingsOf(federatedSchemas, session);
        if (!(statement.orElse(null) instanceof ExternalStatement.DropSchema)) {
            rejectFederatedAccess(sql, statement.orElse(null), federated, backend);
        }
        if (statement.orElse(null) instanceof ExternalStatement.DropSchema schema && !session.inTransaction()
                && dropFederatedSchema(schema, session, backend)) {
            return true;
        }
        if (statement.orElse(null) instanceof ExternalStatement.RenameDatabase rename) {
            String from = truncatePgIdentifier(rename.from());
            String to = truncatePgIdentifier(rename.to());
            ReentrantLock renameLock = databaseRenameLocks.computeIfAbsent(
                    runtimeKey(session.accountId(), session.clusterKey()), ignored -> new ReentrantLock());
            renameLock.lock();
            try {
                if (hasDatabaseBindings(session.accountId(), session.clusterKey(), from)) {
                    rejectTransaction(session);
                    DestinationSnapshot stale = snapshotDestination(session.accountId(), session.clusterKey(), to);
                    backend.execute("ALTER DATABASE " + ExternalTableMaterializer.quote(from) + " RENAME TO "
                            + ExternalTableMaterializer.quote(to));
                    renameDatabaseBindings(session.accountId(), session.clusterKey(), from, to, stale);
                    return true;
                }
            } finally {
                renameLock.unlock();
            }
        }
        if (statement.orElse(null) instanceof ExternalStatement.CreateSchema schema) {
            return createSchema(schema, session, backend);
        }
        if (statement.orElse(null) instanceof ExternalStatement.CreateKinesisSchema schema) {
            return createKinesisSchema(schema, session, backend);
        }
        if (statement.orElse(null) instanceof ExternalStatement.CreateMskSchema schema) {
            return createMskSchema(schema, session, backend);
        }
        if (statement.orElse(null) instanceof ExternalStatement.CreateFederatedSchema schema) {
            return createFederatedSchema(schema, session, backend);
        }
        if (statement.orElse(null) instanceof ExternalStatement.CreateFunction function) {
            return createFunction(function, session, backend);
        }
        if (statement.orElse(null) instanceof ExternalStatement.DropFunction function) {
            return dropFunction(function, session, backend);
        }
        if (statement.orElse(null) instanceof ExternalStatement.CreateModel model) {
            return createModel(model, session, backend);
        }
        if (statement.orElse(null) instanceof ExternalStatement.DropModel model) {
            return dropModel(model, session, backend);
        }
        if (statement.orElse(null) instanceof ExternalStatement.CreateIntegrationDatabase database) {
            if (session.inTransaction()) {
                throw new SpectrumSqlException("25001", "CREATE DATABASE cannot run inside a transaction block");
            }
            integrationDatabases.create(database, session, backend);
            return true;
        }
        Map<String, KinesisSchemaBinding> kinesis = bindingsOf(kinesisSchemas, session);
        Map<String, MskSchemaBinding> msk = bindingsOf(mskSchemas, session);
        if (statement.orElse(null) instanceof ExternalStatement.DropSchema schema
                && kinesis.containsKey(schema.schemaName())) {
            rejectTransaction(session);
            List<KinesisViewBinding> dependents = views.overSchema(session, schema.schemaName());
            dropBoundSchema(schema, kinesis.get(schema.schemaName()), kinesisSchemas,
                    dependents.stream().map(dependent -> StreamingViewSupport.dropSql(dependent.viewSchema(), dependent.viewName(), true, true)).toList(),
                    () -> dependents.forEach(views::unbindIfCurrent), session, backend);
            return true;
        }
        if (statement.orElse(null) instanceof ExternalStatement.DropSchema schema
                && msk.containsKey(schema.schemaName())) {
            rejectTransaction(session);
            // no view may be created between reading the schema's views and dropping it, or its binding would outlive it
            mskViews.exclusivelyOnSchema(session, schema.schemaName(), () -> {
                List<MskViewBinding> dependents = mskViews.overSchema(session, schema.schemaName());
                dropBoundSchema(schema, msk.get(schema.schemaName()), mskSchemas,
                        dependents.stream().map(dependent -> StreamingViewSupport.dropSql(dependent.viewSchema(), dependent.viewName(), true, true)).toList(),
                        () -> dependents.forEach(mskViews::unbindIfCurrent), session, backend);
            });
            return true;
        }
        if (statement.orElse(null) instanceof ExternalStatement.DropSchema schema
                && federated.containsKey(schema.schemaName())) {
            rejectTransaction(session);
            dropBoundSchema(schema, federated.get(schema.schemaName()), federatedSchemas, List.of(), () -> { },
                    session, backend);
            return true;
        }
        if (statement.orElse(null) instanceof ExternalStatement.DropSchema schema
                && models.hasModelsInSchema(session, schema.schemaName())
                && dropSchemaWithModels(schema, session, backend)) {
            return true;
        }
        if (statement.orElse(null) instanceof ExternalStatement.CreateStreamingView view) {
            boolean overKinesis = !ExternalReferenceScanner.scan(view.select(), kinesis.keySet()).isEmpty();
            boolean overMsk = !ExternalReferenceScanner.scan(view.select(), msk.keySet()).isEmpty();
            if (overKinesis && overMsk) {
                throw new SpectrumSqlException("0A000",
                        "A streaming materialized view reads exactly one stream or topic");
            }
            if (overKinesis) {
                createStreamingView(view, kinesis, session, backend);
                return true;
            }
            if (overMsk) {
                createMskStreamingView(view, msk, session, backend);
                return true;
            }
        }
        if (statement.orElse(null) instanceof ExternalStatement.RefreshView refresh) {
            Optional<KinesisViewBinding> view = views.find(session, refresh.viewSchema(), refresh.viewName());
            if (view.isPresent()) {
                refreshStreamingView(view.get(), kinesis, session, backend);
                return true;
            }
            Optional<MskViewBinding> mskView = mskViews.find(session, refresh.viewSchema(), refresh.viewName());
            if (mskView.isPresent()) {
                refreshMskStreamingView(mskView.get(), msk, session, backend);
                return true;
            }
        }
        if (statement.orElse(null) instanceof ExternalStatement.DropView drop) {
            Optional<KinesisViewBinding> view = views.find(session, drop.viewSchema(), drop.viewName());
            if (view.isPresent()) {
                rejectTransaction(session);
                views.drop(view.get(), drop.ifExists(), drop.cascade(), backend);
                return true;
            }
            Optional<MskViewBinding> mskView = mskViews.find(session, drop.viewSchema(), drop.viewName());
            if (mskView.isPresent()) {
                rejectTransaction(session);
                mskViews.drop(mskView.get(), drop.ifExists(), drop.cascade(), backend);
                return true;
            }
        }
        Map<String, ExternalSchemaBinding> bindings = bindingsOf(registry, session);
        if (statement.orElse(null) instanceof ExternalStatement.CreateTable && session.inTransaction()) {
            // Legacy-catalog tables are saved immediately too, so a rollback would leave them behind.
            throw new SpectrumSqlException("25001", "CREATE EXTERNAL TABLE cannot run inside a transaction block");
        }
        if (statement.orElse(null) instanceof ExternalStatement.CreateTable table
                && (kinesis.containsKey(table.schemaName()) || msk.containsKey(table.schemaName()))) {
            throw new SpectrumSqlException("0A000", "CREATE EXTERNAL TABLE is not supported in streaming external schema \""
                    + table.schemaName() + "\"");
        }
        if (statement.orElse(null) instanceof ExternalStatement.CreateTable table && bindings.containsKey(table.schemaName())) {
            ExternalSchemaBinding binding = bindings.get(table.schemaName());
            try (ExternalCatalogLocks.Guard ignored = catalogLocks.write(binding)) {
                requireCurrentBinding(session, binding);
                glue.authorizeStatement(table, binding, session.roleCaller());
                glue.createTable(binding, session.roleCaller(), GlueTableBuilder.toGlueTable(table));
                metadata.refresh(backend, session.roleCaller(), binding);
            }
            return true;
        }
        switch (statement.orElse(null)) {
            case ExternalStatement.AddPartitions partitions when bindings.containsKey(partitions.schemaName()) -> {
                rejectTransaction(session);
                addPartitions(partitions, bindings.get(partitions.schemaName()), session, backend);
                return true;
            }
            case ExternalStatement.DropTable table when bindings.containsKey(table.schemaName()) -> {
                rejectTransaction(session);
                dropTable(table, bindings.get(table.schemaName()), session, backend);
                return true;
            }
            case ExternalStatement.DropSchema schema when bindings.containsKey(schema.schemaName()) -> {
                rejectTransaction(session);
                dropSchema(schema, bindings.get(schema.schemaName()), session, backend);
                return true;
            }
            case null, default -> { }
        }
        // A stream is read through a materialized view, so a plain statement on a relation of the schema is
        // refused rather than left to fail as a missing table in PostgreSQL. The scanner does not tell a stream
        // from any other relation, and Redshift keeps no user tables in such a schema.
        Set<ExternalReferenceScanner.Reference> streams = ExternalReferenceScanner.scan(sql, kinesis.keySet());
        if (!streams.isEmpty()) {
            ExternalReferenceScanner.Reference stream = streams.iterator().next();
            throw new SpectrumSqlException("0A000", "\"" + stream.schema() + "." + stream.table()
                    + "\" is in a Kinesis external schema, whose streams are only read through a streaming materialized view");
        }
        Set<ExternalReferenceScanner.Reference> topics = ExternalReferenceScanner.scan(sql, msk.keySet());
        if (!topics.isEmpty()) {
            ExternalReferenceScanner.Reference topic = topics.iterator().next();
            throw new SpectrumSqlException("0A000", "\"" + topic.schema() + "." + topic.table()
                    + "\" is in an MSK external schema, whose topics are only read through a streaming materialized view");
        }
        Optional<ExternalReferenceScanner.Reference> write = ExternalReferenceScanner.writeTarget(sql,
                externalSchemaNames(bindings.keySet(), kinesis.keySet(), msk.keySet(), federated.keySet()));
        if (write.isPresent()) {
            throw new SpectrumSqlException("0A000", "Writes to external relation \""
                    + write.get().schema() + "." + write.get().table() + "\" are not supported");
        }
        Set<String> refreshed = new HashSet<>();
        for (ExternalReferenceScanner.Reference reference : ExternalReferenceScanner.scan(sql, bindings.keySet())) {
            ExternalSchemaBinding binding = bindings.get(reference.schema());
            try (ExternalCatalogLocks.Guard ignored = catalogLocks.read(binding,
                    session.inTransaction() || !backend.permitsCachePublication())) {
                requireCurrentBinding(session, binding);
                ExternalTableMaterializer.Outcome outcome = materializer.ensureCurrent(backend, session, binding, reference.table(), sql, parameters);
                if (outcome == ExternalTableMaterializer.Outcome.NOT_EXTERNAL) {
                    throw new SpectrumSqlException("42P01", "external relation \"" + reference.schema()
                            + "." + reference.table() + "\" does not exist");
                }
                if (outcome == ExternalTableMaterializer.Outcome.LOADED && refreshed.add(binding.schemaName())) {
                    metadata.refresh(backend, session.roleCaller(), binding);
                }
            }
        }
        materializeFederated(sql, federated, session, backend);
        if (includeUdfs) {
            udfEvaluator.prepare(sql, session, backend, parameters, catalogRegion(session));
        }
        return false;
    }

    private void materializeFederated(String sql, Map<String, FederatedSchemaBinding> federated,
                                      SpectrumSession session, BackendSql backend) {
        if (federated.isEmpty()) {
            return;
        }
        Map<String, Set<String>> tablesBySchema = new LinkedHashMap<>();
        for (ExternalReferenceScanner.Reference reference : ExternalReferenceScanner.scan(sql, federated.keySet())) {
            tablesBySchema.computeIfAbsent(reference.schema(), ignored -> new LinkedHashSet<>())
                    .add(reference.table());
        }
        for (Map.Entry<String, Set<String>> entry : tablesBySchema.entrySet()) {
            FederatedSchemaBinding binding = federated.get(entry.getKey());
            federatedMaterializer.materialize(backend, session, binding, entry.getValue(), catalogRegion(session));
        }
    }

    /**
     * A federated schema is read only; unqualified search_path access is also refused here.
     * This runs before any statement is dispatched, so no handled statement can put an object in the schema.
     */
    private static void rejectFederatedAccess(String sql, ExternalStatement statement,
                                              Map<String, FederatedSchemaBinding> federated,
                                              BackendSql backend) {
        if (federated.isEmpty()) {
            return;
        }
        Optional<ExternalReferenceScanner.Reference> change =
                ExternalReferenceScanner.schemaChangeTarget(sql, federated.keySet())
                        .or(() -> ExternalReferenceScanner.writeTarget(sql, federated.keySet()));
        if (change.isPresent()) {
            throw new SpectrumSqlException("0A000", "\"" + change.get().schema()
                    + "\" is a federated external schema, which is read only");
        }
        if (statement instanceof ExternalStatement.CreateStreamingView view) {
            Set<ExternalReferenceScanner.Reference> viewRefs =
                    ExternalReferenceScanner.scan(view.select(), federated.keySet());
            if (!viewRefs.isEmpty()) {
                ExternalReferenceScanner.Reference ref = viewRefs.iterator().next();
                throw new SpectrumSqlException("0A000", "\"" + ref.schema() + "." + ref.table()
                        + "\" is in a federated " + federated.get(ref.schema()).engine().displayName()
                        + " external schema, which cannot be used in a streaming materialized view");
            }
        }
        Set<ExternalReferenceScanner.Reference> tables = ExternalReferenceScanner.scan(sql, federated.keySet());
        if (ExternalReferenceScanner.createsView(sql) && !tables.isEmpty()) {
            ExternalReferenceScanner.Reference ref = tables.iterator().next();
            throw new SpectrumSqlException("0A000", "\"" + ref.schema() + "." + ref.table()
                    + "\" is in a federated " + federated.get(ref.schema()).engine().displayName()
                    + " external schema, which cannot be used in a view");
        }
        boolean createsUnqualified = ExternalReferenceScanner.createsUnqualifiedObject(sql);
        Set<String> unqualified = ExternalReferenceScanner.unqualifiedTables(sql);
        if (!createsUnqualified && unqualified.isEmpty()) {
            return;
        }
        Optional<String> resolved = backend.queryString(
                federatedSearchPathSql(createsUnqualified, unqualified, federated.keySet()));
        if (resolved.isPresent()) {
            throw new SpectrumSqlException("0A000", "\"" + resolved.get() + "\" is a federated external schema, "
                    + "which is read only and cannot be queried yet, and the search_path resolves an unqualified "
                    + "name of the statement to it");
        }
    }

    /**
     * The federated schema an unqualified name of the statement would land in, if any: the current schema when
     * the statement creates an object, or a federated schema on the search_path when a relation it names does not
     * resolve to a local one. A name that resolves locally is left to PostgreSQL.
     */
    static String federatedSearchPathSql(boolean createsUnqualified, Set<String> unqualifiedTables,
                                         Set<String> federatedSchemas) {
        String schemas = textArray(federatedSchemas);
        List<String> checks = new ArrayList<>();
        if (createsUnqualified) {
            checks.add("SELECT pg_catalog.current_schema()::text AS schema_name "
                    + "WHERE pg_catalog.current_schema()::text = ANY(" + schemas + ")");
        }
        if (!unqualifiedTables.isEmpty()) {
            checks.add("SELECT s::text AS schema_name FROM pg_catalog.unnest(pg_catalog.current_schemas(false)) AS s "
                    + "WHERE s::text = ANY(" + schemas + ") AND EXISTS (SELECT 1 FROM pg_catalog.unnest("
                    + textArray(unqualifiedTables) + ") AS n "
                    + "WHERE pg_catalog.to_regclass(pg_catalog.quote_ident(n)) IS NULL "
                    + "OR EXISTS (SELECT 1 FROM pg_catalog.pg_class c "
                    + "JOIN pg_catalog.pg_namespace ns ON ns.oid = c.relnamespace "
                    + "WHERE c.oid = pg_catalog.to_regclass(pg_catalog.quote_ident(n)) "
                    + "AND ns.nspname = ANY(" + schemas + ")))");
        }
        return "SELECT schema_name FROM (" + String.join(" UNION ALL ", checks) + ") AS hits LIMIT 1";
    }

    private static String textArray(Set<String> values) {
        List<String> literals = new ArrayList<>();
        for (String value : values) {
            literals.add(PostgresWire.quoteLiteral(value));
        }
        return "ARRAY[" + String.join(", ", literals) + "]::text[]";
    }

    private static Set<String> externalSchemaNames(Set<String> glueSchemas, Set<String> kinesisSchemas,
                                                   Set<String> mskSchemas, Set<String> federatedSchemas) {
        Set<String> names = new HashSet<>(glueSchemas);
        names.addAll(kinesisSchemas);
        names.addAll(mskSchemas);
        names.addAll(federatedSchemas);
        return names;
    }

    private static void rejectTransaction(SpectrumSession session) {
        if (session.inTransaction()) {
            throw new SpectrumSqlException("25001", "External catalog changes cannot run inside a transaction block");
        }
    }

    private void addPartitions(ExternalStatement.AddPartitions statement, ExternalSchemaBinding binding,
                               SpectrumSession session, BackendSql backend) {
        try (ExternalCatalogLocks.Guard ignored = catalogLocks.write(binding)) {
            requireCurrentBinding(session, binding);
            addPartitionsLocked(statement, binding, session, backend);
        }
    }

    private void addPartitionsLocked(ExternalStatement.AddPartitions statement, ExternalSchemaBinding binding,
                                     SpectrumSession session, BackendSql backend) {
        glue.authorizeStatement(statement, binding, session.roleCaller());
        Table table = glue.getTable(binding, session.roleCaller(), statement.tableName());
        if (table.getPartitionKeys() == null || table.getPartitionKeys().isEmpty()) {
            throw new SpectrumSqlException("22023", "External table has no partition keys");
        }
        List<Partition> requested = statement.partitions().stream()
                .map(spec -> GlueTableBuilder.toGluePartition(table, spec)).toList();
        Set<List<String>> values = new HashSet<>();
        List<Partition> registered = glue.unchecked(binding,
                catalog -> catalog.getPartitions(binding.glueDatabase(), statement.tableName()));
        for (Partition partition : registered) {
            values.add(partition.getValues());
        }
        List<Partition> additions = new ArrayList<>();
        for (Partition partition : requested) {
            if (values.add(partition.getValues())) {
                additions.add(partition);
            } else if (!statement.ifNotExists()) {
                throw new SpectrumSqlException("42710", "Partition already exists: " + partition.getValues());
            }
        }
        requireSchemaOwner(backend, binding.schemaName());
        List<Partition> created = new ArrayList<>();
        try {
            for (Partition partition : additions) {
                glue.unchecked(binding, catalog -> {
                    catalog.createPartition(binding.glueDatabase(), statement.tableName(), partition);
                    return null;
                });
                created.add(partition);
            }
            metadata.refresh(backend, session.roleCaller(), binding);
        } catch (RuntimeException failure) {
            for (Partition partition : created.reversed()) {
                try {
                    glue.unchecked(binding, catalog -> {
                        catalog.deletePartition(binding.glueDatabase(), statement.tableName(), partition.getValues());
                        return null;
                    });
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                    LOG.warnv(cleanupFailure, "Unable to undo partition {0} of {1}.{2}",
                            partition.getValues(), binding.glueDatabase(), statement.tableName());
                }
            }
            throw failure;
        } finally {
            materializer.invalidateTable(session.clusterKey(), session.databaseName(), binding.schemaName(), statement.tableName());
        }
    }

    private void dropTable(ExternalStatement.DropTable statement, ExternalSchemaBinding binding,
                           SpectrumSession session, BackendSql backend) {
        try (ExternalCatalogLocks.Guard ignored = catalogLocks.write(binding)) {
            requireCurrentBinding(session, binding);
            dropTableLocked(statement, binding, session, backend);
        }
    }

    private void dropTableLocked(ExternalStatement.DropTable statement, ExternalSchemaBinding binding,
                                 SpectrumSession session, BackendSql backend) {
        glue.authorizeStatement(statement, binding, session.roleCaller());
        boolean exists = true;
        try {
            glue.getTable(binding, session.roleCaller(), statement.tableName());
        } catch (AwsException exception) {
            if (!statement.ifExists() || !"EntityNotFoundException".equals(exception.getErrorCode())) {
                throw exception;
            }
            exists = false;
        }
        requireSchemaOwner(backend, binding.schemaName());
        // Cold tables have no PostgreSQL relation. Check any cached relation's dependencies before deleting Glue metadata.
        backend.execute("DROP TABLE IF EXISTS " + ExternalTableMaterializer.quote(binding.schemaName()) + "."
                + ExternalTableMaterializer.quote(statement.tableName()) + (statement.cascade() ? " CASCADE" : " RESTRICT"));
        materializer.forget(session.clusterKey(), session.databaseName(), binding.schemaName(), statement.tableName());
        if (exists) {
            glue.unchecked(binding, catalog -> {
                catalog.deleteTable(binding.glueDatabase(), statement.tableName());
                return null;
            });
        }
        metadata.refresh(backend, session.roleCaller(), binding);
    }

    private void dropSchema(ExternalStatement.DropSchema statement, ExternalSchemaBinding binding,
                            SpectrumSession session, BackendSql backend) {
        try (ExternalCatalogLocks.Guard ignored = catalogLocks.write(binding)) {
            requireCurrentBinding(session, binding);
            requireSchemaOwner(backend, binding.schemaName());
            if (!statement.cascade() && hasGlueTables(binding)) {
                throw new SpectrumSqlException("2BP01", "Cannot drop external schema because it contains external tables");
            }
            // One implicit PostgreSQL transaction keeps the local schema and its SVV metadata in sync.
            backend.execute("DROP SCHEMA " + (statement.ifExists() ? "IF EXISTS " : "")
                    + ExternalTableMaterializer.quote(binding.schemaName()) + (statement.cascade() ? " CASCADE" : " RESTRICT")
                    + "; " + metadata.purgeSql(binding.schemaName()));
            registry.unbind(session.accountId(), session.clusterKey(), session.databaseName(), binding.schemaName());
            materializer.forgetSchema(session.clusterKey(), session.databaseName(), binding.schemaName());
        }
    }

    private boolean hasGlueTables(ExternalSchemaBinding binding) {
        try {
            return !glue.unchecked(binding, catalog -> catalog.getTables(binding.glueDatabase())).isEmpty();
        } catch (AwsException exception) {
            if (!"EntityNotFoundException".equals(exception.getErrorCode())) {
                throw exception;
            }
            return false;
        }
    }

    private void requireCurrentBinding(SpectrumSession session, ExternalSchemaBinding binding) {
        if (!binding.equals(bindingsOf(registry, session).get(binding.schemaName()))) {
            throw new SpectrumSqlException("42P01", "External schema binding changed; retry the statement");
        }
    }

    private static void requireSchemaOwner(BackendSql backend, String schemaName) {
        String body = "BEGIN IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_namespace n WHERE n.nspname = "
                + PostgresWire.quoteLiteral(schemaName) + " AND pg_catalog.pg_has_role(current_user, n.nspowner, 'USAGE')) THEN "
                + "RAISE EXCEPTION 'Must be owner of external schema' USING ERRCODE = '42501'; END IF; END";
        backend.execute("DO " + PostgresWire.quoteLiteral(body));
    }

    private boolean createSchema(ExternalStatement.CreateSchema schema, SpectrumSession session, BackendSql backend) {
        if (session.inTransaction()) {
            throw new SpectrumSqlException("0A000", "CREATE EXTERNAL SCHEMA inside a transaction is not supported");
        }
        requireBackendIdentifier(schema.schemaName());
        if (schemaExists(session, schema.schemaName())) {
            return existingSchemaOutcome(schema.schemaName(), schema.ifNotExists());
        }
        requireRoleChain(schema.iamRoleArn());
        if (schema.catalogRoleArn() != null) {
            requireRoleChain(schema.catalogRoleArn());
        }
        ExternalSchemaBinding binding = new ExternalSchemaBinding(session.accountId(), session.clusterKey(),
                session.databaseName(), schema.schemaName(), schema.glueDatabase(), schema.iamRoleArn(),
                schema.catalogRoleArn());
        glue.authorizeStatement(schema, binding, session.roleCaller());
        try {
            glue.getDatabase(binding, session.roleCaller());
        } catch (AwsException exception) {
            if (!"EntityNotFoundException".equals(exception.getErrorCode())) {
                throw exception;
            }
            if (!schema.createDatabaseIfNotExists()) {
                if (schema.catalogRoleArn() != null || !binding.catalogAccountId().equals(session.accountId())) {
                    throw new SpectrumSqlException("42P01", "Database " + schema.glueDatabase()
                            + " does not exist in the Data Catalog of account " + binding.catalogAccountId());
                }
                // Preserve the legacy catalog path for schemas without a Glue database.
                return false;
            }
            glue.createDatabase(binding, session.roleCaller());
        }
        createBoundSchema(backend, schema.schemaName(), schema.ifNotExists(),
                () -> metadata.refresh(backend, session.roleCaller(), binding), () -> registry.bind(binding));
        return true;
    }

    private static void requireRoleChain(String roles) {
        try {
            RedshiftRoleAccess.RoleChain.parse(roles);
        } catch (S3CopySimulator.S3TransferException exception) {
            throw new SpectrumSqlException(exception.sqlState(), exception.getMessage());
        }
    }

    private boolean createKinesisSchema(ExternalStatement.CreateKinesisSchema schema, SpectrumSession session,
                                        BackendSql backend) {
        if (session.inTransaction()) {
            throw new SpectrumSqlException("0A000", "CREATE EXTERNAL SCHEMA inside a transaction is not supported");
        }
        requireBackendIdentifier(schema.schemaName());
        if (schemaExists(session, schema.schemaName())) {
            return existingSchemaOutcome(schema.schemaName(), schema.ifNotExists());
        }
        KinesisSchemaBinding binding = new KinesisSchemaBinding(session.accountId(), session.clusterKey(),
                session.databaseName(), schema.schemaName(), schema.region(), schema.iamRoleArn());
        createBoundSchema(backend, schema.schemaName(), schema.ifNotExists(),
                () -> metadata.refreshKinesis(backend, binding), () -> kinesisSchemas.bind(binding));
        return true;
    }

    private boolean createMskSchema(ExternalStatement.CreateMskSchema schema, SpectrumSession session,
                                    BackendSql backend) {
        if (session.inTransaction()) {
            throw new SpectrumSqlException("0A000", "CREATE EXTERNAL SCHEMA inside a transaction is not supported");
        }
        requireBackendIdentifier(schema.schemaName());
        if (schemaExists(session, schema.schemaName())) {
            return existingSchemaOutcome(schema.schemaName(), schema.ifNotExists());
        }
        MskSchemaBinding binding = new MskSchemaBinding(session.accountId(), session.clusterKey(),
                session.databaseName(), schema.schemaName(), schema.iamRoleArn(),
                schema.authentication(), schema.clusterArn());
        createBoundSchema(backend, schema.schemaName(), schema.ifNotExists(),
                () -> metadata.refreshMsk(backend, binding), () -> mskSchemas.bind(binding));
        return true;
    }

    private boolean createFederatedSchema(ExternalStatement.CreateFederatedSchema schema, SpectrumSession session,
                                          BackendSql backend) {
        if (session.inTransaction()) {
            throw new SpectrumSqlException("0A000", "CREATE EXTERNAL SCHEMA inside a transaction is not supported");
        }
        requireBackendIdentifier(schema.schemaName());
        ReentrantLock lock = federatedSchemaLock(session, schema.schemaName());
        lock.lock();
        try {
            forgetStaleFederatedSchema(session, schema.schemaName(), backend);
            if (schemaExists(session, schema.schemaName())) {
                return existingSchemaOutcome(schema.schemaName(), schema.ifNotExists());
            }
            long generation = runtimeGeneration(session.accountId(), session.clusterKey());
            FederatedSchemaBinding binding = new FederatedSchemaBinding(session.accountId(), session.clusterKey(),
                    session.databaseName(), schema.schemaName(), schema.engine(), schema.database(),
                    schema.federatedSchema(), schema.uri(), schema.port(), schema.iamRoleArn(), schema.secretArn());
            createBoundSchema(backend, schema.schemaName(), schema.ifNotExists(),
                    () -> metadata.refreshFederated(backend, binding),
                    () -> bindUnlessForgotten(binding, generation));
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Drops a federated schema while no create of the same name runs, so a drop that comes while the schema is
     * being created sees its binding. False when no federated schema has the name.
     */
    private boolean dropFederatedSchema(ExternalStatement.DropSchema schema, SpectrumSession session,
                                        BackendSql backend) {
        ReentrantLock lock = federatedSchemaLock(session, schema.schemaName());
        lock.lock();
        try {
            Optional<FederatedSchemaBinding> binding = federatedSchemas.find(session.accountId(),
                    session.clusterKey(), session.databaseName(), schema.schemaName());
            if (binding.isEmpty()) {
                return false;
            }
            List<String> preDropTables = schema.cascade()
                    ? List.of()
                    : federatedMaterializer.dropTableStatements(
                            session.clusterKey(), session.databaseName(), binding.get().schemaName());
            dropBoundSchema(schema, binding.get(), federatedSchemas, preDropTables, List.of(), () -> { },
                    session, backend);
            federatedMaterializer.forgetSchema(session.clusterKey(), session.databaseName(),
                    binding.get().schemaName());
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * A plain {@code DROP SCHEMA} that reached PostgreSQL before the create published its binding leaves the
     * binding without a schema; it is forgotten here so the name can be used again.
     */
    private void forgetStaleFederatedSchema(SpectrumSession session, String schemaName, BackendSql backend) {
        Optional<FederatedSchemaBinding> binding = federatedSchemas.find(session.accountId(), session.clusterKey(),
                session.databaseName(), schemaName);
        if (binding.isEmpty() || backend.queryString(namespaceExistsSql(schemaName)).isPresent()) {
            return;
        }
        LOG.infov("Forgetting federated schema {0}, whose local schema no longer exists", schemaName);
        metadata.purge(backend, schemaName);
        federatedSchemas.unbind(session.accountId(), session.clusterKey(), session.databaseName(), schemaName);
        federatedMaterializer.forgetSchema(session.clusterKey(), session.databaseName(), schemaName);
    }

    static String namespaceExistsSql(String schemaName) {
        return "SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = " + PostgresWire.quoteLiteral(schemaName);
    }

    private void bindUnlessForgotten(FederatedSchemaBinding binding, long generation) {
        synchronized (runtimeFence) {
            if (runtimeGeneration(binding.accountId(), binding.clusterKey()) != generation) {
                LOG.infov("Not binding federated schema {0}: its cluster was removed while it was created",
                        binding.schemaName());
                return;
            }
            federatedSchemas.bind(binding);
        }
    }

    private long runtimeGeneration(String accountId, String clusterKey) {
        return runtimeGenerations.getOrDefault(runtimeKey(accountId, clusterKey), 0L);
    }

    private static String runtimeKey(String accountId, String clusterKey) {
        return accountId + '\u0000' + clusterKey;
    }

    private ReentrantLock federatedSchemaLock(SpectrumSession session, String schemaName) {
        String key = runtimeKey(session.accountId(), session.clusterKey()) + '\u0000' + session.databaseName()
                + '\u0000' + schemaName;
        return federatedSchemaLocks.computeIfAbsent(key, ignored -> new ReentrantLock());
    }

    /**
     * Creates the plpgsql stub function the backend holds and remembers what the statement declared.
     */
    private boolean createFunction(ExternalStatement.CreateFunction function, SpectrumSession session,
                                   BackendSql backend) {
        rejectTransaction(session);
        String schema = function.schemaName() != null ? function.schemaName() : currentSchema(backend);
        ExternalFunctionBinding binding = new ExternalFunctionBinding(session.accountId(), session.clusterKey(),
                session.databaseName(), schema, function.functionName(), function.argumentTypes(),
                function.returnType(), function.volatility(), function.lambdaFunction(), function.iamRoleArn(),
                function.retryTimeoutMillis(), function.maxBatchRows(), function.maxBatchSizeBytes());
        // OR REPLACE only replaces a function this registry made: any other function of the signature is an
        // ordinary one that a stub must not overwrite, so it is created plainly and the backend refuses it (42723).
        // The backend still decides whether the return type differs on a replace (42P13).
        boolean replace = function.orReplace() && functions.findFunction(session, schema, function.functionName(),
                function.argumentTypes()).isPresent();
        backend.execute(LambdaUdfEvaluator.stubSql(function, schema, replace));
        try {
            functions.replace(binding);
        } catch (RuntimeException exception) {
            if (!replace) {
                try {
                    backend.execute(dropStubSql(schema, function.functionName(), function.argumentTypes(), false, false));
                } catch (RuntimeException cleanupFailure) {
                    LOG.warnv(cleanupFailure, "Could not clean up failed external function {0}", function.functionName());
                }
            }
            throw exception;
        }
        return true;
    }

    private boolean dropFunction(ExternalStatement.DropFunction function, SpectrumSession session, BackendSql backend) {
        Optional<ModelBinding> ownedByModel = findModelByFunction(function, session, backend);
        if (ownedByModel.isPresent()) {
            throw new SpectrumSqlException("0A000", "Cannot drop function \"" + ownedByModel.get().schemaName()
                    + "." + function.functionName() + "\" because it is associated with a model; use DROP MODEL instead");
        }
        Optional<ExternalFunctionBinding> binding = findFunctionToDrop(function, session, backend);
        if (binding.isEmpty()) {
            return false;
        }
        rejectTransaction(session);
        String schema = binding.get().schemaName();
        try {
            backend.execute(dropStubSql(schema, function.functionName(), function.argumentTypes(),
                    function.ifExists(), function.cascade()));
        } catch (SpectrumReadException exception) {
            // The stub went with its schema, so the binding describes nothing and must not outlive the failure.
            if (UNDEFINED_FUNCTION.equals(exception.sqlState())) {
                functions.unbindFunction(binding.get());
            }
            throw exception;
        }
        functions.unbindFunction(binding.get());
        return true;
    }

    private ReentrantLock modelSchemaLock(SpectrumSession session, String schemaName) {
        String key = runtimeKey(session.accountId(), session.clusterKey()) + '\u0000' + session.databaseName()
                + '\u0000' + schemaName;
        return modelSchemaLocks.computeIfAbsent(key, ignored -> new ReentrantLock());
    }

    private boolean dropSchemaWithModels(ExternalStatement.DropSchema schema, SpectrumSession session,
                                         BackendSql backend) {
        ReentrantLock lock = modelSchemaLock(session, schema.schemaName());
        lock.lock();
        try {
            List<ModelBinding> schemaModels = models.modelsInSchema(session, schema.schemaName());
            if (schemaModels.isEmpty()) {
                return false;
            }
            rejectTransaction(session);
            String dropSql = "DROP SCHEMA " + (schema.ifExists() ? "IF EXISTS " : "")
                    + ExternalTableMaterializer.quote(schema.schemaName())
                    + (schema.cascade() ? " CASCADE" : " RESTRICT");
            backend.execute(dropSql + "; " + metadata.deleteMlModelsInSchemaSql(schema.schemaName()));
            schemaModels.forEach(models::unbindModel);
            return true;
        } finally {
            lock.unlock();
        }
    }

    private boolean createModel(ExternalStatement.CreateModel model, SpectrumSession session, BackendSql backend) {
        rejectTransaction(session);
        String schema = model.schemaName() != null ? model.schemaName() : currentSchema(backend);
        ReentrantLock lock = modelSchemaLock(session, schema);
        lock.lock();
        try {
            String iamRoleArn = model.iamRoleArn();
            if (model.defaultIamRole()) {
                iamRoleArn = clusterDefaultIamRole.apply(session.accountId(), session.clusterIdentifier());
                if (iamRoleArn == null || iamRoleArn.isBlank()) {
                    throw new SpectrumSqlException("22023", "No default IAM role is associated with the cluster");
                }
            }
            if (models.findModel(session, schema, model.modelName()).isPresent()) {
                throw new SpectrumSqlException("42710",
                        "Model \"" + schema + "." + model.modelName() + "\" already exists");
            }
            if (functions.findFunction(session, schema, model.functionName(), model.argumentTypes()).isPresent()
                    || models.findByFunction(session, schema, model.functionName(), model.argumentTypes()).isPresent()) {
                throw new SpectrumSqlException("42723",
                        "Function \"" + schema + "." + model.functionName()
                                + "\" with the same argument types already exists");
            }
            String owner = backend.queryString(LambdaUdfEvaluator.CURRENT_USER_SQL).orElse("admin");
            String createdAt = MODEL_CREATED_FORMAT.format(Instant.now());
            ModelBinding binding = new ModelBinding(session.accountId(), session.clusterKey(), session.databaseName(),
                    schema, model.modelName(), model.functionName(), model.argumentTypes(), model.returnType(),
                    model.endpointName(), model.endpointModelName(), iamRoleArn, model.maxBatchRows(), owner,
                    createdAt);
            backend.execute(LambdaUdfEvaluator.stubSql(schema, model.functionName(), model.argumentTypes(),
                    model.returnType(), false) + "; " + metadata.upsertMlModelSql(binding));
            try {
                models.bind(binding);
            } catch (RuntimeException exception) {
                try {
                    backend.execute(dropStubSql(schema, model.functionName(), model.argumentTypes(), true, false)
                            + "; " + metadata.deleteMlModelSql(schema, model.modelName()));
                } catch (RuntimeException cleanupFailure) {
                    exception.addSuppressed(cleanupFailure);
                    LOG.warnv(cleanupFailure, "Could not clean up failed model function {0}", model.functionName());
                }
                throw exception;
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    private boolean dropModel(ExternalStatement.DropModel model, SpectrumSession session, BackendSql backend) {
        rejectTransaction(session);
        String schema = model.schemaName() != null ? model.schemaName() : currentSchema(backend);
        ReentrantLock lock = modelSchemaLock(session, schema);
        lock.lock();
        try {
            Optional<ModelBinding> existing = models.findModel(session, schema, model.modelName());
            if (existing.isEmpty()) {
                if (model.ifExists()) {
                    return true;
                }
                throw new SpectrumSqlException("42704",
                        "Model \"" + schema + "." + model.modelName() + "\" does not exist");
            }
            ModelBinding binding = existing.get();
            backend.execute(dropStubSql(schema, binding.functionName(), binding.argumentTypes(), true, false)
                    + "; " + metadata.deleteMlModelSql(schema, binding.modelName()));
            models.unbindModel(binding);
            return true;
        } finally {
            lock.unlock();
        }
    }

    private Optional<ModelBinding> findModelByFunction(ExternalStatement.DropFunction function,
                                                       SpectrumSession session, BackendSql backend) {
        if (function.schemaName() != null) {
            return models.findByFunction(session, function.schemaName(), function.functionName(),
                    function.argumentTypes());
        }
        if (!models.hasModelFunctionNamed(session, function.functionName(), function.argumentTypes())) {
            return Optional.empty();
        }
        if (backend == null) {
            return models.findByFunction(session, DEFAULT_FUNCTION_SCHEMA, function.functionName(),
                    function.argumentTypes());
        }
        Optional<String> resolved = backend.queryString(resolveFunctionSchemaSql(
                function.functionName(), function.argumentTypes()));
        if (resolved.isPresent()) {
            return models.findByFunction(session, resolved.get(), function.functionName(), function.argumentTypes());
        }
        return models.findByFunction(session, currentSchema(backend), function.functionName(),
                function.argumentTypes());
    }

    /** Whether {@code sql} is a {@code SHOW MODEL} statement that {@link #rewriteShowModel} translates. */
    public boolean isShowModel(String sql) {
        return parser.parse(sql).orElse(null) instanceof ExternalStatement.ShowModel;
    }

    /**
     * Rewrites {@code SHOW MODEL ALL} or {@code SHOW MODEL <name>} to a {@code SELECT} returning Redshift-shaped
     * metadata rows. Returns empty when {@code sql} is not a {@code SHOW MODEL} statement.
     */
    public Optional<String> rewriteShowModel(String sql, SpectrumSession session, BackendSql backend) {
        ExternalStatement statement = parser.parse(sql).orElse(null);
        if (!(statement instanceof ExternalStatement.ShowModel show)) {
            return Optional.empty();
        }
        if (show.all()) {
            List<ModelBinding> all = new ArrayList<>(models.list(session.accountId(), session.clusterKey(),
                    session.databaseName()));
            if (!all.isEmpty() && backend != null) {
                Set<String> schemas = new LinkedHashSet<>();
                for (ModelBinding m : all) {
                    schemas.add(m.schemaName());
                }
                Set<String> accessible = accessibleSchemas(backend, schemas);
                all.removeIf(m -> !accessible.contains(m.schemaName()));
            }
            all.sort(Comparator.comparing(ModelBinding::schemaName).thenComparing(ModelBinding::modelName));
            if (all.isEmpty()) {
                return Optional.of("SELECT ''::text AS \"Schema Name\", ''::text AS \"Model Name\" WHERE false");
            }
            List<String[]> rows = new ArrayList<>(all.size());
            for (ModelBinding m : all) {
                rows.add(new String[]{m.schemaName(), m.modelName()});
            }
            return Optional.of(twoColumnValuesSelect("Schema Name", "Model Name", rows));
        }
        String schema = show.schemaName() != null ? show.schemaName() : currentSchema(backend);
        Optional<String> usage = backend != null ? schemaUsagePrivilege(backend, schema) : Optional.empty();
        if (usage.isPresent() && "f".equals(usage.get())) {
            throw new SpectrumSqlException("42501", "permission denied for schema " + schema);
        }
        ModelBinding model = models.findModel(session, schema, show.modelName())
                .orElseThrow(() -> new SpectrumSqlException("42704",
                        "Model \"" + schema + "." + show.modelName() + "\" does not exist"));
        if (backend != null && usage.isEmpty()) {
            throw new SpectrumSqlException("42704",
                    "Model \"" + schema + "." + show.modelName() + "\" does not exist");
        }
        if (backend != null && !"t".equals(usage.orElse(null))) {
            throw new SpectrumSqlException("42501", "permission denied for schema " + schema);
        }
        String sageMakerEndpoint = model.endpointModelName() == null
                ? model.endpointName()
                : model.endpointName() + ":" + model.endpointModelName();
        List<String[]> rows = List.of(
                new String[]{"Model Name", model.modelName()},
                new String[]{"Schema Name", model.schemaName()},
                new String[]{"Owner", model.owner()},
                new String[]{"Creation Time", model.createdAt()},
                new String[]{"Model State", "READY"},
                new String[]{"Model Type", "byom"},
                new String[]{"Function Name", model.functionName()},
                new String[]{"Function Parameter Types", String.join(" ", model.argumentTypes())},
                new String[]{"Returns", model.returnType()},
                new String[]{"Inference Type", "Remote"},
                new String[]{"SageMaker Endpoint", sageMakerEndpoint},
                new String[]{"IAM Role", model.iamRoleArn()},
                new String[]{"Max Batch Rows", String.valueOf(model.maxBatchRows())});
        return Optional.of(twoColumnValuesSelect("Key", "Value", rows));
    }

    private static Set<String> accessibleSchemas(BackendSql backend, Set<String> schemas) {
        String inList = schemas.stream()
                .map(PostgresWire::quoteLiteral)
                .collect(Collectors.joining(", "));
        String sql = "SELECT n.nspname FROM pg_catalog.pg_namespace n WHERE n.nspname IN (" + inList
                + ") AND pg_catalog.has_schema_privilege(n.oid, 'USAGE')";
        Set<String> accessible = new HashSet<>();
        for (List<String> row : backend.queryRows(sql)) {
            if (!row.isEmpty() && row.get(0) != null) {
                accessible.add(row.get(0));
            }
        }
        return accessible;
    }

    private static Optional<String> schemaUsagePrivilege(BackendSql backend, String schema) {
        return backend.queryString(
                "SELECT CASE WHEN pg_catalog.has_schema_privilege(n.oid, 'USAGE') THEN 't' ELSE 'f' END "
                        + "FROM pg_catalog.pg_namespace n WHERE n.nspname = " + PostgresWire.quoteLiteral(schema));
    }

    private static String twoColumnValuesSelect(String firstColumn, String secondColumn, List<String[]> rows) {
        StringBuilder values = new StringBuilder();
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) {
                values.append(", ");
            }
            values.append('(').append(PostgresWire.quoteLiteral(rows.get(i)[0])).append(", ")
                    .append(PostgresWire.quoteLiteral(rows.get(i)[1])).append(')');
        }
        return "SELECT v.\"" + firstColumn + "\", v.\"" + secondColumn + "\" FROM (VALUES " + values
                + ") AS v(\"" + firstColumn + "\", \"" + secondColumn + "\")";
    }

    private Optional<ExternalFunctionBinding> findFunctionToDrop(ExternalStatement.DropFunction function,
                                                                 SpectrumSession session, BackendSql backend) {
        if (function.schemaName() != null) {
            return functions.findFunction(session, function.schemaName(), function.functionName(),
                    function.argumentTypes());
        }
        if (!functions.hasFunctionNamed(session, function.functionName(), function.argumentTypes())) {
            return Optional.empty();
        }
        if (backend == null) {
            return functions.findFunction(session, DEFAULT_FUNCTION_SCHEMA, function.functionName(),
                    function.argumentTypes());
        }
        Optional<String> resolved = backend.queryString(resolveFunctionSchemaSql(
                function.functionName(), function.argumentTypes()));
        if (resolved.isPresent()) {
            return functions.findFunction(session, resolved.get(), function.functionName(), function.argumentTypes());
        }
        // The stub may already be gone; check the current schema so a stale binding is cleared when DROP fails (42883).
        return currentSchemaOf(backend)
                .flatMap(schema -> functions.findFunction(session, schema, function.functionName(),
                        function.argumentTypes()));
    }

    private static String currentSchema(BackendSql backend) {
        return currentSchemaOf(backend).orElseThrow(() -> new SpectrumSqlException(INVALID_SCHEMA_NAME,
                "no schema has been selected to create in"));
    }

    /** The session's current schema, empty when the search_path selects none. */
    private static Optional<String> currentSchemaOf(BackendSql backend) {
        return backend.queryString(CURRENT_SCHEMA_SQL).filter(schema -> !schema.isEmpty());
    }

    static String resolveFunctionSchemaSql(String functionName, List<String> argumentTypes) {
        String signature = ExternalTableMaterializer.quote(functionName)
                + "(" + String.join(", ", argumentTypes) + ")";
        return "SELECT n.nspname FROM pg_catalog.pg_proc p "
                + "JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace "
                + "WHERE p.oid = pg_catalog.to_regprocedure(" + PostgresWire.quoteLiteral(signature) + ")";
    }

    private static String dropStubSql(String schema, String functionName, List<String> argumentTypes,
                                      boolean ifExists, boolean cascade) {
        return "DROP FUNCTION " + (ifExists ? "IF EXISTS " : "")
                + LambdaUdfEvaluator.signature(schema, functionName, argumentTypes)
                + (cascade ? " CASCADE" : " RESTRICT");
    }

    /**
     * PostgreSQL truncates a longer name to its first 63 bytes, so the backend schema would not carry the name the
     * binding and the catalog row are keyed by.
     */
    private static void requireBackendIdentifier(String schemaName) {
        if (schemaName.getBytes(StandardCharsets.UTF_8).length > MAX_IDENTIFIER_BYTES) {
            throw new SpectrumSqlException("42622", "external schema name \"" + schemaName + "\" is longer than "
                    + MAX_IDENTIFIER_BYTES + " bytes");
        }
    }

    /** A name is taken when any kind of external schema already holds it. */
    private boolean schemaExists(SpectrumSession session, String schemaName) {
        return registry.find(session.accountId(), session.clusterKey(), session.databaseName(), schemaName).isPresent()
                || kinesisSchemas.find(session.accountId(), session.clusterKey(), session.databaseName(),
                schemaName).isPresent()
                || mskSchemas.find(session.accountId(), session.clusterKey(), session.databaseName(),
                schemaName).isPresent()
                || federatedSchemas.find(session.accountId(), session.clusterKey(), session.databaseName(),
                schemaName).isPresent();
    }

    private static boolean existingSchemaOutcome(String schemaName, boolean ifNotExists) {
        if (ifNotExists) {
            return true;
        }
        throw new SpectrumSqlException("42P06", "schema \"" + schemaName + "\" already exists");
    }

    /**
     * Creates the local schema, publishes its metadata, and binds it once committed; removes it again on failure.
     * A local schema of that name that no binding owns is left alone under IF NOT EXISTS.
     */
    private void createBoundSchema(BackendSql backend, String schemaName, boolean ifNotExists,
                                   Runnable refreshMetadata, Runnable bind) {
        try {
            backend.execute("CREATE SCHEMA " + ExternalTableMaterializer.quote(schemaName));
        } catch (SpectrumReadException exception) {
            if (ifNotExists && DUPLICATE_SCHEMA.equals(exception.sqlState())) {
                return;
            }
            throw exception;
        }
        try {
            refreshMetadata.run();
            bindWhenCommitted(backend, bind);
        } catch (RuntimeException exception) {
            try {
                backend.execute("DROP SCHEMA " + ExternalTableMaterializer.quote(schemaName) + " CASCADE");
            } catch (RuntimeException cleanupFailure) {
                LOG.warnv(cleanupFailure, "Could not clean up failed external schema {0}", schemaName);
            }
            throw exception;
        }
    }

    private <B extends SchemaBinding> void dropBoundSchema(ExternalStatement.DropSchema statement, B binding,
                                                               SchemaBindingRegistry<B> schemaRegistry,
                                                               List<String> dropDependentSql,
                                                               Runnable unbindDependents,
                                                               SpectrumSession session, BackendSql backend) {
        dropBoundSchema(statement, binding, schemaRegistry, List.of(), dropDependentSql, unbindDependents,
                session, backend);
    }

    private <B extends SchemaBinding> void dropBoundSchema(ExternalStatement.DropSchema statement, B binding,
                                                               SchemaBindingRegistry<B> schemaRegistry,
                                                               List<String> preDropSql,
                                                               List<String> dropDependentSql,
                                                               Runnable unbindDependents,
                                                               SpectrumSession session, BackendSql backend) {
        requireSchemaOwner(backend, binding.schemaName());
        // CASCADE takes the streaming views that read the schema with it; RESTRICT stops on their staging tables.
        StringBuilder dropViews = new StringBuilder();
        for (String preDrop : preDropSql) {
            dropViews.append(preDrop).append("; ");
        }
        if (statement.cascade()) {
            for (String dropDependent : dropDependentSql) {
                dropViews.append(dropDependent).append("; ");
            }
        }
        // One implicit PostgreSQL transaction keeps the local schema and its SVV metadata in sync.
        backend.execute(dropViews + "DROP SCHEMA " + (statement.ifExists() ? "IF EXISTS " : "")
                + ExternalTableMaterializer.quote(binding.schemaName()) + (statement.cascade() ? " CASCADE" : " RESTRICT")
                + "; " + metadata.purgeSql(binding.schemaName()));
        if (statement.cascade()) {
            unbindDependents.run();
        }
        // a concurrent drop and re-create of the name may have bound a newer schema meanwhile
        if (binding.equals(schemaRegistry.find(session.accountId(), session.clusterKey(), session.databaseName(),
                binding.schemaName()).orElse(null))) {
            schemaRegistry.unbind(session.accountId(), session.clusterKey(), session.databaseName(),
                    binding.schemaName());
        }
    }

    private Optional<ExternalReferenceScanner.Reference> streamSource(String select, SpectrumSession session) {
        return ExternalReferenceScanner.scan(select, bindingsOf(kinesisSchemas, session).keySet()).stream().findFirst();
    }

    private void createStreamingView(ExternalStatement.CreateStreamingView view,
                                     Map<String, KinesisSchemaBinding> kinesis,
                                     SpectrumSession session, BackendSql backend) {
        requireStreamingViewShape(view, session);
        Set<ExternalReferenceScanner.Reference> streams =
                ExternalReferenceScanner.scan(view.select(), kinesis.keySet());
        if (streams.size() != 1) {
            throw new SpectrumSqlException("0A000", "A streaming materialized view reads exactly one stream");
        }
        ExternalReferenceScanner.Reference stream = streams.iterator().next();
        views.create(view, stream.table(), kinesis.get(stream.schema()), session, catalogRegion(session), backend);
    }

    private void createMskStreamingView(ExternalStatement.CreateStreamingView view,
                                        Map<String, MskSchemaBinding> msk,
                                        SpectrumSession session, BackendSql backend) {
        requireStreamingViewShape(view, session);
        Set<ExternalReferenceScanner.Reference> topics = ExternalReferenceScanner.scan(view.select(), msk.keySet());
        if (topics.size() != 1) {
            throw new SpectrumSqlException("0A000", "A streaming materialized view reads exactly one topic");
        }
        ExternalReferenceScanner.Reference topic = topics.iterator().next();
        mskViews.create(view, topic.table(), msk.get(topic.schema()), session, backend);
    }

    /** What a streaming view over any source must satisfy, before the source is looked at. */
    private static void requireStreamingViewShape(ExternalStatement.CreateStreamingView view, SpectrumSession session) {
        if (session.inTransaction()) {
            throw new SpectrumSqlException("0A000",
                    "CREATE MATERIALIZED VIEW over a stream inside a transaction is not supported");
        }
        if (view.autoRefresh()) {
            throw new SpectrumSqlException("0A000",
                    "AUTO REFRESH YES is not supported; refresh the view with REFRESH MATERIALIZED VIEW");
        }
        String unquoted = SqlParameterParser.blankQuoted(view.select(), SqlParameterParser.Options.REDSHIFT);
        if (JOIN.matcher(unquoted).find()) {
            throw new SpectrumSqlException("0A000", "A streaming materialized view cannot contain a JOIN");
        }
        if (AGGREGATE.matcher(unquoted).find()) {
            throw new SpectrumSqlException("0A000",
                    "A streaming materialized view cannot group or aggregate: each refresh batch is inserted on its own");
        }
    }

    private void refreshStreamingView(KinesisViewBinding view, Map<String, KinesisSchemaBinding> kinesis,
                                      SpectrumSession session, BackendSql backend) {
        if (session.inTransaction()) {
            throw new SpectrumSqlException("25001",
                    "REFRESH MATERIALIZED VIEW of a streaming view cannot run inside a transaction block");
        }
        KinesisSchemaBinding schema = kinesis.get(view.streamSchema());
        if (schema == null) {
            throw new SpectrumSqlException("42P01", "external schema \"" + view.streamSchema() + "\" does not exist");
        }
        views.refresh(view, schema, catalogRegion(session), session.roleCaller(), backend);
    }

    private void refreshMskStreamingView(MskViewBinding view, Map<String, MskSchemaBinding> msk,
                                         SpectrumSession session, BackendSql backend) {
        if (session.inTransaction()) {
            throw new SpectrumSqlException("25001",
                    "REFRESH MATERIALIZED VIEW of a streaming view cannot run inside a transaction block");
        }
        MskSchemaBinding schema = msk.get(view.topicSchema());
        if (schema == null) {
            throw new SpectrumSqlException("42P01", "external schema \"" + view.topicSchema() + "\" does not exist");
        }
        mskViews.refresh(view, schema, session.roleCaller(), backend);
    }

    private <B extends SchemaBinding> Map<String, B> bindingsOf(SchemaBindingRegistry<B> schemaRegistry,
                                                                 SpectrumSession session) {
        Map<String, B> bindings = new LinkedHashMap<>();
        for (B binding : schemaRegistry.list(session.accountId(), session.clusterKey(), session.databaseName())) {
            bindings.put(binding.schemaName(), binding);
        }
        return bindings;
    }

    private boolean hasDatabaseBindings(String accountId, String clusterKey, String databaseName) {
        return !registry.list(accountId, clusterKey, databaseName).isEmpty()
                || !kinesisSchemas.list(accountId, clusterKey, databaseName).isEmpty()
                || !mskSchemas.list(accountId, clusterKey, databaseName).isEmpty()
                || !federatedSchemas.list(accountId, clusterKey, databaseName).isEmpty()
                || !functions.list(accountId, clusterKey, databaseName).isEmpty()
                || !models.list(accountId, clusterKey, databaseName).isEmpty()
                || views.hasViewsInDatabase(accountId, clusterKey, databaseName)
                || mskViews.hasViewsInDatabase(accountId, clusterKey, databaseName);
    }

    private record DestinationSnapshot(
            List<ExternalSchemaBinding> catalog,
            Map<String, ExternalTableMaterializer.TableSnapshot> materialized,
            List<KinesisSchemaBinding> kinesis,
            List<MskSchemaBinding> msk,
            List<FederatedSchemaBinding> federated,
            List<ExternalFunctionBinding> functions,
            List<ModelBinding> models,
            List<KinesisViewBinding> kinesisViews,
            List<MskViewBinding> mskViews) { }

    private DestinationSnapshot snapshotDestination(String accountId, String clusterKey, String targetDatabase) {
        return new DestinationSnapshot(
                registry.list(accountId, clusterKey, targetDatabase),
                materializer.snapshotDatabase(clusterKey, targetDatabase),
                kinesisSchemas.list(accountId, clusterKey, targetDatabase),
                mskSchemas.list(accountId, clusterKey, targetDatabase),
                federatedSchemas.list(accountId, clusterKey, targetDatabase),
                functions.list(accountId, clusterKey, targetDatabase),
                models.list(accountId, clusterKey, targetDatabase),
                views.viewsInDatabase(accountId, clusterKey, targetDatabase),
                mskViews.viewsInDatabase(accountId, clusterKey, targetDatabase));
    }

    private void renameDatabaseBindings(String accountId, String clusterKey, String from, String to,
                                        DestinationSnapshot stale) {
        registry.renameDatabase(accountId, clusterKey, from, to, stale.catalog());
        materializer.renameDatabase(clusterKey, from, to, stale.materialized());
        kinesisSchemas.renameDatabase(accountId, clusterKey, from, to, stale.kinesis());
        mskSchemas.renameDatabase(accountId, clusterKey, from, to, stale.msk());
        federatedSchemas.renameDatabase(accountId, clusterKey, from, to, stale.federated());
        federatedMaterializer.renameDatabase(clusterKey, from, to);
        functions.renameDatabase(accountId, clusterKey, from, to, stale.functions());
        models.renameDatabase(accountId, clusterKey, from, to, stale.models());
        views.renameDatabase(accountId, clusterKey, from, to, stale.kinesisViews());
        mskViews.renameDatabase(accountId, clusterKey, from, to, stale.mskViews());
    }

    /** Truncates an identifier to PostgreSQL's 63-byte NAMEDATALEN limit on a UTF-8 character boundary. */
    private static String truncatePgIdentifier(String identifier) {
        if (identifier.getBytes(StandardCharsets.UTF_8).length <= MAX_IDENTIFIER_BYTES) {
            return identifier;
        }
        int bytes = 0;
        int index = 0;
        while (index < identifier.length()) {
            int codePoint = identifier.codePointAt(index);
            int charBytes = codePoint <= 0x7F ? 1 : codePoint <= 0x7FF ? 2 : codePoint <= 0xFFFF ? 3 : 4;
            if (bytes + charBytes > MAX_IDENTIFIER_BYTES) {
                break;
            }
            bytes += charBytes;
            index += Character.charCount(codePoint);
        }
        return identifier.substring(0, index);
    }

    public void forgetRuntime(String accountId, String clusterKey) {
        registry.removeCluster(accountId, clusterKey);
        kinesisSchemas.removeCluster(accountId, clusterKey);
        mskSchemas.removeCluster(accountId, clusterKey);
        synchronized (runtimeFence) {
            runtimeGenerations.merge(runtimeKey(accountId, clusterKey), 1L, Long::sum);
            federatedSchemas.removeCluster(accountId, clusterKey);
        }
        functions.removeCluster(accountId, clusterKey);
        models.removeCluster(accountId, clusterKey);
        views.forgetCluster(accountId, clusterKey);
        mskViews.forgetCluster(accountId, clusterKey);
        materializer.forgetCluster(clusterKey);
        federatedMaterializer.forgetCluster(clusterKey);
    }

    public void invalidateRuntime(String clusterKey) {
        materializer.forgetCluster(clusterKey);
        federatedMaterializer.forgetCluster(clusterKey);
    }

    /**
     * A backend that shares the client's transaction can still roll the schema back, so the binding is held
     * until {@link #finishCycle(BackendSql, boolean)} sees the commit. Any other backend has committed already.
     */
    private void bindWhenCommitted(BackendSql backend, Runnable bind) {
        if (backend.permitsCachePublication()) {
            bind.run();
            return;
        }
        pendingBindings.computeIfAbsent(backend, ignored -> new CopyOnWriteArrayList<>()).add(bind);
    }

    /** The transaction rolled back: drop everything staged for it. */
    public void finishCycle(BackendSql backend) {
        pendingBindings.remove(backend);
        materializer.finishCycle(backend);
        federatedMaterializer.finishCycle(backend);
    }

    public void finishCycle(BackendSql backend, boolean committed) {
        List<Runnable> completed = pendingBindings.remove(backend);
        if (committed && completed != null) {
            completed.forEach(Runnable::run);
        }
        materializer.finishCycle(backend, committed);
        federatedMaterializer.finishCycle(backend, committed);
    }

    /**
     * A rollback to a savepoint leaves the transaction open, so only the loads are dropped: they may have been
     * made after the savepoint, and their fingerprints would no longer match the backend tables.
     */
    public void discardPendingLoads(BackendSql backend) {
        materializer.finishCycle(backend);
        federatedMaterializer.finishCycle(backend);
    }
}
