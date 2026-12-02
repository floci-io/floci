package io.floci.aws.services.glue;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsJsonTimestamp;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.glue.model.*;
import io.floci.aws.services.glue.schemaregistry.GlueSchemaRegistryService;
import io.floci.aws.services.glue.schemaregistry.model.Registry;
import io.floci.aws.services.glue.schemaregistry.model.RegistryId;
import io.floci.aws.services.glue.schemaregistry.model.Schema;
import io.floci.aws.services.glue.schemaregistry.model.SchemaId;
import io.floci.aws.services.glue.schemaregistry.model.SchemaVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@ApplicationScoped
public class GlueJsonHandler {

    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() {};
    private static final TypeReference<List<Map<String, Object>>> MAP_LIST = new TypeReference<>() {};
    private static final TypeReference<List<Partition>> PARTITION_LIST = new TypeReference<>() {};
    private static final TypeReference<List<TriggerAction>> TRIGGER_ACTIONS = new TypeReference<>() {};
    private static final Set<String> RUN_ACTIONS = Set.of(
            "StartJobRun", "GetJobRun", "GetJobRuns", "BatchStopJobRun",
            "StartCrawler", "StopCrawler", "GetCrawler", "GetCrawlers", "BatchGetCrawlers", "GetCrawlerMetrics",
            "UpdateCrawler",
            "StartWorkflowRun", "StopWorkflowRun", "ResumeWorkflowRun", "GetWorkflowRun", "GetWorkflowRuns",
            "GetWorkflow", "BatchGetWorkflows",
            "StartTrigger");

    private final GlueService glueService;
    private final GlueJobRunService jobRunService;
    private final GlueCrawlerRunService crawlerRunService;
    private final GlueTriggerService triggerService;
    private final GlueSchemaRegistryService schemaRegistryService;
    private final GlueCatalogService catalogService;
    private final GlueJobConnectionResolver connectionResolver;
    private final ObjectMapper mapper;

    @Inject
    public GlueJsonHandler(GlueService glueService,
                           GlueJobRunService jobRunService,
                           GlueCrawlerRunService crawlerRunService,
                           GlueTriggerService triggerService,
                           GlueSchemaRegistryService schemaRegistryService,
                           GlueCatalogService catalogService,
                           GlueJobConnectionResolver connectionResolver,
                           ObjectMapper mapper) {
        this.glueService = glueService;
        this.jobRunService = jobRunService;
        this.crawlerRunService = crawlerRunService;
        this.triggerService = triggerService;
        this.schemaRegistryService = schemaRegistryService;
        this.catalogService = catalogService;
        this.connectionResolver = connectionResolver;
        this.mapper = mapper;
    }

    public GlueJsonHandler(GlueService glueService,
                           GlueJobRunService jobRunService,
                           GlueCrawlerRunService crawlerRunService,
                           GlueTriggerService triggerService,
                           GlueSchemaRegistryService schemaRegistryService,
                           GlueCatalogService catalogService,
                           ObjectMapper mapper) {
        this(glueService, jobRunService, crawlerRunService, triggerService, schemaRegistryService, catalogService,
                null, mapper);
    }

    public Response handle(String action, JsonNode request, String region) throws Exception {
        return handle(action, request, region, null);
    }

    public Response handle(String action, JsonNode request, String region, String authorization) throws Exception {
        Response response = dispatch(action, request, region, authorization);
        // Runs and crawls finish when they are started, stopped or read (they settle on read), so
        // after those requests an activated CONDITIONAL trigger watching them gets to fire. Catalog
        // and definition requests cannot finish a run and skip the evaluation.
        if (RUN_ACTIONS.contains(action)) {
            triggerService.fireConditionalTriggers();
        }
        return response;
    }

