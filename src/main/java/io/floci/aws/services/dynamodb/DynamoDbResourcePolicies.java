package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.StoredPolicyForm;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class DynamoDbResourcePolicies {

    static final int MAX_POLICY_BYTES = 20480;

    /** Not the Service Reference's table actions: DynamoDB refuses CreateTable and ImportTable here, for example. */
    private static final Set<String> TABLE_POLICY_ACTIONS = Set.of("AssociateTableReplica", "BatchGetItem",
            "BatchWriteItem", "BulkPutItems", "ConditionCheckItem", "CreateBackup", "CreateGlobalTableWitness",
            "DeleteGlobalTableWitness", "DeleteItem", "DeleteResourcePolicy", "DeleteTable", "DeleteTableReplica",
            "DescribeContinuousBackups", "DescribeContributorInsights", "DescribeExport",
            "DescribeKinesisStreamingDestination", "DescribeTable", "DescribeTableReplicaAutoScaling",
            "DescribeTimeToLive", "DisableKinesisStreamingDestination", "DisassociateTableReplica",
            "EnableKinesisStreamingDestination", "ExportTableToPointInTime", "GetItem", "GetResourcePolicy",
            "ListTagsOfResource", "PartiQLDelete", "PartiQLInsert", "PartiQLSelect", "PartiQLUpdate", "PutItem",
            "PutResourcePolicy", "Query", "ReadDataForReplication", "ReplicateSettings", "RestoreTableToPointInTime",
            "Scan", "SearchVectors", "TagResource", "UntagResource", "UpdateContinuousBackups",
            "UpdateContributorInsights", "UpdateItem", "UpdateKinesisStreamingDestination", "UpdateTable",
            "UpdateTableReplicaAutoScaling", "UpdateTimeToLive", "WriteDataForReplication");
    private static final Set<String> STREAM_POLICY_ACTIONS = Set.of("DeleteResourcePolicy", "DescribeStream",
            "GetRecords", "GetResourcePolicy", "GetShardIterator", "ListTagsOfResource", "PutResourcePolicy",
            "TagResource", "UntagResource");
    private static final Pattern VENDOR = Pattern.compile("[A-Za-z0-9-]+");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.*?-]{1,255}");
    private static final Pattern LABEL =
            Pattern.compile("\\*|[0-9?]{4}-[0-9?]{2}-[0-9?]{2}T[0-9?]{2}:[0-9?]{2}:[0-9?]{2}(\\.[0-9?]{3})?");
    private static final List<List<Pattern>> TABLE_POLICY_RESOURCES = List.of(
            List.of(Pattern.compile("table"), NAME),
            List.of(Pattern.compile("table"), NAME, Pattern.compile("index"), NAME));
    private static final List<List<Pattern>> STREAM_POLICY_RESOURCES = List.of(
            List.of(Pattern.compile("table"), NAME, Pattern.compile("stream"), LABEL));

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    record Target(String tableName, String streamLabel) {}

    private DynamoDbResourcePolicies() {}

    static void requireConstraints(String expectedRevisionId, String resourceArn) {
        throwIfAny(violations(expectedRevisionId, resourceArn));
    }

    static void requirePutConstraints(String expectedRevisionId, String resourceArn, String policy) {
        List<String> violations = violations(expectedRevisionId, resourceArn);
        if (policy == null) {
            violations.add(SmithyValidationErrors.notNull("policy"));
        }
        throwIfAny(violations);
    }

    private static List<String> violations(String expectedRevisionId, String resourceArn) {
        List<String> violations = new ArrayList<>();
        if (expectedRevisionId != null) {
            addIfPresent(violations,
                    SmithyValidationErrors.lengthOutOfRange("expectedRevisionId", expectedRevisionId, 1, 255));
        }
        if (resourceArn == null) {
            violations.add(SmithyValidationErrors.notNull("resourceArn"));
        } else {
            addIfPresent(violations, SmithyValidationErrors.lengthOutOfRange("resourceArn", resourceArn, 1, 1283));
        }
        return violations;
    }

    private static void throwIfAny(List<String> violations) {
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    private static void addIfPresent(List<String> violations, String violation) {
        if (violation != null) {
            violations.add(violation);
        }
    }

    static Target target(String arn, String region, String callerAccount) {
        requireArnFormat(arn);
        AwsArnUtils.Arn parsed = AwsArnUtils.parseOrThrow(arn, () -> invalidResourceArn(arn));
        String account = parsed.accountId();
        if (!"dynamodb".equals(parsed.service()) || !parsed.partition().equals(AwsRegions.partitionFor(region))
                || !parsed.region().equals(region) || account.isEmpty()) {
            throw invalidResourceArn(arn);
        }
        if (!account.equals(callerAccount)) {
            throw DynamoDbTableNames.notResourceOwner();
        }
        String resource = parsed.resource();
        if (!resource.startsWith("table/")) {
            throw DynamoDbService.invalidParameter("Provided Arn is not a DynamoDB resource arn: " + arn);
        }
        String[] parts = resource.substring("table/".length()).split("/", -1);
        boolean table = parts.length == 1 && !parts[0].isEmpty();
        boolean index = parts.length == 3 && "index".equals(parts[1]) && !parts[2].isEmpty();
        boolean stream = parts.length == 3 && "stream".equals(parts[1]) && !parts[2].isEmpty();
        if (index) {
            throw DynamoDbService.invalidParameter("Invalid resource arn provided, only table or stream is accepted. "
                    + "Provided resource arn: " + arn);
        }
        if (!table && !stream) {
            throw DynamoDbService.invalidParameter("Provided Arn is not a DynamoDB resource arn: " + arn);
        }
        String streamLabel = stream ? parts[2] : null;
        String name = parts[0];
        if (name.length() < 3 || 255 < name.length() || !DynamoDbTableNames.TABLE_NAME_CHARS.matcher(name).matches()) {
            throw invalid("Invalid TableArn: Invalid TableName provided: " + name);
        }
        return new Target(name, streamLabel);
    }

    private static AwsException invalidResourceArn(String arn) {
        return DynamoDbService.invalidParameter("Invalid resource Arn: " + arn);
    }

    /** DynamoDB's own ARN reader names the first separator or segment it misses. */
    private static void requireArnFormat(String arn) {
        if (!AwsArnUtils.looksLikeArn(arn)) {
            throw DynamoDbService.invalidParameter("ARNs must start with 'arn:': " + arn);
        }
        int partitionEnd = arn.indexOf(':', 4);
        if (partitionEnd < 0) {
            throw DynamoDbService.invalidParameter("Second colon partition not found: " + arn);
        }
        if (partitionEnd == 4) {
            throw DynamoDbService.invalidParameter("Partition must be non-empty: " + arn);
        }
        int vendorEnd = arn.indexOf(':', partitionEnd + 1);
        if (vendorEnd < 0) {
            throw DynamoDbService.invalidParameter("Third colon vendor not found: " + arn);
        }
        if (vendorEnd == partitionEnd + 1) {
            throw DynamoDbService.invalidParameter("Vendor must be non-empty: " + arn);
        }
        int regionEnd = arn.indexOf(':', vendorEnd + 1);
        if (regionEnd < 0) {
            throw DynamoDbService.invalidParameter("Fourth colon (region/namespace delimiter) not found: " + arn);
        }
        int accountEnd = arn.indexOf(':', regionEnd + 1);
        if (accountEnd < 0) {
            throw DynamoDbService.invalidParameter("Fifth colon (namespace/relative-id delimiter) not found: " + arn);
        }
        if (accountEnd == arn.length() - 1) {
            throw DynamoDbService.invalidParameter("The Relative Id must be non-empty: " + arn);
        }
    }

    static JsonNode requirePolicyDocument(String policy, Target target, String region, String account) {
        if (policy.getBytes(StandardCharsets.UTF_8).length > MAX_POLICY_BYTES) {
            throw DynamoDbService.invalidParameter("Maximum policy size of 20480 bytes exceeded");
        }
        JsonNode tree = parseDocument(policy);
        if (tree == null) {
            throw DynamoDbService.invalidParameter("Invalid policy document: This policy contains invalid Json");
        }
        if (tree.isNull()) {
            throw DynamoDbService.invalidParameter("Invalid policy document: This text appears not to be a policy");
        }
        requireActionsAndResources(statements(tree), target, region, account);
        return tree;
    }

    private static AwsException invalidDocument(String detail) {
        return DynamoDbService.invalidParameter("Invalid policy document: " + detail);
    }

    private static List<JsonNode> statements(JsonNode document) {
        JsonNode statement = document.get("Statement");
        List<JsonNode> statements = new ArrayList<>();
        if (statement != null && statement.isArray()) {
            statement.forEach(element -> {
                if (element.isObject()) {
                    statements.add(element);
                }
            });
        } else if (statement != null && statement.isObject()) {
            statements.add(statement);
        }
        return statements;
    }

    private static void requireActionsAndResources(List<JsonNode> statements, Target target, String region,
                                                   String account) {
        for (JsonNode statement : statements) {
            for (String field : new String[] {"Action", "NotAction", "Resource", "NotResource"}) {
                JsonNode value = statement.get(field);
                if (value != null && (value.isString() ? value.asString().isEmpty()
                        : value.isContainer() && value.isEmpty())) {
                    throw invalidDocument("Missing required field " + field + " cannot be empty!");
                }
            }
        }
        for (JsonNode statement : statements) {
            List<String> notArns = new ArrayList<>(new LinkedHashSet<>(texts(statement, "Resource", "NotResource")
                    .stream().filter(resource -> !"*".equals(resource) && resourceArn(resource) == null).toList()));
            if (!notArns.isEmpty()) {
                throw invalidDocument("The following resources are invalid : " + String.join(", ", notArns));
            }
        }
        for (JsonNode statement : statements) {
            requireVendors(statement);
        }
        Set<String> allowed = target.streamLabel() == null ? TABLE_POLICY_ACTIONS : STREAM_POLICY_ACTIONS;
        for (JsonNode statement : statements) {
            List<String> invalid = new ArrayList<>(new LinkedHashSet<>(texts(statement, "Action", "NotAction").stream()
                    .filter(action -> !"*".equals(action) && allowed.stream().noneMatch(name ->
                            IamPolicyEvaluator.globMatches(action.substring(action.indexOf(':') + 1), name)))
                    .toList()));
            if (!invalid.isEmpty()) {
                throw invalidDocument("The following action names are invalid: \"" + String.join("\", \"", invalid)
                        + "\"");
            }
        }
        List<List<Pattern>> shapes = target.streamLabel() == null ? TABLE_POLICY_RESOURCES : STREAM_POLICY_RESOURCES;
        for (JsonNode statement : statements) {
            for (String resource : texts(statement, "Resource", "NotResource")) {
                AwsArnUtils.Arn arn = resourceArn(resource);
                if (arn != null) {
                    requireResource(resource, arn, shapes, region, account);
                }
            }
        }
    }

    private static void requireVendors(JsonNode statement) {
        List<String> resources = texts(statement, "Resource", "NotResource").stream()
                .filter(resource -> !"*".equals(resource)).toList();
        for (String resource : resources) {
            if (!VENDOR.matcher(resourceArn(resource).service()).matches()) {
                throw invalidDocument("Invalid vendor in condition field");
            }
        }
        for (String resource : resources) {
            if (!"dynamodb".equals(resourceArn(resource).service())) {
                throw invalidDocument("Resource field includes AWS services that are inconsistent with specified vendor");
            }
        }
        List<String> actions = texts(statement, "Action", "NotAction").stream()
                .filter(action -> !"*".equals(action)).toList();
        for (String action : actions) {
            int colon = action.indexOf(':');
            String vendor = colon < 0 ? "" : action.substring(0, colon);
            if (colon < 0 || colon != action.lastIndexOf(':') || vendor.contains("*") || vendor.contains("?")) {
                throw invalidDocument("Could not parse vendor in action");
            }
            if (!VENDOR.matcher(vendor).matches()) {
                throw invalidDocument("Vendor " + vendor + " is not valid");
            }
        }
        for (String action : actions) {
            if (!"dynamodb".equalsIgnoreCase(action.substring(0, action.indexOf(':')))) {
                throw invalidDocument("Action field includes AWS services that are inconsistent with specified vendor");
            }
        }
    }

    private static void requireResource(String resource, AwsArnUtils.Arn arn, List<List<Pattern>> shapes,
                                        String region, String account) {
        if (!arn.partition().equals(AwsRegions.partitionFor(region)) && !"*".equals(arn.partition())) {
            throw invalidDocument("The partition \"" + arn.partition() + "\" is invalid for ARN \"" + resource + "\"");
        }
        if (!arn.region().equals(region) && !"*".equals(arn.region())) {
            throw invalidDocument("The region \"" + arn.region() + "\" is invalid for ARN \"" + resource + "\"");
        }
        if (!arn.accountId().equals(account) && !"*".equals(arn.accountId())) {
            throw invalidDocument("The namespace \"" + arn.accountId() + "\" is invalid for ARN \"" + resource + "\"");
        }
        if (shapes.stream().noneMatch(shape -> fits(arn.resource(), shape))) {
            throw invalidDocument("The relative-id \"" + arn.resource() + "\" is invalid for ARN \"" + resource + "\"");
        }
    }

    /** A last segment of {@code *} stands for one or more segments. */
    private static boolean fits(String relativeId, List<Pattern> shape) {
        String[] segments = relativeId.split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            if (i == segments.length - 1 && "*".equals(segments[i]) && i < shape.size()) {
                return true;
            }
            if (i >= shape.size() || !shape.get(i).matcher(segments[i]).matches()) {
                return false;
            }
        }
        return segments.length == shape.size();
    }

    /** DynamoDB reads the leading {@code arn} of a policy's Resource in any letter case. */
    private static AwsArnUtils.Arn resourceArn(String resource) {
        String spelled = resource.regionMatches(true, 0, "arn", 0, 3) ? "arn" + resource.substring(3) : resource;
        return AwsArnUtils.isArn(spelled) ? AwsArnUtils.parse(spelled) : null;
    }

    private static List<String> texts(JsonNode statement, String field, String notField) {
        List<String> texts = new ArrayList<>();
        for (String name : new String[] {field, notField}) {
            JsonNode value = statement.get(name);
            if (value != null && value.isString()) {
                texts.add(value.asString());
            } else if (value != null && value.isArray()) {
                value.forEach(element -> {
                    if (element.isString()) {
                        texts.add(element.asString());
                    }
                });
            }
        }
        return texts;
    }

    static JsonNode parseDocument(String policy) {
        try (JsonParser parser = JSON.createParser(policy)) {
            JsonToken first = parser.nextToken();
            if (first == JsonToken.VALUE_NULL) {
                return JSON.nullNode();
            }
            if (first != JsonToken.START_OBJECT) {
                return null;
            }
            return readValue(parser, first);
        } catch (JacksonException e) {
            return null;
        }
    }

    private static JsonNode readValue(JsonParser parser, JsonToken token) {
        return switch (token) {
            case START_OBJECT -> {
                ObjectNode object = JSON.createObjectNode();
                while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                    String name = parser.currentName();
                    object.set(name, readValue(parser, parser.nextToken()));
                }
                yield object;
            }
            case START_ARRAY -> {
                ArrayNode array = JSON.createArrayNode();
                JsonToken next;
                while ((next = parser.nextToken()) != JsonToken.END_ARRAY) {
                    array.add(readValue(parser, next));
                }
                yield array;
            }
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> StringNode.valueOf(parser.getString());
            case VALUE_STRING -> StringNode.valueOf(parser.getString());
            case VALUE_TRUE -> JSON.booleanNode(true);
            case VALUE_FALSE -> JSON.booleanNode(false);
            case VALUE_NULL -> JSON.nullNode();
            default -> throw new IllegalStateException("Unexpected token " + token);
        };
    }

    static ObjectNode kept(JsonNode document, String partition) {
        JsonNode statements = document.get("Statement");
        List<JsonNode> list = new ArrayList<>();
        if (statements != null) {
            if (statements.isArray()) {
                statements.forEach(list::add);
            } else {
                list.add(statements);
            }
        }
        List<JsonNode> keptStatements = new ArrayList<>();
        for (JsonNode statement : list) {
            keptStatements.add(statement.isObject()
                    ? StoredPolicyForm.statement(JSON, statement, (name, value) -> keptElement(name, value, partition))
                    : statement);
        }
        return StoredPolicyForm.document(JSON, document.get("Version"), document.get("Id"), keptStatements);
    }

    static String compact(JsonNode kept) {
        return StoredPolicyForm.compact(JSON, kept);
    }

    private static JsonNode keptElement(String name, JsonNode value, String partition) {
        return switch (name) {
            case "Sid", "Effect" -> value;
            case "Principal", "NotPrincipal" -> keptPrincipal(value, partition);
            case "Condition" -> keptCondition(value);
            default -> values(value);
        };
    }

    private static JsonNode keptPrincipal(JsonNode principal, String partition) {
        if (!principal.isObject()) {
            return principal;
        }
        ObjectNode kept = JSON.createObjectNode();
        for (Map.Entry<String, JsonNode> type : principal.properties()) {
            List<String> texts = scalarTexts(type.getValue());
            if (texts == null) {
                kept.set(type.getKey(), type.getValue());
                continue;
            }
            LinkedHashSet<String> unique = new LinkedHashSet<>();
            for (String text : texts) {
                unique.add("AWS".equals(type.getKey()) ? StoredPolicyForm.accountAsRoot(partition, text) : text);
            }
            kept.set(type.getKey(), StoredPolicyForm.oneOrMany(JSON, List.copyOf(unique)));
        }
        return kept;
    }

    private static JsonNode keptCondition(JsonNode condition) {
        if (!condition.isObject()) {
            return condition;
        }
        Map<String, JsonNode> operators = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> operator : condition.properties()) {
            if (operator.getValue().isObject()) {
                ObjectNode keys = JSON.createObjectNode();
                for (Map.Entry<String, JsonNode> key : operator.getValue().properties()) {
                    keys.set(key.getKey(), values(key.getValue()));
                }
                operators.put(operator.getKey(), keys);
            } else {
                operators.put(operator.getKey(), operator.getValue());
            }
        }
        return StoredPolicyForm.inHashMapOrder(JSON, operators);
    }

    private static JsonNode values(JsonNode node) {
        List<String> texts = scalarTexts(node);
        if (texts == null) {
            return node;
        }
        return node.isArray() ? StoredPolicyForm.oneOrMany(JSON, texts) : StringNode.valueOf(texts.getFirst());
    }

    private static List<String> scalarTexts(JsonNode node) {
        if (node.isArray()) {
            List<String> texts = new ArrayList<>();
            for (JsonNode element : node) {
                if (!isScalar(element)) {
                    return null;
                }
                texts.add(JsonNodes.asText(element));
            }
            return texts;
        }
        return isScalar(node) ? List.of(JsonNodes.asText(node)) : null;
    }

    private static boolean isScalar(JsonNode node) {
        return node.isString() || node.isBoolean() || node.isNumber();
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
