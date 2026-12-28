package io.floci.aws.services.appconfig;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaException;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.PathType;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import io.floci.aws.core.common.AwsException;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/**
 * Checks a configuration against a {@code JSON_SCHEMA} validator, as JSON Schema version 4, the one AppConfig
 * supports for a schema given inline. The schema library takes Jackson 2 trees.
 */
final class JsonSchemaValidation {

    private static final ObjectMapper SCHEMA_TREES = new ObjectMapper();
    private static final JsonSchemaFactory FACTORY = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V4,
            builder -> builder.schemaLoaders(loaders -> loaders.add(iri -> {
                throw new IllegalArgumentException("The schema refers to another document: " + iri);
            })));
    private static final SchemaValidatorsConfig CONFIG =
            SchemaValidatorsConfig.builder().pathType(PathType.JSON_POINTER).build();

    private JsonSchemaValidation() {
    }

    /** Refuses {@code content} when it does not follow {@code schema}. */
    static void check(String schema, byte[] content) {
        List<String> problems;
        try {
            problems = problems(schema, content);
        } catch (JsonProcessingException e) {
            throw refused(schema, e.getOriginalMessage());
        } catch (JsonSchemaException | IllegalArgumentException e) {
            throw refused(schema, e.getMessage());
        }
        if (!problems.isEmpty()) {
            throw refused(schema, problems.toString());
        }
    }

    private static AwsException refused(String schema, String cause) {
        return new AwsException("BadRequestException", "Could not build JSON schema from invalid input:\n " + schema
                + ".\n Original error message:\n" + cause, 400);
    }

    private static List<String> problems(String schema, byte[] content) throws JsonProcessingException {
        JsonNode tree = SCHEMA_TREES.readTree(schema);
        if (tree instanceof ObjectNode object) {
            // AppConfig reads every inline schema as version 4, whichever version it names.
            object.remove("$schema");
        }
        JsonSchema compiled = FACTORY.getSchema(tree, CONFIG);
        List<String> problems = new ArrayList<>();
        Map<String, TreeSet<String>> missing = new LinkedHashMap<>();
        Map<String, TreeSet<String>> unexpected = new LinkedHashMap<>();
        for (ValidationMessage message : compiled.validate(configuration(content))) {
            String node = parentNode(message);
            switch (message.getType()) {
                case "required" -> missing.computeIfAbsent(node, key -> new TreeSet<>()).add(message.getProperty());
                case "additionalProperties" ->
                        unexpected.computeIfAbsent(node, key -> new TreeSet<>()).add(message.getProperty());
                default -> problems.add(problem(text(message), node));
            }
        }
        missing.forEach((node, names) -> problems.add(problem(
                "object has missing required properties (" + quoted(names) + ")", node)));
        unexpected.forEach((node, names) -> problems.add(problem(
                "object instance has properties which are not allowed by the schema: " + quoted(names), node)));
        return problems;
    }

    /** The configuration as JSON; one that is not JSON is checked as a string, as AppConfig does. */
    private static JsonNode configuration(byte[] content) {
        String text = new String(content, StandardCharsets.UTF_8);
        try {
            JsonNode tree = SCHEMA_TREES.readTree(text);
            return tree.isMissingNode() ? TextNode.valueOf(text) : tree;
        } catch (JsonProcessingException e) {
            return TextNode.valueOf(text);
        }
    }

    private static String parentNode(ValidationMessage message) {
        String pointer = message.getInstanceLocation().toString();
        return pointer.isEmpty() ? "/" : pointer;
    }

    private static String problem(String text, String node) {
        return "message: " + TextNode.valueOf(text) + " - parent node: " + node;
    }

    /**
     * The problem in the words of AppConfig's own schema library, which its recorded answers show for {@code type}.
     * A keyword not listed keeps this library's words.
     */
    private static String text(ValidationMessage message) {
        JsonNode found = message.getInstanceNode();
        JsonNode rule = message.getSchemaNode();
        return switch (message.getType()) {
            case "type" -> "instance type (" + typeOf(found) + ") does not match any allowed primitive type (allowed: "
                    + allowedTypes(rule) + ")";
            case "enum" -> "instance value (" + found + ") not found in enum (possible values: " + rule + ")";
            default -> message.getError();
        };
    }

    private static String allowedTypes(JsonNode rule) {
        TreeSet<String> types = new TreeSet<>();
        if (rule.isArray()) {
            rule.forEach(type -> types.add(type.asText()));
        } else {
            types.add(rule.asText());
        }
        return quoted(types);
    }

    private static String quoted(TreeSet<String> names) {
        return SCHEMA_TREES.valueToTree(names).toString();
    }

    private static String typeOf(JsonNode node) {
        return switch (node.getNodeType()) {
            case NUMBER -> node.isIntegralNumber() ? "integer" : "number";
            case MISSING, NULL -> "null";
            case BINARY, POJO -> "string";
            default -> node.getNodeType().name().toLowerCase(Locale.ROOT);
        };
    }
}