    private Response dispatch(String action, JsonNode request, String region, String authorization) throws Exception {
        return switch (action) {
            case "CreateDatabase" -> {
                Database db = mapper.treeToValue(request.get("DatabaseInput"), Database.class);
                @SuppressWarnings("unchecked")
                Map<String, String> tags = request.has("Tags")
                        ? mapper.convertValue(request.get("Tags"), Map.class)
                        : null;
                glueService.createDatabase(db, tags, region);
                yield Response.ok().build();
            }
            case "CreateCatalog" -> {
                catalogService.createCatalog(request.path("Name").asText(null), request.get("CatalogInput"),
                        request.has("Tags") ? mapper.convertValue(request.get("Tags"), STRING_MAP) : null, region);
                yield Response.ok(Map.of()).build();
            }
            case "GetCatalog" -> Response.ok(Map.of("Catalog",
                    catalogService.getCatalog(request.path("CatalogId").asText(null), region))).build();
            case "GetCatalogs" -> {
                GlueService.Page<GlueCatalog> page = catalogService.getCatalogs(
                        request.path("ParentCatalogId").asText(null), request.path("Recursive").asBoolean(false),
                        request.path("IncludeRoot").asBoolean(false),
                        Pagination.parseMaxResults(request, "MaxResults", "InvalidInputException"),
                        Pagination.parseNextToken(request, "NextToken", "InvalidInputException"), region);
                yield Response.ok(pageResponse("CatalogList", page.items(), page.nextToken())).build();
            }
            case "UpdateCatalog" -> {
                catalogService.updateCatalog(request.path("CatalogId").asText(null), request.get("CatalogInput"),
                        region);
                yield Response.ok(Map.of()).build();
            }
            case "DeleteCatalog" -> {
                catalogService.deleteCatalog(request.path("CatalogId").asText(null), region);
                yield Response.ok(Map.of()).build();
            }
            case "GetDatabase" -> {
                String name = request.get("Name").asText();
                String catalogId = request.path("CatalogId").asText(null);
                Database db = catalogService.isDefaultCatalog(catalogId)
                        ? glueService.getDatabase(name)
                        : catalogService.getDatabase(catalogId, name, region);
                yield Response.ok(Map.of("Database", db)).build();
            }
            case "GetDatabases" -> handleGetDatabases(request, region);
            case "DeleteDatabase" -> {
                String name = request.get("Name").asText();
                glueService.deleteDatabase(name, region);
                yield Response.ok().build();
            }
            case "UpdateDatabase" -> {
                String name = request.get("Name").asText();
                Database db = mapper.treeToValue(request.get("DatabaseInput"), Database.class);
                glueService.updateDatabase(name, db);
                yield Response.ok().build();
            }
            case "CreateTable" -> {
                String dbName = request.get("DatabaseName").asText();
                Table table = mapper.treeToValue(request.get("TableInput"), Table.class);
                glueService.createTable(dbName, table);
                yield Response.ok().build();
            }
            case "GetTable" -> {
                String dbName = request.get("DatabaseName").asText();
                String tableName = request.get("Name").asText();
                String catalogId = request.path("CatalogId").asText(null);
                Table table = catalogService.isDefaultCatalog(catalogId)
                        ? glueService.getTable(dbName, tableName)
                        : catalogService.getTable(catalogId, dbName, tableName, region);
                yield Response.ok(Map.of("Table", GlueService.withReadDefaults(table))).build();
            }
            case "CreatePartitionIndex" -> {
                String dbName = request.get("DatabaseName").asText();
                String tableName = request.get("TableName").asText();
                PartitionIndex index = mapper.treeToValue(request.get("PartitionIndex"), PartitionIndex.class);
                glueService.createPartitionIndex(dbName, tableName, index);
                // AWS answers with an empty body, as it does for CreateTable above.
                yield Response.ok().build();
            }
            case "DeletePartitionIndex" -> {
                String dbName = request.get("DatabaseName").asText();
                String tableName = request.get("TableName").asText();
                String indexName = request.get("IndexName").asText();
                glueService.deletePartitionIndex(dbName, tableName, indexName);
                yield Response.ok().build();
            }
            case "GetPartitionIndexes" -> {
                String dbName = request.get("DatabaseName").asText();
                String tableName = request.get("TableName").asText();
                // The service resolves the table first, so a missing one is reported as such
                // rather than as an empty index list.
                yield Response.ok(Map.of(
                        "PartitionIndexDescriptorList",
                        glueService.getPartitionIndexes(dbName, tableName))).build();
            }
            case "GetTables" -> {
                Integer maxResults = Pagination.parseMaxResults(request, "MaxResults", "InvalidInputException");
                String nextToken = Pagination.parseNextToken(request, "NextToken", "InvalidInputException");
                String dbName = request.get("DatabaseName").asText();
                String catalogId = request.path("CatalogId").asText(null);
                GlueService.Page<Table> page = catalogService.isDefaultCatalog(catalogId)
                        ? glueService.getTables(dbName, maxResults, nextToken)
                        : catalogService.getTables(catalogId, dbName, maxResults, nextToken, region);
                List<Table> tables = page.items().stream().map(GlueService::withReadDefaults).toList();
                yield Response.ok(pageResponse("TableList", tables, page.nextToken())).build();
            }
            case "UpdateTable" -> {
                String dbName = request.get("DatabaseName").asText();
                Table table = mapper.treeToValue(request.get("TableInput"), Table.class);
                glueService.updateTable(dbName, table, request.path("VersionId").asText(null),
                        request.path("SkipArchive").asBoolean(false));
                yield Response.ok().build();
            }
            case "GetTableVersions" -> {
                Integer maxResults = Pagination.parseMaxResults(request, "MaxResults", "InvalidInputException");
                String nextToken = Pagination.parseNextToken(request, "NextToken", "InvalidInputException");
                String dbName = request.get("DatabaseName").asText();
                String tableName = request.get("TableName").asText();
                GlueService.Page<Map<String, Object>> page = glueService.getTableVersions(
                        dbName, tableName, maxResults, nextToken);
                yield Response.ok(pageResponse("TableVersions", page.items(), page.nextToken())).build();
            }
            case "GetTableVersion" -> {
                String dbName = request.get("DatabaseName").asText();
                String tableName = request.get("TableName").asText();
                yield Response.ok(Map.of("TableVersion", glueService.getTableVersion(
                        dbName, tableName, request.path("VersionId").asText(null)))).build();
            }
            case "DeleteTableVersion" -> {
                String dbName = request.get("DatabaseName").asText();
                String tableName = request.get("TableName").asText();
                glueService.deleteTableVersion(dbName, tableName, request.path("VersionId").asText(null));
                yield Response.ok().build();
            }
            case "BatchDeleteTableVersion" -> {
                String dbName = request.get("DatabaseName").asText();
                String tableName = request.get("TableName").asText();
                List<String> versionIds = mapper.convertValue(request.get("VersionIds"), STRING_LIST);
                yield Response.ok(Map.of("Errors", glueService.batchDeleteTableVersions(
                        dbName, tableName, versionIds == null ? List.of() : versionIds))).build();
            }
            case "SearchTables" -> handleSearchTables(request);
            case "DeleteTable" -> {
                String dbName = request.get("DatabaseName").asText();
                String tableName = request.get("Name").asText();
                glueService.deleteTable(dbName, tableName);
                yield Response.ok().build();
            }
            case "BatchDeleteTable" -> {
                String dbName = request.get("DatabaseName").asText();
                List<String> tableNames = mapper.convertValue(request.get("TablesToDelete"), STRING_LIST);
                yield Response.ok(Map.of("Errors", glueService.batchDeleteTables(dbName, tableNames))).build();
            }
            case "UpdateColumnStatisticsForTable" -> handleUpdateColumnStatisticsForTable(request);
            case "GetColumnStatisticsForTable" -> handleGetColumnStatisticsForTable(request);
            case "DeleteColumnStatisticsForTable" -> handleDeleteColumnStatisticsForTable(request);
            case "CreatePartition" -> {
                String dbName = request.get("DatabaseName").asText();
                String tableName = request.get("TableName").asText();
                Partition partition = mapper.treeToValue(request.get("PartitionInput"), Partition.class);
                glueService.createPartition(dbName, tableName, partition);
                yield Response.ok().build();
            }
            case "BatchCreatePartition" -> handleBatchCreatePartition(request);
            case "BatchUpdatePartition" -> handleBatchUpdatePartition(request);
            case "GetPartition" -> handleGetPartition(request);
            case "BatchGetPartition" -> handleBatchGetPartition(request);
            case "GetPartitions" -> {
                Integer maxResults = Pagination.parseMaxResults(request, "MaxResults", "InvalidInputException");
                String nextToken = Pagination.parseNextToken(request, "NextToken", "InvalidInputException");
                String dbName = request.get("DatabaseName").asText();
                String tableName = request.get("TableName").asText();
                String expression = request.path("Expression").asText(null);
                GlueService.Segment segment = request.hasNonNull("Segment") ? segment(request.get("Segment")) : null;
                GlueService.Page<Partition> page = glueService.getPartitions(dbName, tableName, expression, segment,
                        maxResults, nextToken);
                List<Partition> partitions = page.items().stream().map(GlueService::withReadDefaults).toList();
                yield Response.ok(pageResponse("Partitions", partitions, page.nextToken())).build();
            }
            case "DeletePartition" -> handleDeletePartition(request);
            case "BatchDeletePartition" -> handleBatchDeletePartition(request);
            case "UpdatePartition" -> handleUpdatePartition(request);
            case "UpdateColumnStatisticsForPartition" -> handleUpdateColumnStatisticsForPartition(request);
            case "GetColumnStatisticsForPartition" -> handleGetColumnStatisticsForPartition(request);
            case "DeleteColumnStatisticsForPartition" -> handleDeleteColumnStatisticsForPartition(request);
            case "CreateUserDefinedFunction" -> handleCreateUserDefinedFunction(request);
            case "GetUserDefinedFunction" -> handleGetUserDefinedFunction(request);
            case "GetUserDefinedFunctions" -> handleGetUserDefinedFunctions(request);
            case "UpdateUserDefinedFunction" -> handleUpdateUserDefinedFunction(request);
            case "DeleteUserDefinedFunction" -> handleDeleteUserDefinedFunction(request);
            case "CreateRegistry" -> handleCreateRegistry(request, region);
            case "GetRegistry" -> handleGetRegistry(request, region);
            case "ListRegistries" -> handleListRegistries(request, region);
            case "UpdateRegistry" -> handleUpdateRegistry(request, region);
            case "DeleteRegistry" -> handleDeleteRegistry(request, region);
            case "CreateSchema" -> handleCreateSchema(request, region);
            case "RegisterSchemaVersion" -> handleRegisterSchemaVersion(request, region);
            case "GetSchemaByDefinition" -> handleGetSchemaByDefinition(request, region);
            case "GetSchemaVersion" -> handleGetSchemaVersion(request, region);
            case "GetSchema" -> handleGetSchema(request, region);
            case "UpdateSchema" -> handleUpdateSchema(request, region);
            case "ListSchemas" -> handleListSchemas(request, region);
            case "ListSchemaVersions" -> handleListSchemaVersions(request, region);
            case "DeleteSchema" -> handleDeleteSchema(request, region);
            case "DeleteSchemaVersions" -> handleDeleteSchemaVersions(request, region);
            case "GetSchemaVersionsDiff" -> handleGetSchemaVersionsDiff(request, region);
            case "CheckSchemaVersionValidity" -> handleCheckSchemaVersionValidity(request);
            case "PutSchemaVersionMetadata" -> handlePutSchemaVersionMetadata(request, region);
            case "RemoveSchemaVersionMetadata" -> handleRemoveSchemaVersionMetadata(request, region);
            case "QuerySchemaVersionMetadata" -> handleQuerySchemaVersionMetadata(request, region);
            case "TagResource" -> handleTagResource(request, region);
            case "UntagResource" -> handleUntagResource(request, region);
            case "GetTags" -> handleGetTags(request, region);
            case "CreateJob" -> {
                CreateJobRequest req = mapper.treeToValue(request, CreateJobRequest.class);
                Job job = toDomain(req);
                glueService.createJob(job, req.getTags(), region);
                yield Response.ok(new CreateJobResponse(job.getName())).build();
            }
            case "GetJob" -> {
                GetJobRequest req = mapper.treeToValue(request, GetJobRequest.class);
                yield Response.ok(new GetJobResponse(glueService.getJob(req.getJobName()))).build();
            }
            case "GetJobs" -> {
                Integer maxResults = readMaxResults(request);
                String nextToken = readNextToken(request);
                GlueService.Page<Job> page = glueService.getJobs(maxResults, nextToken);
                yield Response.ok(pageResponse("Jobs", page.items(), page.nextToken())).build();
            }
            case "UpdateJob" -> {
                UpdateJobRequest req = mapper.treeToValue(request, UpdateJobRequest.class);
                glueService.updateJob(req.getJobName(), req.getJobUpdate());
                yield Response.ok(new UpdateJobResponse(req.getJobName())).build();
            }
            case "DeleteJob" -> {
                DeleteJobRequest req = mapper.treeToValue(request, DeleteJobRequest.class);
                // Job first, runs second: a StartJobRun that checked the job before it was deleted has
                // stored its run by the time deleteRuns takes the run service's lock.
                glueService.deleteJob(req.getJobName(), region);
                jobRunService.deleteRuns(req.getJobName());
                yield Response.ok(new DeleteJobResponse(req.getJobName())).build();
            }
            case "ListJobs" -> {
                Map<String, String> tags = request.hasNonNull("Tags")
                        ? mapper.convertValue(request.get("Tags"), STRING_MAP)
                        : null;
                GlueService.Page<String> page = glueService.listJobs(
                        readMaxResults(request), readNextToken(request), tags, region);
                yield Response.ok(pageResponse("JobNames", page.items(), page.nextToken())).build();
            }
            case "BatchGetJobs" -> {
                List<String> names = request.hasNonNull("JobNames")
                        ? mapper.convertValue(request.get("JobNames"), STRING_LIST)
                        : null;
                GlueService.BatchGetJobsResult result = glueService.batchGetJobs(names);
                Map<String, Object> response = new LinkedHashMap<>();
                response.put("Jobs", result.jobs());
                response.put("JobsNotFound", result.jobsNotFound());
                yield Response.ok(response).build();
            }
            case "StartJobRun" -> {
                JobRun run = jobRunService.startJobRun(request.path("JobName").asText(null),
                        request.path("JobRunId").asText(null), jobRunOverrides(request));
                yield Response.ok(Map.of("JobRunId", run.getId())).build();
            }
            case "GetJobRun" -> Response.ok(Map.of("JobRun", jobRunService.getJobRun(
                    request.path("JobName").asText(null), request.path("RunId").asText(null)))).build();
            case "GetJobRuns" -> {
                GlueService.Page<JobRun> page = jobRunService.getJobRuns(
                        request.path("JobName").asText(null), readMaxResults(request), readNextToken(request));
                yield Response.ok(pageResponse("JobRuns", page.items(), page.nextToken())).build();
            }
            case "BatchStopJobRun" -> handleBatchStopJobRun(request);
            case "CreateCustomEntityType" -> Response.ok(glueService.customEntities().create(request, region)).build();
            case "BatchGetCustomEntityTypes" ->
                    Response.ok(glueService.customEntities().batchGet(request, region)).build();
            case "GetCustomEntityType" -> Response.ok(glueService.customEntities().get(request, region)).build();
            case "DeleteCustomEntityType" -> Response.ok(glueService.customEntities().delete(request, region)).build();
            case "ListCustomEntityTypes" -> Response.ok(glueService.customEntities().list(request, region)).build();
            case "CreateClassifier" -> {
                Classifier classifier = mapper.treeToValue(request, Classifier.class);
                glueService.createClassifier(classifier);
                yield Response.ok().build();
            }
            case "GetClassifier" -> Response.ok(Map.of(
                    "Classifier", glueService.getClassifier(request.path("Name").asText(null)))).build();
            case "GetClassifiers" -> {
                GlueService.Page<Classifier> page = glueService.getClassifiers(
                        readMaxResults(request), readNextToken(request));
                yield Response.ok(pageResponse("Classifiers", page.items(), page.nextToken())).build();
            }
            case "UpdateClassifier" -> {
                Classifier classifier = mapper.treeToValue(request, Classifier.class);
                glueService.updateClassifier(classifier);
                yield Response.ok().build();
            }
            case "DeleteClassifier" -> {
                glueService.deleteClassifier(request.path("Name").asText(null));
                yield Response.ok().build();
            }
            case "CreateCrawler" -> {
                CreateCrawlerRequest req = mapper.treeToValue(request, CreateCrawlerRequest.class);
                Crawler crawler = toDomain(req);
                glueService.createCrawler(crawler, req.getTags(), region);
                yield Response.ok().build();
            }
            case "GetCrawler" -> {
                GetCrawlerRequest req = mapper.treeToValue(request, GetCrawlerRequest.class);
                yield Response.ok(new GetCrawlerResponse(
                        crawlerRunService.withRunState(glueService.getCrawler(req.getName())))).build();
            }
            case "GetCrawlers" -> {
                GetCrawlersRequest req = mapper.treeToValue(request, GetCrawlersRequest.class);
                GlueService.Page<Crawler> page = glueService.getCrawlers(req.getMaxResults(), req.getNextToken());
                GetCrawlersResponse res = new GetCrawlersResponse();
                res.setCrawlers(crawlerRunService.withRunState(page.items()));
                res.setNextToken(page.nextToken());
                yield Response.ok(res).build();
            }
            case "UpdateCrawler" -> {
                UpdateCrawlerRequest req = mapper.treeToValue(request, UpdateCrawlerRequest.class);
                Crawler update = toDomain(req);
                crawlerRunService.updateCrawler(update);
                yield Response.ok().build();
            }
            case "DeleteCrawler" -> {
                DeleteCrawlerRequest req = mapper.treeToValue(request, DeleteCrawlerRequest.class);
                crawlerRunService.deleteCrawler(req.getName(), region);
                yield Response.ok().build();
            }
            case "ListCrawlers" -> {
                Map<String, String> tags = request.hasNonNull("Tags")
                        ? mapper.convertValue(request.get("Tags"), STRING_MAP)
                        : null;
                GlueService.Page<String> page = glueService.listCrawlers(
                        readMaxResults(request), readNextToken(request), tags, region);
                yield Response.ok(pageResponse("CrawlerNames", page.items(), page.nextToken())).build();
            }
            case "BatchGetCrawlers" -> {
                List<String> names = request.hasNonNull("CrawlerNames")
                        ? mapper.convertValue(request.get("CrawlerNames"), STRING_LIST)
                        : null;
                GlueService.BatchGetCrawlersResult result = glueService.batchGetCrawlers(names);
                Map<String, Object> response = new LinkedHashMap<>();
                response.put("Crawlers", crawlerRunService.withRunState(result.crawlers()));
                response.put("CrawlersNotFound", result.crawlersNotFound());
                yield Response.ok(response).build();
            }
            case "StartCrawler" -> {
                crawlerRunService.startCrawler(request.path("Name").asText(null));
                yield Response.ok(Map.of()).build();
            }
            case "StopCrawler" -> {
                crawlerRunService.stopCrawler(request.path("Name").asText(null));
                yield Response.ok(Map.of()).build();
            }
            case "GetCrawlerMetrics" -> {
                List<String> names = request.hasNonNull("CrawlerNameList")
                        ? mapper.convertValue(request.get("CrawlerNameList"), STRING_LIST)
                        : null;
                GlueService.Page<Map<String, Object>> page = crawlerRunService.getCrawlerMetrics(
                        names, readMaxResults(request), readNextToken(request));
                yield Response.ok(pageResponse("CrawlerMetricsList", page.items(), page.nextToken())).build();
            }
            case "UpdateCrawlerSchedule" -> {
                crawlerRunService.updateCrawlerSchedule(request.path("CrawlerName").asText(null),
                        request.path("Schedule").asText(null));
                yield Response.ok(Map.of()).build();
            }
            case "StartCrawlerSchedule" -> {
                crawlerRunService.startCrawlerSchedule(request.path("CrawlerName").asText(null));
                yield Response.ok(Map.of()).build();
            }
            case "StopCrawlerSchedule" -> {
                crawlerRunService.stopCrawlerSchedule(request.path("CrawlerName").asText(null));
                yield Response.ok(Map.of()).build();
            }
            case "CreateConnection" -> handleCreateConnection(request, region);
            case "GetConnection" -> handleGetConnection(request, authorization, region);
            case "GetConnections" -> handleGetConnections(request);
            case "UpdateConnection" -> handleUpdateConnection(request, region);
            case "DeleteConnection" -> {
                glueService.deleteConnection(request.path("ConnectionName").asText(null), region);
                yield Response.ok(Map.of()).build();
            }
            case "BatchDeleteConnection" -> {
                List<String> names = request.hasNonNull("ConnectionNameList")
                        ? mapper.convertValue(request.get("ConnectionNameList"), STRING_LIST)
                        : null;
                yield Response.ok(glueService.batchDeleteConnections(names, region)).build();
            }
            case "TestConnection" -> handleTestConnection(request);
            case "PutResourcePolicy" -> {
                String hash = glueService.putResourcePolicy(
                        request.path("PolicyInJson").asText(null),
                        request.path("PolicyHashCondition").asText(null),
                        request.path("PolicyExistsCondition").asText(null),
                        request.path("EnableHybrid").asText(null));
                yield Response.ok(Map.of("PolicyHash", hash)).build();
            }
            case "GetResourcePolicy" -> Response.ok(glueService.getResourcePolicy()).build();
            case "GetResourcePolicies" -> {
                GlueService.Page<GluePolicy> page =
                        glueService.getResourcePolicies(readMaxResults(request), readNextToken(request));
                yield Response.ok(pageResponse("GetResourcePoliciesResponseList", page.items(), page.nextToken())).build();
            }
            case "DeleteResourcePolicy" -> {
                glueService.deleteResourcePolicy(request.path("PolicyHashCondition").asText(null));
                yield Response.ok(Map.of()).build();
            }
            case "GetDataCatalogEncryptionSettings" -> Response.ok(Map.of(
                    "DataCatalogEncryptionSettings", glueService.getDataCatalogEncryptionSettings())).build();
            case "PutDataCatalogEncryptionSettings" -> {
                DataCatalogEncryptionSettings settings = request.hasNonNull("DataCatalogEncryptionSettings")
                        ? mapper.treeToValue(request.get("DataCatalogEncryptionSettings"), DataCatalogEncryptionSettings.class)
                        : null;
                glueService.putDataCatalogEncryptionSettings(settings);
                yield Response.ok(Map.of()).build();
            }
            case "CreateSecurityConfiguration" -> {
                SecurityConfiguration configuration = glueService.createSecurityConfiguration(
                        request.path("Name").asText(null), request.get("EncryptionConfiguration"), region);
                yield Response.ok(Map.of(
                        "Name", configuration.getName(),
                        "CreatedTimestamp", configuration.getCreatedTimeStamp().getEpochSecond())).build();
            }
            case "GetSecurityConfiguration" -> {
                SecurityConfiguration configuration = glueService.getSecurityConfiguration(
                        request.path("Name").asText(null), region);
                yield Response.ok(Map.of("SecurityConfiguration", configuration)).build();
            }
            case "DeleteSecurityConfiguration" -> {
                glueService.deleteSecurityConfiguration(request.path("Name").asText(null), region);
                yield Response.ok(Map.of()).build();
            }
            case "GetSecurityConfigurations" -> {
                GlueService.Page<SecurityConfiguration> page = glueService.getSecurityConfigurations(
                        region, readMaxResults(request), readNextToken(request));
                yield Response.ok(pageResponse("SecurityConfigurations", page.items(), page.nextToken())).build();
            }
            case "CreateDataQualityRuleset" -> {
                Map<String, String> tags = request.hasNonNull("Tags")
                        ? mapper.convertValue(request.get("Tags"), STRING_MAP)
                        : null;
                DataQualityRuleset created = glueService.createDataQualityRuleset(
                        request.path("Name").asText(null), request.path("Description").asText(null),
                        request.path("Ruleset").asText(null), readTargetTable(request.get("TargetTable")),
                        request.path("DataQualitySecurityConfiguration").asText(null), tags, region);
                yield Response.ok(Map.of("Name", created.getName())).build();
            }
            case "GetDataQualityRuleset" ->
                    Response.ok(glueService.getDataQualityRuleset(request.path("Name").asText(null), region)).build();
            case "UpdateDataQualityRuleset" -> {
                DataQualityRuleset updated = glueService.updateDataQualityRuleset(request.path("Name").asText(null),
                        request.path("Description").asText(null), request.path("Ruleset").asText(null), region);
                Map<String, Object> response = new LinkedHashMap<>();
                response.put("Name", updated.getName());
                putIfNotNull(response, "Description", updated.getDescription());
                response.put("Ruleset", updated.getRuleset());
                yield Response.ok(response).build();
            }
            case "DeleteDataQualityRuleset" -> {
                glueService.deleteDataQualityRuleset(request.path("Name").asText(null), region);
                yield Response.ok(Map.of()).build();
            }
            case "ListDataQualityRulesets" -> {
                Map<String, String> tags = request.hasNonNull("Tags")
                        ? mapper.convertValue(request.get("Tags"), STRING_MAP)
                        : null;
                GlueService.Page<DataQualityRuleset> page = glueService.listDataQualityRulesets(
                        readDataQualityFilter(request.get("Filter")), tags,
                        readMaxResults(request), readNextToken(request), region);
                yield Response.ok(pageResponse("Rulesets",
                        page.items().stream().map(GlueJsonHandler::dataQualityListItem).toList(),
                        page.nextToken())).build();
            }
            case "CreateTrigger" -> {
                Trigger trigger = toTrigger(request);
                trigger.setName(request.path("Name").asText(null));
                trigger.setWorkflowName(request.path("WorkflowName").asText(null));
                trigger.setType(request.path("Type").asText(null));
                Map<String, String> tags = request.hasNonNull("Tags")
                        ? mapper.convertValue(request.get("Tags"), STRING_MAP)
                        : null;
                triggerService.createTrigger(trigger, request.path("StartOnCreation").asBoolean(false), tags, region);
                yield Response.ok(Map.of("Name", trigger.getName())).build();
            }
            case "GetTrigger" -> Response.ok(Map.of(
                    "Trigger", glueService.getTrigger(request.path("Name").asText(null)))).build();
            case "GetTriggers" -> {
                GlueService.Page<Trigger> page = glueService.getTriggers(
                        request.path("DependentJobName").asText(null), readMaxResults(request), readNextToken(request));
                yield Response.ok(pageResponse("Triggers", page.items(), page.nextToken())).build();
            }
            case "ListTriggers" -> {
                Map<String, String> tags = request.hasNonNull("Tags")
                        ? mapper.convertValue(request.get("Tags"), STRING_MAP)
                        : null;
                GlueService.Page<String> page = glueService.listTriggers(request.path("DependentJobName").asText(null),
                        readMaxResults(request), readNextToken(request), tags, region);
                yield Response.ok(pageResponse("TriggerNames", page.items(), page.nextToken())).build();
            }
            case "BatchGetTriggers" -> {
                List<String> names = request.hasNonNull("TriggerNames")
                        ? mapper.convertValue(request.get("TriggerNames"), STRING_LIST)
                        : null;
                GlueService.BatchGetTriggersResult result = glueService.batchGetTriggers(names);
                Map<String, Object> response = new LinkedHashMap<>();
                response.put("Triggers", result.triggers());
                response.put("TriggersNotFound", result.triggersNotFound());
                yield Response.ok(response).build();
            }
            case "UpdateTrigger" -> {
                Trigger update = request.hasNonNull("TriggerUpdate") ? toTrigger(request.get("TriggerUpdate")) : null;
                yield Response.ok(Map.of("Trigger",
                        triggerService.updateTrigger(request.path("Name").asText(null), update))).build();
            }
            case "DeleteTrigger" -> {
                String name = request.path("Name").asText(null);
                triggerService.deleteTrigger(name, region);
                yield Response.ok(Map.of("Name", name)).build();
            }
            case "StartTrigger" -> {
                String name = request.path("Name").asText(null);
                triggerService.startTrigger(name);
                yield Response.ok(Map.of("Name", name)).build();
            }
            case "StopTrigger" -> {
                String name = request.path("Name").asText(null);
                triggerService.stopTrigger(name);
                yield Response.ok(Map.of("Name", name)).build();
            }
            case "CreateWorkflow" -> {
                Workflow workflow = new Workflow();
                workflow.setName(request.path("Name").asText(null));
                workflow.setDescription(request.path("Description").asText(null));
                workflow.setDefaultRunProperties(readStringMap(request, "DefaultRunProperties"));
                if (request.hasNonNull("MaxConcurrentRuns")) {
                    workflow.setMaxConcurrentRuns(request.get("MaxConcurrentRuns").asInt());
                }
                glueService.createWorkflow(workflow, readStringMap(request, "Tags"), region);
                yield Response.ok(Map.of("Name", workflow.getName())).build();
            }
            case "GetWorkflow" -> Response.ok(Map.of("Workflow", triggerService.workflowView(
                    glueService.getWorkflow(request.path("Name").asText(null)),
                    request.path("IncludeGraph").asBoolean(false)))).build();
            case "ListWorkflows" -> {
                GlueService.Page<String> page = glueService.listWorkflows(readMaxResults(request), readNextToken(request));
                yield Response.ok(pageResponse("Workflows", page.items(), page.nextToken())).build();
            }
            case "BatchGetWorkflows" -> {
                List<String> names = request.hasNonNull("Names")
                        ? mapper.convertValue(request.get("Names"), STRING_LIST)
                        : null;
                GlueService.BatchGetWorkflowsResult result = glueService.batchGetWorkflows(names);
                List<Workflow> workflows = new ArrayList<>();
                for (Workflow workflow : result.workflows()) {
                    workflows.add(triggerService.workflowView(workflow, request.path("IncludeGraph").asBoolean(false)));
                }
                Map<String, Object> response = new LinkedHashMap<>();
                response.put("Workflows", workflows);
                response.put("MissingWorkflows", result.missingWorkflows());
                yield Response.ok(response).build();
            }
            case "UpdateWorkflow" -> {
                String name = request.path("Name").asText(null);
                glueService.updateWorkflow(name, request.path("Description").asText(null),
                        readStringMap(request, "DefaultRunProperties"),
                        request.hasNonNull("MaxConcurrentRuns") ? request.get("MaxConcurrentRuns").asInt() : null);
                yield Response.ok(Map.of("Name", name)).build();
            }
            case "DeleteWorkflow" -> {
                String name = request.path("Name").asText(null);
                triggerService.deleteWorkflow(name, region);
                yield Response.ok(Map.of("Name", name)).build();
            }
            case "StartWorkflowRun" -> Response.ok(Map.of("RunId", triggerService.startWorkflowRun(
                    request.path("Name").asText(null), readStringMap(request, "RunProperties")))).build();
            case "StopWorkflowRun" -> {
                triggerService.stopWorkflowRun(request.path("Name").asText(null), request.path("RunId").asText(null));
                yield Response.ok(Map.of()).build();
            }
            case "ResumeWorkflowRun" -> {
                List<String> nodeIds = request.hasNonNull("NodeIds")
                        ? mapper.convertValue(request.get("NodeIds"), STRING_LIST)
                        : null;
                GlueTriggerService.ResumedRun resumed = triggerService.resumeWorkflowRun(
                        request.path("Name").asText(null), request.path("RunId").asText(null), nodeIds);
                Map<String, Object> response = new LinkedHashMap<>();
                response.put("RunId", resumed.runId());
                response.put("NodeIds", resumed.nodeIds());
                yield Response.ok(response).build();
            }
            case "GetWorkflowRun" -> Response.ok(Map.of("Run", triggerService.getWorkflowRun(
                    request.path("Name").asText(null), request.path("RunId").asText(null),
                    request.path("IncludeGraph").asBoolean(false)))).build();
            case "GetWorkflowRuns" -> {
                GlueService.Page<WorkflowRun> page = triggerService.getWorkflowRuns(request.path("Name").asText(null),
                        request.path("IncludeGraph").asBoolean(false), readMaxResults(request), readNextToken(request));
                yield Response.ok(pageResponse("Runs", page.items(), page.nextToken())).build();
            }
            case "GetWorkflowRunProperties" -> Response.ok(Map.of("RunProperties",
                    triggerService.getWorkflowRunProperties(request.path("Name").asText(null),
                            request.path("RunId").asText(null)))).build();
            case "PutWorkflowRunProperties" -> {
                triggerService.putWorkflowRunProperties(request.path("Name").asText(null),
                        request.path("RunId").asText(null), readStringMap(request, "RunProperties"));
                yield Response.ok(Map.of()).build();
            }
            default -> throw new AwsException("InvalidAction", "Action " + action + " is not supported", 400);
        };
    }

