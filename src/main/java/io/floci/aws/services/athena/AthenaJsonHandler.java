package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ClientTokens;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.athena.model.CreateWorkGroupRequest;
import io.floci.aws.services.athena.model.NamedQuery;
import io.floci.aws.services.athena.model.QueryExecution;
import io.floci.aws.services.athena.model.QueryExecutionContext;
import io.floci.aws.services.athena.model.ResultConfiguration;
import io.floci.aws.services.athena.model.ResultSet;
import io.floci.aws.services.athena.model.UpdateWorkGroupRequest;
import io.floci.aws.services.athena.model.WorkGroupTag;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@ApplicationScoped
public class AthenaJsonHandler {

    private final AthenaService athenaService;
    private final AthenaNamedQueryService namedQueryService;
    private final AthenaPreparedStatements preparedStatements;
    private final ObjectMapper mapper;
    private final ClientTokens clientTokens;

    @Inject
    public AthenaJsonHandler(AthenaService athenaService, AthenaNamedQueryService namedQueryService,
                             AthenaPreparedStatements preparedStatements, ObjectMapper mapper,
                             ClientTokens clientTokens) {
        this.athenaService = athenaService;
        this.namedQueryService = namedQueryService;
        this.preparedStatements = preparedStatements;
        this.mapper = mapper;
        this.clientTokens = clientTokens;
    }

