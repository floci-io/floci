package io.floci.aws.services.bcmdataexports;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.bcmdataexports.model.DataQuery;
import io.floci.aws.services.bcmdataexports.model.DestinationConfiguration;
import io.floci.aws.services.bcmdataexports.model.Export;
import io.floci.aws.services.bcmdataexports.model.ExportExecution;
import io.floci.aws.services.bcmdataexports.model.RefreshCadence;
import io.floci.aws.services.cur.CurEmissionScheduler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JSON 1.1 handler for AWS BCM Data Exports operations.
 * Dispatches {@code X-Amz-Target: AWSBillingAndCostManagementDataExports.*}
 * actions to {@link BcmDataExportsService}.
 */
@ApplicationScoped
public class BcmDataExportsJsonHandler {

    private static final Logger LOG = Logger.getLogger(BcmDataExportsJsonHandler.class);

    private final BcmDataExportsService service;
    private final ObjectMapper objectMapper;
    private final CurEmissionScheduler scheduler;

    @Inject
    public BcmDataExportsJsonHandler(BcmDataExportsService service,
                                     ObjectMapper objectMapper,
                                     CurEmissionScheduler scheduler) {
        this.service = service;
        this.objectMapper = objectMapper;
        this.scheduler = scheduler;
    }

    public Response handle(String action, JsonNode request, String region) {
        LOG.debugv("BcmDataExports action: {0}", action);
        return switch (action) {
            case "CreateExport" -> handleCreate(request, region);
            case "GetExport" -> handleGet(request);
            case "ListExports" -> handleList(request);
            case "UpdateExport" -> handleUpdate(request);
            case "DeleteExport" -> handleDelete(request);
            case "ListExecutions" -> handleListExecutions(request);
            case "GetExecution" -> handleGetExecution(request);
            case "GetTable" -> handleGetTable(request);
            case "ListTables" -> handleListTables(request);
            case "TagResource" -> handleTagResource(request);
            case "UntagResource" -> handleUntagResource(request);
            case "ListTagsForResource" -> handleListTagsForResource(request);
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnknownOperationException",
                            "Unknown operation: AWSBillingAndCostManagementDataExports." + action))
                    .build();
        };
    }

    private Response handleCreate(JsonNode request, String region) {
        Export incoming = parseExport(request.path("Export"));
        Map<String, String> tags = parseResourceTags(request.path("ResourceTags"));
        Export created = service.createExport(incoming, tags, region);
        try {
            scheduler.emitForExportSync(created, region, "USER");
        } catch (RuntimeException e) {
            LOG.warnv(e, "Synchronous emission failed for {0}; export still created.", created.getName());
        }
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ExportArn", created.getExportArn());
        return Response.ok(response).build();
    }

    private Response handleGet(JsonNode request) {
        String arn = stringOrNull(request, "ExportArn");
        Export export = service.getExport(arn);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Export", serializeExport(export));
        return Response.ok(response).build();
    }

    private Response handleList(JsonNode request) {
        PaginatedResult<Export> page = service.listExports(
                Pagination.parseMaxResults(request, "MaxResults", "ValidationException"),
                Pagination.parseNextToken(request, "NextToken", "ValidationException"));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("Exports");
        for (Export export : page.items()) {
            arr.add(serializeExportReference(export));
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleUpdate(JsonNode request) {
        String arn = stringOrNull(request, "ExportArn");
        Export incoming = parseExport(request.path("Export"));
        Export updated = service.updateExport(arn, incoming);
        try {
            scheduler.emitForExportSync(updated, null, "USER");
        } catch (RuntimeException e) {
            LOG.warnv(e, "Synchronous emission failed for {0}; export still updated.", updated.getExportArn());
        }
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ExportArn", updated.getExportArn());
        return Response.ok(response).build();
    }

    private Response handleDelete(JsonNode request) {
        String arn = stringOrNull(request, "ExportArn");
        service.deleteExport(arn);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ExportArn", arn == null ? "" : arn);
        return Response.ok(response).build();
    }

    private Response handleListExecutions(JsonNode request) {
        String arn = stringOrNull(request, "ExportArn");
        PaginatedResult<ExportExecution> page = service.listExecutions(arn,
                Pagination.parseMaxResults(request, "MaxResults", "ValidationException"),
                Pagination.parseNextToken(request, "NextToken", "ValidationException"));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("Executions");
        for (ExportExecution exec : page.items()) {
            arr.add(serializeExecution(exec));
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleGetExecution(JsonNode request) {
        String arn = stringOrNull(request, "ExportArn");
        String executionId = stringOrNull(request, "ExecutionId");
        ExportExecution exec = service.getExecution(arn, executionId);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ExportArn", arn);
        response.set("Execution", serializeExecution(exec));
        return Response.ok(response).build();
    }

    private Response handleGetTable(JsonNode request) {
        BcmDataExportsRequestShapes.check("GetTable", request);
        BcmDataExportsTables.Table table = BcmDataExportsTables.table(JsonNodes.asText(request.path("TableName")));
        Map<String, String> requested = new LinkedHashMap<>();
        request.path("TableProperties").properties()
                .forEach(property -> requested.put(property.getKey(), JsonNodes.asText(property.getValue())));
        Map<String, String> configured = table.configured(requested);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("TableName", table.name()).put("Description", table.description());
        ObjectNode properties = response.putObject("TableProperties");
        configured.forEach(properties::put);
        ArrayNode schema = response.putArray("Schema");
        for (BcmDataExportsTables.Column column : table.schema(configured)) {
            ObjectNode node = schema.addObject().put("Name", column.name()).put("Description", column.description());
            if (column.type() != null) {
                node.put("Type", column.type());
            }
        }
        return Response.ok(response).build();
    }

    private Response handleListTables(JsonNode request) {
        BcmDataExportsRequestShapes.check("ListTables", request);
        PaginatedResult<BcmDataExportsTables.Table> page = BcmDataExportsTables.list(
                Pagination.parseMaxResults(request, "MaxResults", "ValidationException"),
                Pagination.parseNextToken(request, "NextToken", "ValidationException"));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode tables = response.putArray("Tables");
        for (BcmDataExportsTables.Table table : page.items()) {
            ArrayNode properties = tables.addObject().put("TableName", table.name())
                    .put("Description", table.description()).putArray("TableProperties");
            for (BcmDataExportsTables.Property property : table.properties()) {
                ObjectNode node = properties.addObject().put("Name", property.name())
                        .put("Description", property.description());
                if (property.defaultValue() != null) {
                    node.put("DefaultValue", property.defaultValue());
                }
                ArrayNode values = node.putArray("ValidValues");
                property.validValues().forEach(values::add);
            }
            if (table.properties().isEmpty()) {
                // AWS lists a table without configurations with one empty property.
                properties.addObject();
            }
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleTagResource(JsonNode request) {
        BcmDataExportsRequestShapes.check("TagResource", request);
        service.tagResource(JsonNodes.asText(request.path("ResourceArn")), distinctTags(request));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUntagResource(JsonNode request) {
        BcmDataExportsRequestShapes.check("UntagResource", request);
        List<String> keys = request.path("ResourceTagKeys").valueStream().map(JsonNodes::asText).toList();
        service.untagResource(JsonNodes.asText(request.path("ResourceArn")), keys);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListTagsForResource(JsonNode request) {
        BcmDataExportsRequestShapes.check("ListTagsForResource", request);
        PaginatedResult<Map.Entry<String, String>> page = service.listTagsForResource(
                JsonNodes.asText(request.path("ResourceArn")),
                Pagination.parseMaxResults(request, "MaxResults", "ValidationException"),
                Pagination.parseNextToken(request, "NextToken", "ValidationException"));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode tags = response.putArray("ResourceTags");
        for (Map.Entry<String, String> tag : page.items()) {
            tags.addObject().put("Key", tag.getKey()).put("Value", tag.getValue());
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private static Map<String, String> distinctTags(JsonNode request) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (JsonNode tag : request.path("ResourceTags")) {
            String key = JsonNodes.asText(tag.path("Key"));
            if (tags.putIfAbsent(key, JsonNodes.asText(tag.path("Value"))) != null) {
                throw new AwsException("ValidationException", "ResourceTags has the key " + key + " more than once.", 400);
            }
        }
        return tags;
    }

    private Export parseExport(JsonNode node) {
        if (node == null || !node.isObject() || node.isEmpty()) {
            throw new AwsException("ValidationException", "Export is required.", 400);
        }
        Export e = new Export();
        e.setName(stringOrNull(node, "Name"));
        e.setDescription(stringOrNull(node, "Description"));
        e.setDataQuery(parseDataQuery(node.path("DataQuery")));
        e.setDestinationConfigurations(parseDestination(node.path("DestinationConfigurations")));
        e.setRefreshCadence(parseRefreshCadence(node.path("RefreshCadence")));
        return e;
    }

    private DataQuery parseDataQuery(JsonNode node) {
        if (!node.isObject() || node.isEmpty()) {
            return null;
        }
        DataQuery dq = new DataQuery();
        dq.setQueryStatement(stringOrNull(node, "QueryStatement"));
        JsonNode tableConfigs = node.path("TableConfigurations");
        if (tableConfigs.isObject()) {
            Map<String, Map<String, String>> result = new LinkedHashMap<>();
            Iterator<Map.Entry<String, JsonNode>> tables = tableConfigs.properties().iterator();
            while (tables.hasNext()) {
                Map.Entry<String, JsonNode> table = tables.next();
                Map<String, String> props = new LinkedHashMap<>();
                Iterator<Map.Entry<String, JsonNode>> propIter = table.getValue().properties().iterator();
                while (propIter.hasNext()) {
                    Map.Entry<String, JsonNode> prop = propIter.next();
                    props.put(prop.getKey(), JsonNodes.asText(prop.getValue()));
                }
                result.put(table.getKey(), props);
            }
            dq.setTableConfigurations(result);
        }
        return dq;
    }

    private DestinationConfiguration parseDestination(JsonNode node) {
        if (!node.isObject() || node.isEmpty()) {
            return null;
        }
        DestinationConfiguration dest = new DestinationConfiguration();
        JsonNode s3Node = node.path("S3Destination");
        if (s3Node.isObject() && !s3Node.isEmpty()) {
            DestinationConfiguration.S3Destination s3 = new DestinationConfiguration.S3Destination();
            s3.setS3Bucket(stringOrNull(s3Node, "S3Bucket"));
            s3.setS3Prefix(stringOrNull(s3Node, "S3Prefix"));
            s3.setS3Region(stringOrNull(s3Node, "S3Region"));
            JsonNode outNode = s3Node.path("S3OutputConfigurations");
            if (outNode.isObject() && !outNode.isEmpty()) {
                DestinationConfiguration.S3OutputConfigurations out = new DestinationConfiguration.S3OutputConfigurations();
                out.setCompression(stringOrNull(outNode, "Compression"));
                out.setFormat(stringOrNull(outNode, "Format"));
                out.setOutputType(stringOrNull(outNode, "OutputType"));
                out.setOverwrite(stringOrNull(outNode, "Overwrite"));
                s3.setS3OutputConfigurations(out);
            }
            dest.setS3Destination(s3);
        }
        return dest;
    }

    private RefreshCadence parseRefreshCadence(JsonNode node) {
        if (!node.isObject() || node.isEmpty()) {
            return null;
        }
        RefreshCadence cadence = new RefreshCadence();
        cadence.setFrequency(stringOrNull(node, "Frequency"));
        return cadence;
    }

    private Map<String, String> parseResourceTags(JsonNode node) {
        Map<String, String> out = new HashMap<>();
        if (node.isArray()) {
            for (JsonNode entry : node) {
                String key = stringOrNull(entry, "Key");
                String value = stringOrNull(entry, "Value");
                if (key != null) {
                    out.put(key, value == null ? "" : value);
                }
            }
        }
        return out;
    }

    private ObjectNode serializeExport(Export e) {
        ObjectNode out = objectMapper.createObjectNode();
        out.put("ExportArn", e.getExportArn());
        out.put("Name", e.getName());
        if (e.getDescription() != null) {
            out.put("Description", e.getDescription());
        }
        if (e.getDataQuery() != null) {
            ObjectNode dq = out.putObject("DataQuery");
            dq.put("QueryStatement", e.getDataQuery().getQueryStatement());
            if (e.getDataQuery().getTableConfigurations() != null
                    && !e.getDataQuery().getTableConfigurations().isEmpty()) {
                ObjectNode tableConfigs = dq.putObject("TableConfigurations");
                for (Map.Entry<String, Map<String, String>> table : e.getDataQuery().getTableConfigurations().entrySet()) {
                    ObjectNode props = tableConfigs.putObject(table.getKey());
                    for (Map.Entry<String, String> prop : table.getValue().entrySet()) {
                        props.put(prop.getKey(), prop.getValue());
                    }
                }
            }
        }
        if (e.getDestinationConfigurations() != null
                && e.getDestinationConfigurations().getS3Destination() != null) {
            ObjectNode dest = out.putObject("DestinationConfigurations");
            ObjectNode s3 = dest.putObject("S3Destination");
            DestinationConfiguration.S3Destination src = e.getDestinationConfigurations().getS3Destination();
            s3.put("S3Bucket", src.getS3Bucket());
            s3.put("S3Prefix", src.getS3Prefix() == null ? "" : src.getS3Prefix());
            s3.put("S3Region", src.getS3Region());
            DestinationConfiguration.S3OutputConfigurations outCfg = src.getS3OutputConfigurations();
            if (outCfg != null) {
                ObjectNode outNode = s3.putObject("S3OutputConfigurations");
                if (outCfg.getCompression() != null) outNode.put("Compression", outCfg.getCompression());
                if (outCfg.getFormat() != null) outNode.put("Format", outCfg.getFormat());
                if (outCfg.getOutputType() != null) outNode.put("OutputType", outCfg.getOutputType());
                if (outCfg.getOverwrite() != null) outNode.put("Overwrite", outCfg.getOverwrite());
            }
        }
        if (e.getRefreshCadence() != null) {
            ObjectNode cadence = out.putObject("RefreshCadence");
            cadence.put("Frequency", e.getRefreshCadence().getFrequency());
        }
        if (e.getExportStatus() != null) {
            ObjectNode status = out.putObject("ExportStatus");
            status.put("StatusCode", e.getExportStatus());
            if (e.getCreatedAt() > 0) {
                status.put("CreatedAt", Instant.ofEpochMilli(e.getCreatedAt()).toString());
            }
            if (e.getLastUpdatedAt() > 0) {
                status.put("LastUpdatedAt", Instant.ofEpochMilli(e.getLastUpdatedAt()).toString());
            }
        }
        return out;
    }

    private ObjectNode serializeExportReference(Export e) {
        ObjectNode out = objectMapper.createObjectNode();
        out.put("ExportArn", e.getExportArn());
        out.put("ExportName", e.getName());
        if (e.getExportStatus() != null) {
            ObjectNode status = out.putObject("ExportStatus");
            status.put("StatusCode", e.getExportStatus());
        }
        return out;
    }

    private ObjectNode serializeExecution(ExportExecution exec) {
        ObjectNode out = objectMapper.createObjectNode();
        out.put("ExecutionId", exec.getExecutionId());
        out.put("ExportArn", exec.getExportArn());
        if (exec.getExportStatus() != null) {
            ObjectNode status = out.putObject("ExecutionStatus");
            status.put("StatusCode", exec.getExportStatus());
            if (exec.getCreatedBy() != null) status.put("CreatedBy", exec.getCreatedBy());
            if (exec.getCreatedAt() > 0) status.put("CreatedAt",
                    Instant.ofEpochMilli(exec.getCreatedAt()).toString());
            if (exec.getCompletedAt() > 0) status.put("CompletedAt",
                    Instant.ofEpochMilli(exec.getCompletedAt()).toString());
            if (exec.getStatusReason() != null) status.put("StatusReason", exec.getStatusReason());
        }
        return out;
    }

    private static String stringOrNull(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return (value != null && !value.isNull()) ? JsonNodes.asText(value) : null;
    }
}