    private Map<String, String> readStringMap(JsonNode request, String field) {
        return request.hasNonNull(field) ? mapper.convertValue(request.get(field), STRING_MAP) : null;
    }

    /** The definition members CreateTrigger and TriggerUpdate share. */
    private Trigger toTrigger(JsonNode node) throws Exception {
        Trigger trigger = new Trigger();
        trigger.setDescription(node.path("Description").asText(null));
        trigger.setSchedule(node.path("Schedule").asText(null));
        if (node.hasNonNull("Actions")) {
            trigger.setActions(mapper.convertValue(node.get("Actions"), TRIGGER_ACTIONS));
        }
        if (node.hasNonNull("Predicate")) {
            trigger.setPredicate(mapper.treeToValue(node.get("Predicate"), Predicate.class));
        }
        if (node.hasNonNull("EventBatchingCondition")) {
            trigger.setEventBatchingCondition(
                    mapper.treeToValue(node.get("EventBatchingCondition"), EventBatchingCondition.class));
        }
        return trigger;
    }

    private Response handleUpdateColumnStatisticsForTable(JsonNode request) {
        String dbName = request.get("DatabaseName").asText();
        String tableName = request.get("TableName").asText();
        List<Map<String, Object>> columnStatistics =
                mapper.convertValue(request.get("ColumnStatisticsList"), MAP_LIST);
        glueService.updateColumnStatisticsForTable(dbName, tableName, columnStatistics);
        return Response.ok(Map.of("Errors", List.of())).build();
    }