    public Response handle(String action, JsonNode request, String region) throws Exception {
        AthenaRequestShapes.check(action, request);
        return switch (action) {
            case "CreateNamedQuery" -> {
                String id = namedQueryService.createNamedQuery(region, text(request, "Name"),
                        text(request, "Database"), text(request, "QueryString"),
                        text(request, "Description"), text(request, "WorkGroup"),
                        text(request, "ClientRequestToken"));
                yield Response.ok(Map.of("NamedQueryId", id)).build();
            }
            case "GetNamedQuery" -> Response.ok(Map.of("NamedQuery",
                    namedQueryService.getNamedQuery(region, text(request, "NamedQueryId")))).build();
            case "BatchGetNamedQuery" -> {
                JsonNode ids = request.get("NamedQueryIds");
                List<String> queryIds = new ArrayList<>();
                for (JsonNode id : ids) {
                    queryIds.add(id.stringValue(null));
                }
                yield Response.ok(namedQueryService.batchGetNamedQuery(region, queryIds)).build();
            }
            case "CreatePreparedStatement" -> {
                String group = text(request, "WorkGroup");
                athenaService.changeInWorkGroup(region, group, () -> preparedStatements.create(region, group,
                        text(request, "StatementName"), text(request, "QueryStatement"),
                        text(request, "Description")));
                yield Response.ok(Map.of()).build();
            }
            case "UpdatePreparedStatement" -> {
                String group = text(request, "WorkGroup");
                athenaService.changeInWorkGroup(region, group, () -> preparedStatements.update(region, group,
                        text(request, "StatementName"), text(request, "QueryStatement"),
                        text(request, "Description")));
                yield Response.ok(Map.of()).build();
            }
            case "DeletePreparedStatement" -> {
                String group = text(request, "WorkGroup");
                athenaService.changeInWorkGroup(region, group,
                        () -> preparedStatements.delete(region, group, text(request, "StatementName")));
                yield Response.ok(Map.of()).build();
            }
            case "GetPreparedStatement" -> Response.ok(Map.of("PreparedStatement", preparedStatements.get(region,
                    preparedStatementGroup(request, region), text(request, "StatementName")))).build();
            case "BatchGetPreparedStatement" -> Response.ok(preparedStatements.batchGet(region,
                    preparedStatementGroup(request, region), strings(request, "PreparedStatementNames"))).build();
            case "ListPreparedStatements" -> Response.ok(preparedStatements.list(region,
                    preparedStatementGroup(request, region),
                    Pagination.parseMaxResults(request, "MaxResults", "InvalidRequestException"),
                    text(request, "NextToken"))).build();
            case "ListNamedQueries" -> {
                PaginatedResult<NamedQuery> page = namedQueryService.listNamedQueries(region,
                        text(request, "WorkGroup"),
                        Pagination.parseMaxResults(request, "MaxResults", "InvalidRequestException"),
                        Pagination.parseNextToken(request, "NextToken", "InvalidRequestException"));
                yield listing("NamedQueryIds", page.items().stream().map(NamedQuery::namedQueryId).toList(),
                        page.nextToken());
            }
            case "UpdateNamedQuery" -> {
                namedQueryService.updateNamedQuery(region, text(request, "NamedQueryId"),
                        text(request, "Name"), text(request, "QueryString"),
                        text(request, "Description"));
                yield Response.ok().build();
            }
            case "DeleteNamedQuery" -> {
                namedQueryService.deleteNamedQuery(region, text(request, "NamedQueryId"));
                yield Response.ok().build();
            }
            case "StartQueryExecution" -> {
                String id = clientTokens.once(
                        ClientTokens.Request.of("athena:StartQueryExecution", region, request, "ClientRequestToken"),
                        () -> new AwsException("InvalidRequestException",
                                "ClientRequestToken has already been used with different parameters.", 400),
                        () -> startQueryExecution(request));
                yield Response.ok(Map.of("QueryExecutionId", id)).build();
            }
            case "GetQueryExecution" -> {
                String id = JsonNodes.asText(request.get("QueryExecutionId"));
                QueryExecution execution = athenaService.getQueryExecution(region, id);
                yield Response.ok(Map.of("QueryExecution", snapshot(execution))).build();
            }
            case "BatchGetQueryExecution" -> {
                AthenaService.BatchedQueryExecutions batch = athenaService.batchGetQueryExecution(region,
                        strings(request, "QueryExecutionIds"));
                yield Response.ok(Map.of(
                        "QueryExecutions", batch.found().stream().map(this::snapshot).toList(),
                        "UnprocessedQueryExecutionIds", batch.missing().stream()
                                .map(id -> Map.of("QueryExecutionId", id, "ErrorCode", "QUERY_EXECUTION_NOT_FOUND",
                                        "ErrorMessage", "QueryExecution " + id + " was not found"))
                                .toList())).build();
            }
            case "GetQueryResults" -> {
                String id = JsonNodes.asText(request.get("QueryExecutionId"));
                ResultSet results = athenaService.getQueryResults(region, id);
                yield Response.ok(Map.of("ResultSet", results)).build();
            }
            case "ListQueryExecutions" -> {
                Integer maxResults = Pagination.parseMaxResults(request, "MaxResults", "InvalidRequestException");
                String nextToken = Pagination.parseNextToken(request, "NextToken", "InvalidRequestException");
                JsonNode workGroup = request.get("WorkGroup");
                if (workGroup != null && !workGroup.isNull() && !workGroup.isString()) {
                    throw new AwsException("InvalidRequestException", "WorkGroup must be a string.", 400);
                }
                PaginatedResult<QueryExecution> page = athenaService.listQueryExecutionsPage(
                        region, text(request, "WorkGroup"), maxResults, nextToken);
                yield listing("QueryExecutionIds", page.items().stream().map(QueryExecution::getQueryExecutionId).toList(),
                        page.nextToken());
            }
            case "StopQueryExecution" -> {
                athenaService.stopQueryExecution(region, JsonNodes.asText(request.get("QueryExecutionId")));
                yield Response.ok(Map.of()).build();
            }
            case "GetWorkGroup" -> {
                String named = text(request, "WorkGroup");
                String name = named != null ? named : "primary";
                yield Response.ok(Map.of("WorkGroup", athenaService.getWorkGroup(name, region))).build();
            }
            case "ListWorkGroups" -> {
                JsonNode maxResults = request.get("MaxResults");
                if (maxResults != null && (!maxResults.isIntegralNumber() || !JsonNodes.canConvertToInt(maxResults))) {
                    throw new AwsException("InvalidRequestException", "Invalid MaxResults", 400);
                }
                int pageSize = maxResults == null ? AthenaService.DEFAULT_PAGE_SIZE : JsonNodes.asInt(maxResults, 0);
                String nextToken = request.hasNonNull("NextToken") ? JsonNodes.asText(request.get("NextToken")) : null;
                PaginatedResult<Map<String, Object>> page = athenaService.listWorkGroupsPage(region, pageSize, nextToken);
                yield listing("WorkGroups", page.items(), page.nextToken());
            }
            case "CreateWorkGroup" -> {
                CreateWorkGroupRequest createRequest = mapper.treeToValue(request, CreateWorkGroupRequest.class);
                athenaService.createWorkGroup(createRequest, region);
                yield Response.ok(Map.of()).build();
            }
            case "UpdateWorkGroup" -> {
                UpdateWorkGroupRequest updateRequest = mapper.treeToValue(request, UpdateWorkGroupRequest.class);
                athenaService.updateWorkGroup(updateRequest, region);
                yield Response.ok(Map.of()).build();
            }
            case "ListDataCatalogs" -> {
                Integer maxResults = Pagination.parseMaxResults(request, "MaxResults", "InvalidRequestException");
                String nextToken = Pagination.parseNextToken(request, "NextToken", "InvalidRequestException");
                PaginatedResult<Map<String, Object>> page = athenaService.listDataCatalogsPage(region, maxResults, nextToken);
                yield listing("DataCatalogsSummary", page.items(), page.nextToken());
            }
            case "GetDataCatalog" -> Response.ok(
                    Map.of("DataCatalog", athenaService.getDataCatalog(region, text(request, "Name")))).build();
            case "CreateDataCatalog" -> {
                Map<String, Object> catalog = athenaService.createDataCatalog(region,
                        text(request, "Name"),
                        text(request, "Type"),
                        text(request, "Description"),
                        parameters(request),
                        tags(request));
                yield Response.ok(Map.of("DataCatalog", catalog)).build();
            }
            case "UpdateDataCatalog" -> {
                athenaService.updateDataCatalog(region,
                        text(request, "Name"),
                        text(request, "Type"),
                        text(request, "Description"),
                        parameters(request));
                yield Response.ok(Map.of()).build();
            }
            case "DeleteDataCatalog" -> Response.ok(
                    Map.of("DataCatalog", athenaService.deleteDataCatalog(region, text(request, "Name")))).build();
            case "TagResource" -> {
                athenaService.tagResource(text(request, "ResourceARN"), tags(request));
                yield Response.ok(Map.of()).build();
            }
            case "UntagResource" -> {
                athenaService.untagResource(text(request, "ResourceARN"), strings(request, "TagKeys"));
                yield Response.ok(Map.of()).build();
            }
            case "ListDatabases" -> {
                String catalog = catalogName(request);
                athenaService.requireGlueCatalog(region, catalog);
                PaginatedResult<Map<String, Object>> page = athenaService.listDatabases(region, catalog,
                        strings(request, "AttributesToGet"),
                        Pagination.parseMaxResults(request, "MaxResults", "InvalidRequestException"),
                        Pagination.parseNextToken(request, "NextToken", "InvalidRequestException"));
                yield listing("DatabaseList", page.items(), page.nextToken());
            }
            case "GetDatabase" -> {
                String catalog = catalogName(request);
                athenaService.requireGlueCatalog(region, catalog);
                yield Response.ok(Map.of("Database", athenaService.getDatabase(text(request, "DatabaseName")))).build();
            }
            case "ListTableMetadata" -> {
                String catalog = catalogName(request);
                athenaService.requireGlueCatalog(region, catalog);
                String database = JsonNodes.asText(request.path("DatabaseName"), JsonNodes.asText(request.path("Database"), ""));
                PaginatedResult<Map<String, Object>> page = athenaService.listTableMetadata(region, catalog, database,
                        text(request, "Expression"),
                        strings(request, "AttributesToGet"),
                        Pagination.parseMaxResults(request, "MaxResults", "InvalidRequestException"),
                        Pagination.parseNextToken(request, "NextToken", "InvalidRequestException"));
                yield listing("TableMetadataList", page.items(), page.nextToken());
            }
            case "GetTableMetadata" -> {
                String catalog = catalogName(request);
                athenaService.requireGlueCatalog(region, catalog);
                String database = JsonNodes.asText(request.path("DatabaseName"), JsonNodes.asText(request.path("Database"), ""));
                String tableName = JsonNodes.asText(request.get("TableName"));
                yield Response.ok(Map.of("TableMetadata", athenaService.getTableMetadata(catalog, database, tableName))).build();
            }
            case "ListTagsForResource" -> {
                String resourceArn = JsonNodes.asText(request.path("ResourceARN"), null);
                yield Response.ok(Map.of("Tags", athenaService.listTagsForResource(resourceArn))).build();
            }
            case "DeleteWorkGroup" -> {
                String wg = text(request, "WorkGroup");
                namedQueryService.deleteWorkGroup(region, wg, JsonNodes.asBoolean(request.path("RecursiveDeleteOption"), false));
                yield Response.ok(Map.of()).build();
            }
            default -> throw new AwsException("InvalidAction", "Action " + action + " is not supported", 400);
        };
    }

