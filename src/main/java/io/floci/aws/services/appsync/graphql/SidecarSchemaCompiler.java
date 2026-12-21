package io.floci.aws.services.appsync.graphql;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.appsync.GraphqlSidecarClient;
import io.floci.aws.services.appsync.GraphqlSidecarClient.SchemaIssue;
import io.floci.aws.services.appsync.GraphqlSidecarClient.SchemaValidationException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Prepares a customer's SDL for the (AWS-agnostic) GraphQL sidecar and validates it against it
 * (issue #2917): what {@code AppSyncSchemaParser} used to do in-process. AppSync provides its
 * directive declarations ({@code @aws_auth} etc.) and the 17 custom scalar type declarations
 * implicitly, though customers may also declare these scalar types in their own SDL. That injection is
 * pure AWS-specific knowledge (which directives exist, their exact argument shapes) with no
 * business living in the sidecar, so it happens here, before the SDL is ever sent anywhere.
 */
@ApplicationScoped
public class SidecarSchemaCompiler {

    /** Must match the scalar names {@code SCALAR_KIND_MAPPING} maps onto a sidecar coercion kind. */
    private static final List<String> SCALAR_NAMES = List.of(
            "AWSJSON", "AWSDateTime", "AWSDate", "AWSTime", "AWSTimestamp", "AWSEmail", "AWSURL",
            "AWSPhone", "AWSIPAddress", "AWSBoolean", "AWSLong", "AWSInteger", "AWSShort", "AWSFloat",
            "AWSBigDecimal", "AWSBigInt", "AWSByte");

    /**
     * The sidecar carries no AWS vocabulary: its scalars are generic named coercion kinds (see
     * {@code floci-io/floci-sidecars/graphql/API.md}), and a caller maps its own scalar names onto
     * them. This is that mapping for AppSync's 17 scalars, sent as the {@code scalars} field on
     * every {@code /v1/schema/validate}, {@code /v1/plan} and {@code /v1/execute} call. Without it
     * every AWS scalar would silently fall back to identity pass-through coercion in the sidecar.
     */
    private static final Map<String, String> SCALAR_KIND_MAPPING = Map.ofEntries(
            Map.entry("AWSJSON", "json-string"),
            Map.entry("AWSDateTime", "date-time"),
            Map.entry("AWSDate", "date"),
            Map.entry("AWSTime", "time"),
            Map.entry("AWSTimestamp", "epoch-seconds"),
            Map.entry("AWSEmail", "email"),
            Map.entry("AWSURL", "url"),
            Map.entry("AWSPhone", "phone"),
            Map.entry("AWSIPAddress", "ip-address"),
            Map.entry("AWSBoolean", "boolean"),
            Map.entry("AWSLong", "long"),
            Map.entry("AWSInteger", "integer"),
            Map.entry("AWSShort", "short"),
            Map.entry("AWSFloat", "float"),
            Map.entry("AWSBigDecimal", "big-decimal"),
            Map.entry("AWSBigInt", "big-integer"),
            Map.entry("AWSByte", "base64"));

    private static final Pattern DIRECTIVE_USE = Pattern.compile("@(\\w+)");

    private static final Pattern FIELD_SUFFIX = Pattern.compile("[\\s,]*[:(]");
    private static final Pattern TOKEN = Pattern.compile("[_A-Za-z][_0-9A-Za-z]*|[^\\s,\\uFEFF]");
    private static final Set<String> DECLARATIONS = Set.of("type", "input", "interface", "enum", "union",
            "scalar", "schema", "directive", "extend");
    private static final Set<String> NAME_PREFIXES = Set.of("@", "=", "|", "&");
    private static final String INTROSPECTION = """
            {
              __schema {
                types {
                  name kind description
                  fields(includeDeprecated: true) {
                    name description isDeprecated deprecationReason
                    args(includeDeprecated: true) { ...inputValue }
                    type { ...typeRef }
                  }
                  inputFields(includeDeprecated: true) { ...inputValue }
                  enumValues(includeDeprecated: true) { name description isDeprecated deprecationReason }
                  interfaces { name kind }
                  possibleTypes { name kind }
                }
              }
            }
            fragment inputValue on __InputValue {
              name description defaultValue isDeprecated deprecationReason type { ...typeRef }
            }
            fragment typeRef on __Type {
              %s
            }
            """;

    private final GraphqlSidecarClient sidecarClient;

    @Inject
    public SidecarSchemaCompiler(GraphqlSidecarClient sidecarClient) {
        this.sidecarClient = sidecarClient;
    }

    /** Validates the customer's raw {@code sdl} against the sidecar. Throws {@link AwsException} (400) if invalid. */
    public void validate(String sdl) {
        validateNoUnknownDirectives(sdl);
        try {
            sidecarClient.validateSchema(withDirectivesAndScalars(sdl), SCALAR_KIND_MAPPING);
        } catch (SchemaValidationException e) {
            throw toAwsException(e);
        }
    }

    /** The scalar-name-to-kind mapping every sidecar call must send alongside the prepared SDL. */
    public Map<String, String> scalarKindMapping() {
        return SCALAR_KIND_MAPPING;
    }

    /** The SDL to actually send the sidecar for plan/execute: same injection as at validation time. */
    public String withDirectivesAndScalars(String sdl) {
        List<String> declaredScalars = declarations(sdl).stream()
                .filter(d -> d.kind().equals("scalar") && !sdl.startsWith("extend", d.start()))
                .map(Declaration::name).toList();
        StringBuilder sb = new StringBuilder();
        for (AppSyncDirective directive : AppSyncDirective.values()) {
            sb.append(directive.sdl()).append('\n');
        }
        sb.append('\n');
        for (String scalarName : SCALAR_NAMES) {
            if (!declaredScalars.contains(scalarName)) {
                sb.append("scalar ").append(scalarName).append('\n');
            }
        }
        sb.append('\n').append(sdl);
        return sb.toString();
    }

    private void validateNoUnknownDirectives(String sdl) {
        String clean = stripIgnoredTokens(sdl);
        Matcher matcher = DIRECTIVE_USE.matcher(clean);
        while (matcher.find()) {
            String name = matcher.group(1);
            if (!AppSyncDirective.isKnown(name)) {
                throw new AwsException("BadRequestException", "Unknown directive: @" + name, 400,
                        buildExtendedData(List.of(
                                toCodeError("VALIDATION_ERROR", "Unknown directive: @" + name, 0, 0))));
            }
        }
    }

    public Map<String, Object> introspect(String sdl) {
        // Each list and its elements can be non-null. Follow every wrapper down to the named type.
        String clean = stripIgnoredTokens(sdl);
        int lists = 0;
        int maxLists = 0;
        for (int i = 0; i < clean.length(); i++) {
            if (clean.charAt(i) == '[') {
                maxLists = Math.max(maxLists, ++lists);
            } else if (clean.charAt(i) == ']') {
                lists--;
            }
        }
        int wrappers = 2 * maxLists + 1;
        String typeRef = "name kind ofType { ".repeat(wrappers) + "name kind" + " }".repeat(wrappers);
        try {
            return sidecarClient.execute(withDirectivesAndScalars(sdl), SCALAR_KIND_MAPPING, INTROSPECTION.formatted(typeRef),
                    Map.of(), null, List.of());
        } catch (AppSyncTransportException e) {
            throw new AwsException(e.getErrorType(), e.getMessage(), e.getHttpStatus());
        }
    }

    public Map<String, String> typeDefinitions(String sdl) {
        Map<String, String> types = new LinkedHashMap<>();
        for (Declaration declaration : declarations(sdl)) {
            if (declaration.isType()) {
                types.merge(declaration.name(), sdl.substring(declaration.start(), declaration.end()),
                        (base, extension) -> base + "\n" + extension);
            }
        }
        return types;
    }

    public String requireTypeName(String definition, String requestedName) {
        List<Declaration> entries = declarations(definition);
        String name = entries.isEmpty() ? null : entries.getFirst().name();
        if (name == null || (requestedName != null && !requestedName.equals(name))
                || entries.stream().anyMatch(entry -> !entry.isType() || !entry.name().equals(name))) {
            throw new AwsException("BadRequestException", "The request is not well formed.", 400);
        }
        return name;
    }

    public String replaceType(String sdl, String name, String replacement) {
        StringBuilder edited = new StringBuilder();
        int offset = 0;
        for (Declaration declaration : declarations(sdl)) {
            if (declaration.isType() && declaration.name().equals(name)) {
                edited.append(sdl, offset, declaration.start());
                // The replacement covers the base declaration and all of its extensions.
                if (offset == 0) {
                    edited.append(replacement);
                }
                offset = declaration.end();
            }
        }
        return edited.append(sdl, offset, sdl.length()).toString();
    }

    // AppSync prints the declaration header and each member with a blank line after it.
    public String printDefinition(String definition) {
        String clean = stripIgnoredTokens(definition);
        Matcher tokens = TOKEN.matcher(clean);
        Matcher fieldSuffix = FIELD_SUFFIX.matcher(clean);
        StringBuilder printed = new StringBuilder();
        int depth = 0;
        int start = 0;
        String previous = "";
        boolean enumeration = false;
        while (tokens.find()) {
            String token = tokens.group();
            if (depth == 0 && previous.equals("\"")) {
                printed.append(definition.substring(start, tokens.start()).strip()).append('\n');
                start = tokens.start();
            }
            if (depth == 0 && token.equals("enum")) {
                enumeration = true;
            }
            if (depth == 0 && token.equals("{")) {
                printed.append(definition.substring(start, tokens.start()).strip()).append("\n\n{\n");
                start = tokens.end();
            } else if (depth == 1 && token.equals("}")) {
                appendMember(printed, definition.substring(start, tokens.start()));
                printed.append("}\n");
                start = tokens.end();
            } else if (depth == 1 && token.equals("\"") && !previous.equals("=")) {
                appendMember(printed, definition.substring(start, tokens.start()));
                start = tokens.start();
            } else if (depth == 1 && !previous.equals("@")
                    && isMember(tokens, fieldSuffix, enumeration)) {
                if (previous.equals("\"") && definition.charAt(start) == '"') {
                    printed.append(definition.substring(start, tokens.start()).strip()).append('\n');
                } else {
                    appendMember(printed, definition.substring(start, tokens.start()));
                }
                start = tokens.start();
            }
            depth += depthChange(token);
            previous = token;
        }
        if (start < definition.length()) {
            printed.append(definition.substring(start).strip()).append('\n');
        }
        return printed.toString();
    }

    private boolean isMember(Matcher tokens, Matcher suffix, boolean enumeration) {
        return Character.isJavaIdentifierStart(tokens.group().charAt(0))
                && (enumeration || suffix.region(tokens.end(), tokens.regionEnd()).lookingAt());
    }

    private void appendMember(StringBuilder printed, String member) {
        String text = member.strip().replaceFirst(",+$", "");
        if (!text.isEmpty()) {
            printed.append(text.replaceFirst("^([_A-Za-z][_0-9A-Za-z]*)\\s*:\\s*", "$1: ")).append("\n\n");
        }
    }

    public String jsonDefinition(String sdl, JsonNode node) {
        Map<String, ArrayNode> directives = new LinkedHashMap<>();
        String clean = stripIgnoredTokens(sdl);
        Matcher tokens = TOKEN.matcher(clean);
        Matcher fieldSuffix = FIELD_SUFFIX.matcher(clean);
        boolean enumeration = "ENUM".equals(node.path("kind").asString());
        String field = "";
        String previous = "";
        int depth = 0;
        while (tokens.find()) {
            String token = tokens.group();
            if (previous.equals("@") && depth <= 1) {
                directives.computeIfAbsent(field, ignored -> JsonNodeFactory.instance.arrayNode())
                        .addObject().put("name", token);
            } else if (depth == 1 && isMember(tokens, fieldSuffix, enumeration)) {
                field = token;
            }
            depth += depthChange(token);
            if (depth == 0) {
                field = "";
            }
            previous = token;
        }
        ObjectNode type = compact(node);
        type.set("directives", directives.getOrDefault("", JsonNodeFactory.instance.arrayNode()));
        for (JsonNode member : type.path(enumeration ? "enumValues" : "fields")) {
            if (member instanceof ObjectNode object) {
                object.set("directives", directives.getOrDefault(member.path("name").asString(),
                        JsonNodeFactory.instance.arrayNode()));
            }
        }
        return type.toString();
    }

    private ObjectNode compact(JsonNode source) {
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        source.properties().forEach(entry -> {
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            if (value.isNull()) {
                return;
            }
            if (value.isArray()) {
                ArrayNode array = result.putArray(key);
                for (JsonNode member : value) {
                    array.add(compact(member));
                }
            } else if (value.isObject()) {
                if (value.hasNonNull("name")) {
                    result.putObject(key).set("name", value.get("name"));
                } else {
                    result.set(key, compact(value));
                }
            } else {
                result.set(key, value);
            }
        });
        return result;
    }

    private int depthChange(String token) {
        return switch (token) {
            case "{", "(", "[" -> 1;
            case "}", ")", "]" -> -1;
            default -> 0;
        };
    }

    private record Declaration(String kind, String name, int start, int end) {
        boolean isType() {
            return !kind.equals("schema") && !kind.equals("directive");
        }
    }

    // Mask strings and comments without shifting offsets, then slice the original SDL at top-level declarations.
    private List<Declaration> declarations(String sdl) {
        Matcher tokens = TOKEN.matcher(stripIgnoredTokens(sdl));
        List<Declaration> declarations = new ArrayList<>();
        int depth = 0;
        int description = -1;
        int start = 0;
        int end = 0;
        String kind = null;
        String name = null;
        String previous = "";
        while (tokens.find()) {
            String token = tokens.group();
            if (depth == 0) {
                if (token.equals("\"")) {
                    description = tokens.start();
                    continue;
                }
                boolean interfaceName = "implements".equals(previous)
                        && ("type".equals(kind) || "interface".equals(kind));
                if ("extend".equals(kind)) {
                    kind = token;
                } else if (kind != null && name == null) {
                    name = token;
                } else if (DECLARATIONS.contains(token) && !NAME_PREFIXES.contains(previous) && !interfaceName) {
                    if (name != null) {
                        declarations.add(new Declaration(kind, name, start, end));
                    }
                    start = description < 0 ? tokens.start() : description;
                    description = -1;
                    kind = token;
                    name = null;
                }
            }
            depth += depthChange(token);
            previous = token;
            end = tokens.end();
        }
        if (name != null) {
            declarations.add(new Declaration(kind, name, start, end));
        }
        return declarations;
    }

    /** Masks comments and strings. Keep the opening quote to locate type descriptions. */
    private String stripIgnoredTokens(String sdl) {
        StringBuilder clean = new StringBuilder(sdl.length());
        int index = 0;
        while (index < sdl.length()) {
            char current = sdl.charAt(index);
            if (current == '#') {
                while (index < sdl.length() && sdl.charAt(index) != '\n' && sdl.charAt(index) != '\r') {
                    clean.append(' ');
                    index++;
                }
            } else if (sdl.startsWith("\"\"\"", index)) {
                clean.append("\"  ");
                index += 3;
                while (index < sdl.length() && !sdl.startsWith("\"\"\"", index)) {
                    char blockChar = sdl.charAt(index);
                    if (blockChar == '\\' && sdl.startsWith("\\\"\"\"", index)) {
                        clean.append("    ");
                        index += 4;
                    } else {
                        clean.append(blockChar == '\n' || blockChar == '\r' ? blockChar : ' ');
                        index++;
                    }
                }
                if (index < sdl.length()) {
                    clean.append("   ");
                    index += 3;
                }
            } else if (current == '"') {
                clean.append('"');
                index++;
                while (index < sdl.length() && sdl.charAt(index) != '"') {
                    if (sdl.charAt(index) == '\\' && index + 1 < sdl.length()) {
                        clean.append("  ");
                        index += 2;
                    } else {
                        char stringChar = sdl.charAt(index);
                        clean.append(stringChar == '\n' || stringChar == '\r' ? stringChar : ' ');
                        index++;
                    }
                }
                if (index < sdl.length()) {
                    clean.append(' ');
                    index++;
                }
            } else {
                clean.append(current);
                index++;
            }
        }
        return clean.toString();
    }

    private AwsException toAwsException(SchemaValidationException e) {
        List<Map<String, Object>> codeErrors = new ArrayList<>();
        for (SchemaIssue issue : e.issues()) {
            codeErrors.add(toCodeError(issue.category(), issue.message(), issue.line(), issue.column()));
        }
        if (codeErrors.isEmpty()) {
            codeErrors.add(toCodeError("VALIDATION_ERROR", e.getMessage(), 0, 0));
        }
        return new AwsException("BadRequestException", "Invalid schema: " + e.getMessage(), 400,
                buildExtendedData(codeErrors));
    }

    private Map<String, Object> toCodeError(String errorType, String value, int line, int column) {
        Map<String, Object> codeError = new LinkedHashMap<>();
        codeError.put("errorType", errorType);
        codeError.put("value", value);
        Map<String, Object> location = new LinkedHashMap<>();
        location.put("line", line);
        location.put("column", column);
        location.put("span", -1);
        codeError.put("location", location);
        return codeError;
    }

    private Map<String, Object> buildExtendedData(List<Map<String, Object>> codeErrors) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("codeErrors", codeErrors);
        Map<String, Object> extendedData = new LinkedHashMap<>();
        extendedData.put("reason", "CODE_ERROR");
        extendedData.put("detail", detail);
        return extendedData;
    }
}