    private Response handleGetColumnStatisticsForTable(JsonNode request) {
        String dbName = request.get("DatabaseName").asText();
        String tableName = request.get("TableName").asText();
        List<String> columnNames = mapper.convertValue(request.get("ColumnNames"), STRING_LIST);
        GlueService.ColumnStatisticsResult result =
                glueService.getColumnStatisticsForTable(dbName, tableName, columnNames);
        return Response.ok(Map.of(
                "ColumnStatisticsList", result.columnStatisticsList(),
                "Errors", result.errors()))
                .build();
    }

    private Response handleDeleteColumnStatisticsForTable(JsonNode request) {
        String dbName = request.get("DatabaseName").asText();
        String tableName = request.get("TableName").asText();
        String columnName = request.get("ColumnName").asText();
        glueService.deleteColumnStatisticsForTable(dbName, tableName, columnName);
        return Response.ok().build();
    }

    private Response handleBatchCreatePartition(JsonNode request) {
        String dbName = request.get("DatabaseName").asText();
        String tableName = request.get("TableName").asText();
        List<Partition> partitions = mapper.convertValue(request.get("PartitionInputList"), PARTITION_LIST);
        return Response.ok(Map.of("Errors", glueService.batchCreatePartitions(dbName, tableName, partitions))).build();
    }