    private String startQueryExecution(JsonNode request) {
        String query = JsonNodes.asText(request.get("QueryString"));
        String named = text(request, "WorkGroup");
        String workGroup = named != null ? named : "primary";

        QueryExecutionContext context = null;
        if (request.has("QueryExecutionContext")) {
            context = mapper.treeToValue(request.get("QueryExecutionContext"), QueryExecutionContext.class);
        }

        ResultConfiguration resultConfiguration = null;
        if (request.has("ResultConfiguration")) {
            resultConfiguration = mapper.treeToValue(request.get("ResultConfiguration"), ResultConfiguration.class);
        }

        return athenaService.startQueryExecution(query, workGroup, context, resultConfiguration,
                strings(request, "ExecutionParameters"));
    }

    private JsonNode snapshot(QueryExecution execution) {
        // Completion, failure and cancellation update the status under this lock.
        synchronized (execution) {
            return mapper.valueToTree(execution);
        }
    }

    /** The workgroup whose prepared statements a request reads, refused when it does not exist. */
    private String preparedStatementGroup(JsonNode request, String region) {
        return athenaService.requireStoredWorkGroup(region, text(request, "WorkGroup")).getName();
    }

    /** A page of a listing under {@code member}, with a NextToken unless it is the last one. */
    private static Response listing(String member, List<?> items, String nextToken) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put(member, items);
        if (nextToken != null) {
            response.put("NextToken", nextToken);
        }
        return Response.ok(response).build();
    }

    private static String text(JsonNode request, String field) {
        JsonNode node = request.get(field);
        return node == null || node.isNull() ? null : JsonNodes.asText(node);
    }

    private static String catalogName(JsonNode request) {
        String named = text(request, "CatalogName");
        return named != null ? named : AthenaService.DEFAULT_CATALOG;
    }

    private static Map<String, String> parameters(JsonNode request) {
        JsonNode node = request.get("Parameters");
        if (node == null || !node.isObject()) {
            return Map.of();
        }
        Map<String, String> parameters = new LinkedHashMap<>();
        node.properties().iterator().forEachRemaining(entry -> parameters.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return parameters;
    }

    private static List<WorkGroupTag> tags(JsonNode request) {
        JsonNode node = request.get("Tags");
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<WorkGroupTag> tags = new ArrayList<>();
        for (JsonNode tag : node) {
            tags.add(new WorkGroupTag(text(tag, "Key"), text(tag, "Value")));
        }
        return tags;
    }

    /** The strings of the list member {@code field}, such as {@code TagKeys}; none when it is absent. */
    private static List<String> strings(JsonNode request, String field) {
        JsonNode node = request.get(field);
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> strings = new ArrayList<>();
        for (JsonNode string : node) {
            strings.add(JsonNodes.asText(string));
        }
        return strings;
    }
}