    private Response handleBatchUpdatePartition(JsonNode request) {
        String dbName = request.get("DatabaseName").asText();
        String tableName = request.get("TableName").asText();
        List<GlueService.BatchUpdatePartitionEntry> entries =
                mapper.convertValue(request.get("Entries"), new TypeReference<>() {});
        return Response.ok(Map.of("Errors", glueService.batchUpdatePartitions(dbName, tableName, entries))).build();
    }

    /**
     * A Segment that is not a structure of integers is a malformed request, refused with SerializationException
     * before its constraints are checked, as the awsJson1_1 protocol refuses a member of the wrong type; the
     * message is Floci's.
     */
    private static GlueService.Segment segment(JsonNode segment) {
        if (!segment.isObject()) {
            throw new AwsException("SerializationException", "Segment must be a structure", 400);
        }
        return new GlueService.Segment(
                integerMember(segment, "SegmentNumber"), integerMember(segment, "TotalSegments"));
    }

    private static Integer integerMember(JsonNode segment, String member) {
        JsonNode value = segment.get(member);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            throw new AwsException("SerializationException", "Segment." + member + " must be an integer", 400);
        }
        return value.intValue();
    }

    private Response handleGetPartition(JsonNode request) {
        String dbName = request.get("DatabaseName").asText();
        String tableName = request.get("TableName").asText();
        List<String> partitionValues = mapper.convertValue(request.get("PartitionValues"), STRING_LIST);
        return Response.ok(Map.of(
                "Partition",
                GlueService.withReadDefaults(glueService.getPartition(dbName, tableName, partitionValues))))
                .build();
    }

    private Response handleBatchGetPartition(JsonNode request) {
        String dbName = request.get("DatabaseName").asText();
        String tableName = request.get("TableName").asText();
        List<Map<String, Object>> partitionsToGet = mapper.convertValue(request.get("PartitionsToGet"), MAP_LIST);
        List<List<String>> partitionValues = partitionsToGet.stream()
                .map(partition -> mapper.convertValue(partition.get("Values"), STRING_LIST))
                .toList();
        List<Partition> partitions = glueService.batchGetPartitions(dbName, tableName, partitionValues).stream()
                .map(GlueService::withReadDefaults).toList();
        return Response.ok(Map.of(
                "Partitions", partitions,
                "UnprocessedKeys", List.of()))
                .build();
    }

    private Response handleBatchDeletePartition(JsonNode request) {
        String dbName = request.get("DatabaseName").asText();
        String tableName = request.get("TableName").asText();
        List<Map<String, Object>> partitionsToDelete = mapper.convertValue(request.get("PartitionsToDelete"), MAP_LIST);
        List<List<String>> partitionValues = (partitionsToDelete == null ? List.<Map<String, Object>>of() : partitionsToDelete)
                .stream()
                .map(partition -> mapper.convertValue(partition.get("Values"), STRING_LIST))
                .toList();
        return Response.ok(Map.of(
                "Errors", glueService.batchDeletePartitions(dbName, tableName, partitionValues))).build();
    }

    private Response handleSearchTables(JsonNode request) {
        List<GlueService.SearchFilter> filters = request.hasNonNull("Filters")
                ? mapper.convertValue(request.get("Filters"), new TypeReference<List<GlueService.SearchFilter>>() {})
                : null;
        List<GlueService.SearchSort> sortCriteria = request.hasNonNull("SortCriteria")
                ? mapper.convertValue(request.get("SortCriteria"), new TypeReference<List<GlueService.SearchSort>>() {})
                : null;
        GlueService.Page<Table> page = glueService.searchTables(
                request.path("SearchText").asText(null), filters, sortCriteria,
                readMaxResults(request), readNextToken(request));
        List<Table> tables = page.items().stream().map(GlueService::withReadDefaults).toList();
        return Response.ok(pageResponse("TableList", tables, page.nextToken())).build();
    }

    private Response handleDeletePartition(JsonNode request) {
        String dbName = request.get("DatabaseName").asText();
        String tableName = request.get("TableName").asText();
        List<String> partitionValues = mapper.convertValue(request.get("PartitionValues"), STRING_LIST);
        glueService.deletePartition(dbName, tableName, partitionValues);
        return Response.ok().build();
    }

    private Response handleUpdatePartition(JsonNode request) throws Exception {
        String dbName = request.get("DatabaseName").asText();
        String tableName = request.get("TableName").asText();
        List<String> partitionValues = mapper.convertValue(request.get("PartitionValueList"), STRING_LIST);
        Partition partition = mapper.treeToValue(request.get("PartitionInput"), Partition.class);
        glueService.updatePartition(dbName, tableName, partitionValues, partition);
        return Response.ok().build();
    }

    private Response handleUpdateColumnStatisticsForPartition(JsonNode request) {
        String dbName = request.get("DatabaseName").asText();
        String tableName = request.get("TableName").asText();
        List<String> partitionValues = mapper.convertValue(request.get("PartitionValues"), STRING_LIST);
        List<Map<String, Object>> columnStatistics = mapper.convertValue(request.get("ColumnStatisticsList"), MAP_LIST);
        glueService.updateColumnStatisticsForPartition(dbName, tableName, partitionValues, columnStatistics);
        return Response.ok(Map.of("Errors", List.of())).build();
    }

    private Response handleGetColumnStatisticsForPartition(JsonNode request) {
        String dbName = request.get("DatabaseName").asText();
        String tableName = request.get("TableName").asText();
        List<String> partitionValues = mapper.convertValue(request.get("PartitionValues"), STRING_LIST);
        List<String> columnNames = mapper.convertValue(request.get("ColumnNames"), STRING_LIST);
        GlueService.ColumnStatisticsResult result = glueService.getColumnStatisticsForPartition(
                dbName, tableName, partitionValues, columnNames);
        return Response.ok(Map.of(
                "ColumnStatisticsList", result.columnStatisticsList(),
                "Errors", result.errors()))
                .build();
    }

    private Response handleDeleteColumnStatisticsForPartition(JsonNode request) {
        String dbName = request.get("DatabaseName").asText();
        String tableName = request.get("TableName").asText();
        List<String> partitionValues = mapper.convertValue(request.get("PartitionValues"), STRING_LIST);
        String columnName = request.get("ColumnName").asText();
        glueService.deleteColumnStatisticsForPartition(dbName, tableName, partitionValues, columnName);
        return Response.ok().build();
    }

    private Response handleCreateUserDefinedFunction(JsonNode request) throws Exception {
        String dbName = request.get("DatabaseName").asText();
        UserDefinedFunction function = mapper.treeToValue(request.get("FunctionInput"), UserDefinedFunction.class);
        glueService.createUserDefinedFunction(dbName, function);
        return Response.ok().build();
    }

    private Response handleGetUserDefinedFunction(JsonNode request) {
        String dbName = request.get("DatabaseName").asText();
        String functionName = request.get("FunctionName").asText();
        return Response.ok(Map.of(
                "UserDefinedFunction",
                glueService.getUserDefinedFunction(dbName, functionName)))
                .build();
    }

    private Response handleGetUserDefinedFunctions(JsonNode request) {
        String dbName = request.path("DatabaseName").asText(null);
        String pattern = request.path("Pattern").asText(null);
        String functionType = request.path("FunctionType").asText(null);
        GlueService.UserDefinedFunctionPage page = glueService.getUserDefinedFunctions(
                dbName, pattern, functionType, readMaxResults(request), readNextToken(request));
        return Response.ok(pageResponse("UserDefinedFunctions", page.functions(), page.nextToken())).build();
    }

    private Response handleUpdateUserDefinedFunction(JsonNode request) throws Exception {
        String dbName = request.get("DatabaseName").asText();
        String functionName = request.get("FunctionName").asText();
        UserDefinedFunction function = mapper.treeToValue(request.get("FunctionInput"), UserDefinedFunction.class);
        glueService.updateUserDefinedFunction(dbName, functionName, function);
        return Response.ok().build();
    }

    private Response handleDeleteUserDefinedFunction(JsonNode request) {
        String dbName = request.get("DatabaseName").asText();
        String functionName = request.get("FunctionName").asText();
        glueService.deleteUserDefinedFunction(dbName, functionName);
        return Response.ok().build();
    }

    private Response handleCreateRegistry(JsonNode request, String region) {
        String name = request.path("RegistryName").asText(null);
        String description = request.path("Description").asText(null);
        @SuppressWarnings("unchecked")
        Map<String, String> tags = request.has("Tags")
                ? mapper.convertValue(request.get("Tags"), Map.class)
                : null;
        Registry registry = schemaRegistryService.createRegistry(name, description, tags, region);
        return Response.ok(registry).build();
    }

    private Response handleGetRegistry(JsonNode request, String region) throws Exception {
        RegistryId registryId = readRegistryId(request);
        Registry registry = schemaRegistryService.getRegistry(registryId, region);
        return Response.ok(registry).build();
    }

    private Response handleListRegistries(JsonNode request, String region) {
        GlueSchemaRegistryService.Page<Registry> page = schemaRegistryService.listRegistries(region, readMaxResults(request), readNextToken(request));
        return Response.ok(pageResponse("Registries", registryListItems(page.items()), page.nextToken())).build();
    }

    private Response handleUpdateRegistry(JsonNode request, String region) throws Exception {
        RegistryId registryId = readRegistryId(request);
        String description = request.path("Description").asText(null);
        Registry registry = schemaRegistryService.updateRegistry(registryId, description, region);
        return Response.ok(Map.of(
                "RegistryName", registry.getRegistryName(),
                "RegistryArn", registry.getRegistryArn()
        )).build();
    }

    private Response handleDeleteRegistry(JsonNode request, String region) throws Exception {
        RegistryId registryId = readRegistryId(request);
        Registry registry = schemaRegistryService.deleteRegistry(registryId, region);
        return Response.ok(Map.of(
                "RegistryName", registry.getRegistryName(),
                "RegistryArn", registry.getRegistryArn(),
                "Status", registry.getStatus()
        )).build();
    }

    private RegistryId readRegistryId(JsonNode request) throws Exception {
        JsonNode node = request.get("RegistryId");
        if (node == null || node.isNull()) {
            return null;
        }
        return mapper.treeToValue(node, RegistryId.class);
    }

    private SchemaId readSchemaId(JsonNode request) throws Exception {
        JsonNode node = request.get("SchemaId");
        if (node == null || node.isNull()) {
            return null;
        }
        return mapper.treeToValue(node, SchemaId.class);
    }

    @SuppressWarnings("unchecked")
    private Response handleCreateSchema(JsonNode request, String region) throws Exception {
        RegistryId registryId = readRegistryId(request);
        String schemaName = request.path("SchemaName").asText(null);
        String dataFormat = request.path("DataFormat").asText(null);
        String compatibility = request.path("Compatibility").asText(null);
        String description = request.path("Description").asText(null);
        String definition = request.path("SchemaDefinition").asText(null);
        Map<String, String> tags = request.has("Tags")
                ? mapper.convertValue(request.get("Tags"), Map.class)
                : null;
        GlueSchemaRegistryService.SchemaWithFirstVersion result = schemaRegistryService.createSchema(
                registryId, schemaName, dataFormat, compatibility, description, definition, tags, region);
        Schema schema = result.schema();
        SchemaVersion version = result.firstVersion();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("RegistryName", schema.getRegistryName());
        response.put("RegistryArn", schema.getRegistryArn());
        response.put("SchemaName", schema.getSchemaName());
        response.put("SchemaArn", schema.getSchemaArn());
        if (schema.getDescription() != null) response.put("Description", schema.getDescription());
        response.put("DataFormat", schema.getDataFormat());
        response.put("Compatibility", schema.getCompatibility());
        response.put("SchemaCheckpoint", schema.getSchemaCheckpoint());
        response.put("LatestSchemaVersion", schema.getLatestSchemaVersion());
        response.put("NextSchemaVersion", schema.getNextSchemaVersion());
        response.put("SchemaStatus", schema.getSchemaStatus());
        if (schema.getTags() != null) response.put("Tags", schema.getTags());
        response.put("SchemaVersionId", version.getSchemaVersionId());
        response.put("SchemaVersionStatus", version.getStatus());
        return Response.ok(response).build();
    }

    private Response handleRegisterSchemaVersion(JsonNode request, String region) throws Exception {
        SchemaId schemaId = readSchemaId(request);
        String definition = request.path("SchemaDefinition").asText(null);
        SchemaVersion version = schemaRegistryService.registerSchemaVersion(schemaId, definition, region);
        return Response.ok(Map.of(
                "SchemaVersionId", version.getSchemaVersionId(),
                "VersionNumber", version.getVersionNumber(),
                "Status", version.getStatus()
        )).build();
    }

    private Response handleGetSchemaByDefinition(JsonNode request, String region) throws Exception {
        SchemaId schemaId = readSchemaId(request);
        String definition = request.path("SchemaDefinition").asText(null);
        SchemaVersion version = schemaRegistryService.getSchemaByDefinition(schemaId, definition, region);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("SchemaVersionId", version.getSchemaVersionId());
        response.put("SchemaArn", version.getSchemaArn());
        response.put("DataFormat", version.getDataFormat());
        response.put("Status", version.getStatus());
        response.put("CreatedTime", iso(version.getCreatedTime()));
        return Response.ok(response).build();
    }

    private Response handleGetSchemaVersion(JsonNode request, String region) throws Exception {
        String schemaVersionId = request.path("SchemaVersionId").asText(null);
        SchemaId schemaId = readSchemaId(request);
        Long versionNumber = null;
        boolean latestVersion = false;
        JsonNode svn = request.get("SchemaVersionNumber");
        if (svn != null && !svn.isNull()) {
            JsonNode vn = svn.get("VersionNumber");
            if (vn != null && !vn.isNull()) {
                versionNumber = vn.asLong();
            }
            JsonNode lv = svn.get("LatestVersion");
            if (lv != null && !lv.isNull()) {
                latestVersion = lv.asBoolean();
            }
        }
        SchemaVersion version = schemaRegistryService.getSchemaVersion(
                schemaId, schemaVersionId, versionNumber, latestVersion, region);
        return Response.ok(version).build();
    }

    private Response handleGetSchema(JsonNode request, String region) throws Exception {
        SchemaId schemaId = readSchemaId(request);
        Schema schema = schemaRegistryService.getSchema(schemaId, region);
        return Response.ok(schema).build();
    }

    private Response handleUpdateSchema(JsonNode request, String region) throws Exception {
        SchemaId schemaId = readSchemaId(request);
        String compatibility = request.path("Compatibility").asText(null);
        String description = request.path("Description").asText(null);
        Long checkpointVersion = readVersionNumber(request, "SchemaVersionNumber");
        Schema schema = schemaRegistryService.updateSchema(
                schemaId, compatibility, description, checkpointVersion, region);
        return Response.ok(Map.of(
                "SchemaArn", schema.getSchemaArn(),
                "SchemaName", schema.getSchemaName(),
                "RegistryName", schema.getRegistryName()
        )).build();
    }

    private Response handleListSchemas(JsonNode request, String region) throws Exception {
        RegistryId registryId = readRegistryId(request);
        GlueSchemaRegistryService.Page<Schema> page = schemaRegistryService.listSchemas(
                registryId, region, readMaxResults(request), readNextToken(request));
        return Response.ok(pageResponse("Schemas", schemaListItems(page.items()), page.nextToken())).build();
    }

    private Response handleListSchemaVersions(JsonNode request, String region) throws Exception {
        SchemaId schemaId = readSchemaId(request);
        GlueSchemaRegistryService.Page<SchemaVersion> page = schemaRegistryService.listSchemaVersions(
                schemaId, region, readMaxResults(request), readNextToken(request));
        return Response.ok(pageResponse("Schemas", schemaVersionListItems(page.items()), page.nextToken())).build();
    }

    private Response handleDeleteSchema(JsonNode request, String region) throws Exception {
        SchemaId schemaId = readSchemaId(request);
        Schema schema = schemaRegistryService.deleteSchema(schemaId, region);
        return Response.ok(Map.of(
                "SchemaArn", schema.getSchemaArn(),
                "SchemaName", schema.getSchemaName(),
                "Status", schema.getSchemaStatus()
        )).build();
    }

    private Response handleDeleteSchemaVersions(JsonNode request, String region) throws Exception {
        SchemaId schemaId = readSchemaId(request);
        String versions = request.path("Versions").asText(null);
        List<GlueSchemaRegistryService.VersionDeletionResult> results = schemaRegistryService.deleteSchemaVersions(schemaId, versions, region);

        List<Map<String, Object>> errors = new ArrayList<>();
        for (GlueSchemaRegistryService.VersionDeletionResult r : results) {
            if (r.errorCode() != null) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("VersionNumber", r.versionNumber());
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("ErrorCode", r.errorCode());
                details.put("ErrorMessage", r.errorMessage());
                err.put("ErrorDetails", details);
                errors.add(err);
            }
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("SchemaVersionErrors", errors);
        return Response.ok(response).build();
    }

    private Response handleGetSchemaVersionsDiff(JsonNode request, String region) throws Exception {
        SchemaId schemaId = readSchemaId(request);
        Long first = readVersionNumber(request, "FirstSchemaVersionNumber");
        Long second = readVersionNumber(request, "SecondSchemaVersionNumber");
        String diff = schemaRegistryService.getSchemaVersionsDiff(schemaId, first, second, region);
        return Response.ok(Map.of("Diff", diff)).build();
    }

    private Response handleCheckSchemaVersionValidity(JsonNode request) {
        String dataFormat = request.path("DataFormat").asText(null);
        String definition = request.path("SchemaDefinition").asText(null);
        GlueSchemaRegistryService.CheckValidityResult result = schemaRegistryService.checkSchemaVersionValidity(dataFormat, definition);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("Valid", result.valid());
        if (result.error() != null) {
            response.put("Error", result.error());
        }
        return Response.ok(response).build();
    }

    private Long readVersionNumber(JsonNode request, String field) {
        JsonNode node = request.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        JsonNode vn = node.get("VersionNumber");
        if (vn == null || vn.isNull()) {
            return null;
        }
        return vn.asLong();
    }

    private Response handleGetDatabases(JsonNode request, String region) {
        Integer maxResults = Pagination.parseMaxResults(request, "MaxResults", "InvalidInputException");
        String nextToken = Pagination.parseNextToken(request, "NextToken", "InvalidInputException");
        String catalogId = request.path("CatalogId").asText(null);
        GlueService.Page<Database> page = catalogService.isDefaultCatalog(catalogId)
                ? glueService.getDatabases(maxResults, nextToken)
                : catalogService.getDatabases(catalogId, maxResults, nextToken, region);
        return Response.ok(pageResponse("DatabaseList", page.items(), page.nextToken())).build();
    }

    private Integer readMaxResults(JsonNode request) {
        JsonNode node = request.get("MaxResults");
        if (node == null || node.isNull()) {
            return null;
        }
        return node.asInt();
    }

    private String readNextToken(JsonNode request) {
        JsonNode node = request.get("NextToken");
        if (node == null || node.isNull()) {
            return null;
        }
        return node.asText(null);
    }

    private Map<String, Object> pageResponse(String field, List<?> items, String nextToken) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put(field, items);
        if (nextToken != null) {
            response.put("NextToken", nextToken);
        }
        return response;
    }

    private List<Map<String, Object>> registryListItems(List<Registry> registries) {
        return registries.stream().map(this::registryListItem).toList();
    }

    private Map<String, Object> registryListItem(Registry registry) {
        Map<String, Object> item = new LinkedHashMap<>();
        putIfNotNull(item, "RegistryName", registry.getRegistryName());
        putIfNotNull(item, "RegistryArn", registry.getRegistryArn());
        putIfNotNull(item, "Description", registry.getDescription());
        putIfNotNull(item, "Status", registry.getStatus());
        putIfNotNull(item, "CreatedTime", iso(registry.getCreatedTime()));
        putIfNotNull(item, "UpdatedTime", iso(registry.getUpdatedTime()));
        return item;
    }

    private List<Map<String, Object>> schemaListItems(List<Schema> schemas) {
        return schemas.stream().map(this::schemaListItem).toList();
    }

    private Map<String, Object> schemaListItem(Schema schema) {
        Map<String, Object> item = new LinkedHashMap<>();
        putIfNotNull(item, "RegistryName", schema.getRegistryName());
        putIfNotNull(item, "SchemaName", schema.getSchemaName());
        putIfNotNull(item, "SchemaArn", schema.getSchemaArn());
        putIfNotNull(item, "Description", schema.getDescription());
        putIfNotNull(item, "SchemaStatus", schema.getSchemaStatus());
        putIfNotNull(item, "CreatedTime", iso(schema.getCreatedTime()));
        putIfNotNull(item, "UpdatedTime", iso(schema.getUpdatedTime()));
        return item;
    }

    private List<Map<String, Object>> schemaVersionListItems(List<SchemaVersion> versions) {
        return versions.stream().map(this::schemaVersionListItem).toList();
    }

    private Map<String, Object> schemaVersionListItem(SchemaVersion version) {
        Map<String, Object> item = new LinkedHashMap<>();
        putIfNotNull(item, "SchemaArn", version.getSchemaArn());
        putIfNotNull(item, "SchemaVersionId", version.getSchemaVersionId());
        putIfNotNull(item, "VersionNumber", version.getVersionNumber());
        putIfNotNull(item, "Status", version.getStatus());
        putIfNotNull(item, "CreatedTime", iso(version.getCreatedTime()));
        return item;
    }

    private static void putIfNotNull(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    private static DataQualityRuleset.TargetTable readTargetTable(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        return new DataQualityRuleset.TargetTable(node.path("TableName").asText(null),
                node.path("DatabaseName").asText(null), node.path("CatalogId").asText(null));
    }

    private static GlueService.DataQualityRulesetFilter readDataQualityFilter(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        return new GlueService.DataQualityRulesetFilter(node.path("Name").asText(null),
                node.path("Description").asText(null),
                AwsJsonTimestamp.epochSeconds(node, "CreatedBefore", "InvalidInputException"),
                AwsJsonTimestamp.epochSeconds(node, "CreatedAfter", "InvalidInputException"),
                AwsJsonTimestamp.epochSeconds(node, "LastModifiedBefore", "InvalidInputException"),
                AwsJsonTimestamp.epochSeconds(node, "LastModifiedAfter", "InvalidInputException"),
                readTargetTable(node.get("TargetTable")));
    }

    private static Map<String, Object> dataQualityListItem(DataQualityRuleset ruleset) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("Name", ruleset.getName());
        putIfNotNull(item, "Description", ruleset.getDescription());
        item.put("CreatedOn", EpochSeconds.fromInstant(ruleset.getCreatedOn()));
        item.put("LastModifiedOn", EpochSeconds.fromInstant(ruleset.getLastModifiedOn()));
        putIfNotNull(item, "TargetTable", ruleset.getTargetTable());
        putIfNotNull(item, "RuleCount", GlueService.dataQualityRuleCount(ruleset.getRuleset()));
        return item;
    }

    private static String iso(Instant instant) {
        return instant != null ? instant.toString() : null;
    }

    private Response handlePutSchemaVersionMetadata(JsonNode request, String region) {
        String svId = request.path("SchemaVersionId").asText(null);
        JsonNode kv = request.get("MetadataKeyValue");
        String key = kv != null ? kv.path("MetadataKey").asText(null) : null;
        String value = kv != null ? kv.path("MetadataValue").asText(null) : null;
        GlueSchemaRegistryService.MetadataPutResult result = schemaRegistryService.putSchemaVersionMetadata(svId, key, value, region);
        return Response.ok(buildMetadataPutResponse(result)).build();
    }

    private Response handleRemoveSchemaVersionMetadata(JsonNode request, String region) {
        String svId = request.path("SchemaVersionId").asText(null);
        JsonNode kv = request.get("MetadataKeyValue");
        String key = kv != null ? kv.path("MetadataKey").asText(null) : null;
        String value = kv != null ? kv.path("MetadataValue").asText(null) : null;
        GlueSchemaRegistryService.MetadataPutResult result = schemaRegistryService.removeSchemaVersionMetadata(svId, key, value, region);
        return Response.ok(buildMetadataPutResponse(result)).build();
    }

    private Response handleQuerySchemaVersionMetadata(JsonNode request, String region) {
        String svId = request.path("SchemaVersionId").asText(null);
        List<GlueSchemaRegistryService.MetadataKeyValueFilter> filters = new ArrayList<>();
        JsonNode list = request.get("MetadataList");
        if (list != null && list.isArray()) {
            for (JsonNode item : list) {
                String k = item.path("MetadataKey").asText(null);
                String v = item.path("MetadataValue").asText(null);
                filters.add(new GlueSchemaRegistryService.MetadataKeyValueFilter(k, v));
            }
        }
        Map<String, ?> infoMap = schemaRegistryService.querySchemaVersionMetadata(svId, filters, region);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("MetadataInfoMap", infoMap);
        response.put("SchemaVersionId", svId);
        return Response.ok(response).build();
    }

    private Map<String, Object> buildMetadataPutResponse(GlueSchemaRegistryService.MetadataPutResult result) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("SchemaArn", result.version().getSchemaArn());
        response.put("SchemaName", result.schema().getSchemaName());
        response.put("RegistryName", result.schema().getRegistryName());
        response.put("LatestVersion",
                Objects.equals(result.version().getVersionNumber(), result.schema().getLatestSchemaVersion()));
        response.put("SchemaVersionId", result.version().getSchemaVersionId());
        response.put("VersionNumber", result.version().getVersionNumber());
        response.put("MetadataKey", result.metadataKey());
        response.put("MetadataValue", result.metadataValue());
        return response;
    }

    @SuppressWarnings("unchecked")
    private Response handleTagResource(JsonNode request, String region) {
        String arn = request.path("ResourceArn").asText(null);
        Map<String, String> tagsToAdd = request.has("TagsToAdd")
                ? mapper.convertValue(request.get("TagsToAdd"), Map.class)
                : null;
        glueService.tagResource(arn, tagsToAdd, region);
        return Response.ok().build();
    }

    @SuppressWarnings("unchecked")
    private Response handleUntagResource(JsonNode request, String region) {
        String arn = request.path("ResourceArn").asText(null);
        List<String> tagsToRemove = request.has("TagsToRemove")
                ? mapper.convertValue(request.get("TagsToRemove"), List.class)
                : null;
        glueService.untagResource(arn, tagsToRemove, region);
        return Response.ok().build();
    }

    private Response handleCreateConnection(JsonNode request, String region) throws Exception {
        ConnectionInput input = request.hasNonNull("ConnectionInput")
                ? mapper.treeToValue(request.get("ConnectionInput"), ConnectionInput.class)
                : null;
        Map<String, String> tags = request.hasNonNull("Tags")
                ? mapper.convertValue(request.get("Tags"), STRING_MAP)
                : null;
        String status = glueService.createConnection(input, tags, region);
        return Response.ok(Map.of("CreateConnectionStatus", status)).build();
    }

    private Response handleGetConnection(JsonNode request, String authorization, String region) {
        Connection connection = glueService.getConnection(
                request.path("Name").asText(null), request.path("HidePassword").asBoolean(false));
        if (connectionResolver != null) {
            connection = connectionResolver.resolveForCaller(connection, authorization, region);
        }
        return Response.ok(Map.of("Connection", connection)).build();
    }

    private Response handleGetConnections(JsonNode request) {
        JsonNode filter = request.path("Filter");
        List<String> matchCriteria = filter.hasNonNull("MatchCriteria")
                ? mapper.convertValue(filter.get("MatchCriteria"), STRING_LIST)
                : null;
        String connectionType = filter.path("ConnectionType").asText(null);
        Integer schemaVersion = filter.hasNonNull("ConnectionSchemaVersion")
                ? filter.get("ConnectionSchemaVersion").asInt()
                : null;
        GlueService.Page<Connection> page = glueService.getConnections(
                matchCriteria, connectionType, schemaVersion,
                request.path("HidePassword").asBoolean(false),
                readMaxResults(request), readNextToken(request));
        return Response.ok(pageResponse("ConnectionList", page.items(), page.nextToken())).build();
    }

    private Response handleUpdateConnection(JsonNode request, String region) throws Exception {
        ConnectionInput input = request.hasNonNull("ConnectionInput")
                ? mapper.treeToValue(request.get("ConnectionInput"), ConnectionInput.class)
                : null;
        glueService.updateConnection(request.path("Name").asText(null), input, region);
        return Response.ok(Map.of()).build();
    }

    private Response handleTestConnection(JsonNode request) {
        JsonNode input = request.path("TestConnectionInput");
        Map<String, String> properties = input.hasNonNull("ConnectionProperties")
                ? mapper.convertValue(input.get("ConnectionProperties"), STRING_MAP)
                : null;
        glueService.testConnection(
                request.path("ConnectionName").asText(null),
                input.path("ConnectionType").asText(null),
                properties);
        return Response.ok(Map.of()).build();
    }

    private JobRun jobRunOverrides(JsonNode request) throws Exception {
        JobRun overrides = new JobRun();
        if (request.hasNonNull("Arguments")) {
            overrides.setArguments(mapper.convertValue(request.get("Arguments"), STRING_MAP));
        }
        if (request.hasNonNull("AllocatedCapacity")) {
            overrides.setAllocatedCapacity(request.get("AllocatedCapacity").asInt());
        }
        if (request.hasNonNull("Timeout")) {
            overrides.setTimeout(request.get("Timeout").asInt());
        }
        if (request.hasNonNull("MaxCapacity")) {
            overrides.setMaxCapacity(request.get("MaxCapacity").asDouble());
        }
        if (request.hasNonNull("WorkerType")) {
            overrides.setWorkerType(request.get("WorkerType").asText());
        }
        if (request.hasNonNull("NumberOfWorkers")) {
            overrides.setNumberOfWorkers(request.get("NumberOfWorkers").asInt());
        }
        if (request.hasNonNull("SecurityConfiguration")) {
            overrides.setSecurityConfiguration(request.get("SecurityConfiguration").asText());
        }
        if (request.hasNonNull("NotificationProperty")) {
            overrides.setNotificationProperty(
                    mapper.treeToValue(request.get("NotificationProperty"), NotificationProperty.class));
        }
        if (request.hasNonNull("ExecutionClass")) {
            overrides.setExecutionClass(request.get("ExecutionClass").asText());
        }
        if (request.hasNonNull("JobRunQueuingEnabled")) {
            overrides.setJobRunQueuingEnabled(request.get("JobRunQueuingEnabled").asBoolean());
        }
        return overrides;
    }

    private Response handleBatchStopJobRun(JsonNode request) {
        List<String> runIds = request.hasNonNull("JobRunIds")
                ? mapper.convertValue(request.get("JobRunIds"), STRING_LIST)
                : null;
        GlueJobRunService.StopResult result =
                jobRunService.batchStopJobRun(request.path("JobName").asText(null), runIds);
        List<Map<String, Object>> submissions = new ArrayList<>();
        for (GlueJobRunService.StoppedRun stopped : result.stopped()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("JobName", stopped.jobName());
            entry.put("JobRunId", stopped.jobRunId());
            submissions.add(entry);
        }
        List<Map<String, Object>> errors = new ArrayList<>();
        for (GlueJobRunService.StopError error : result.errors()) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("ErrorCode", error.errorCode());
            detail.put("ErrorMessage", error.errorMessage());
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("JobName", error.jobName());
            entry.put("JobRunId", error.jobRunId());
            entry.put("ErrorDetail", detail);
            errors.add(entry);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("SuccessfulSubmissions", submissions);
        response.put("Errors", errors);
        return Response.ok(response).build();
    }

    private Response handleGetTags(JsonNode request, String region) {
        String arn = request.path("ResourceArn").asText(null);
        Map<String, String> tags = glueService.getTags(arn, region);
        return Response.ok(Map.of("Tags", tags)).build();
    }

    private Job toDomain(CreateJobRequest req) {
        Job job = new Job();
        job.setName(req.getName());
        job.setAllocatedCapacity(req.getAllocatedCapacity());
        job.setCodeGenConfigurationNodes(req.getCodeGenConfigurationNodes());
        job.setCommand(req.getCommand());
        job.setConnections(req.getConnections());
        job.setDefaultArguments(req.getDefaultArguments());
        job.setDescription(req.getDescription());
        job.setExecutionClass(req.getExecutionClass());
        job.setExecutionProperty(req.getExecutionProperty());
        job.setGlueVersion(req.getGlueVersion());
        job.setJobMode(req.getJobMode());
        job.setJobRunQueuingEnabled(req.getJobRunQueuingEnabled());
        job.setLogUri(req.getLogUri());
        job.setMaintenanceWindow(req.getMaintenanceWindow());
        job.setMaxCapacity(req.getMaxCapacity());
        job.setMaxRetries(req.getMaxRetries());
        job.setNonOverridableArguments(req.getNonOverridableArguments());
        job.setNotificationProperty(req.getNotificationProperty());
        job.setNumberOfWorkers(req.getNumberOfWorkers());
        job.setRole(req.getRole());
        job.setSecurityConfiguration(req.getSecurityConfiguration());
        job.setTimeout(req.getTimeout());
        job.setWorkerType(req.getWorkerType());
        return job;
    }

    private Crawler toDomain(CreateCrawlerRequest req) {
        Crawler crawler = new Crawler();
        crawler.setName(req.getName());
        crawler.setClassifiers(req.getClassifiers());
        crawler.setConfiguration(req.getConfiguration());
        crawler.setCrawlerSecurityConfiguration(req.getCrawlerSecurityConfiguration());
        crawler.setDatabaseName(req.getDatabaseName());
        crawler.setDescription(req.getDescription());
        crawler.setLakeFormationConfiguration(req.getLakeFormationConfiguration());
        crawler.setLineageConfiguration(req.getLineageConfiguration());
        crawler.setRecrawlPolicy(req.getRecrawlPolicy());
        crawler.setRole(req.getRole());
        crawler.setSchemaChangePolicy(req.getSchemaChangePolicy());
        crawler.setTablePrefix(req.getTablePrefix());
        crawler.setTargets(req.getTargets());
        if (req.getSchedule() != null && !req.getSchedule().isBlank()) {
            Schedule schedule = new Schedule();
            schedule.setScheduleExpression(req.getSchedule());
            schedule.setState("SCHEDULED");
            crawler.setSchedule(schedule);
        }
        return crawler;
    }

    private Crawler toDomain(UpdateCrawlerRequest req) {
        Crawler crawler = new Crawler();
        crawler.setName(req.getName());
        crawler.setClassifiers(req.getClassifiers());
        crawler.setConfiguration(req.getConfiguration());
        crawler.setCrawlerSecurityConfiguration(req.getCrawlerSecurityConfiguration());
        crawler.setDatabaseName(req.getDatabaseName());
        crawler.setDescription(req.getDescription());
        crawler.setLakeFormationConfiguration(req.getLakeFormationConfiguration());
        crawler.setLineageConfiguration(req.getLineageConfiguration());
        crawler.setRecrawlPolicy(req.getRecrawlPolicy());
        crawler.setRole(req.getRole());
        crawler.setSchemaChangePolicy(req.getSchemaChangePolicy());
        crawler.setTablePrefix(req.getTablePrefix());
        crawler.setTargets(req.getTargets());
        if (req.getSchedule() != null && !req.getSchedule().isBlank()) {
            Schedule schedule = new Schedule();
            schedule.setScheduleExpression(req.getSchedule());
            schedule.setState("SCHEDULED");
            crawler.setSchedule(schedule);
        }
        return crawler;
    }
}
