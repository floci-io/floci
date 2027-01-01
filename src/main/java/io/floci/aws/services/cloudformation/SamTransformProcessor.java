package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayRestApiCfnProvisioner;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.BooleanNode;
import tools.jackson.databind.node.IntNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Expands {@code AWS::Serverless-2016-10-31} SAM resource types into standard CloudFormation
 * resources. Inline policy documents in a function's {@code Policies} are silently ignored: only
 * ARN references are attached as managed policies on the generated execution role. The role does
 * carry the inline policies SAM generates for {@code EventInvokeConfig} destinations.
 */
class SamTransformProcessor {

    private static final Logger LOG = Logger.getLogger(SamTransformProcessor.class);
    private static final String SAM_TRANSFORM = "AWS::Serverless-2016-10-31";
    private static final String USER_POOL = "AWS::Cognito::UserPool";

    /**
     * Matches a valid {@code s3://bucket/key} URI, optionally suffixed with a
     * {@code ?versionId=<id>} query parameter, the way real SAM packages a {@code DefinitionUri}.
     * The key is non-greedy so only a trailing {@code ?versionId=} is split off; S3 permits a
     * literal {@code ?} in a key (for example {@code s3://bucket/key?foo=1}), and such a key must
     * still match here rather than being rejected as an invalid URI.
     */
    private static final Pattern S3_DEFINITION_URI = Pattern.compile(
            "^s3://(?<bucket>[^/?]+)/(?<key>.+?)(?:\\?versionId=(?<version>.+))?$");

    /** A {@code ${Name}} reference in an {@code Fn::Sub} string, as SAM matches one. */
    private static final Pattern SUB_REFERENCE = Pattern.compile("\\$\\{([A-Za-z0-9.]+|AWS::[A-Z][A-Za-z]*)}");

    /** A parameter of a REST API's path, and of an HTTP API's, that SAM writes {@code *} for in a permission. */
    private static final Pattern REST_API_PARAMETER = Pattern.compile("\\{[a-zA-Z0-9._-]+\\+?}");
    private static final Pattern HTTP_API_PARAMETER = Pattern.compile("\\{([a-zA-Z0-9._-]+|proxy\\+)}");

    private static final List<String> HTTP_API_CORS_PROPERTIES = List.of("AllowOrigins", "AllowMethods",
            "AllowHeaders", "ExposeHeaders", "MaxAge", "AllowCredentials");

    /** What SAM accepts as a logical id. */
    private static final Pattern ALPHANUMERIC = Pattern.compile("[A-Za-z0-9]+");
    /** The stage of an HTTP API that names none, served at the root of its URL. */
    private static final String DEFAULT_HTTP_STAGE = "$default";
    /** The properties a {@code ScheduleV2} event passes to its schedule as they are. */
    private static final List<String> SCHEDULE_PROPERTIES = List.of("Description", "ScheduleExpression",
            "ScheduleExpressionTimezone", "StartDate", "EndDate", "GroupName", "KmsKeyArn");

    private final ObjectMapper objectMapper;

    SamTransformProcessor(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    boolean hasSamTransform(JsonNode template) {
        JsonNode transform = template.path("Transform");
        if (transform.isString()) {
            return SAM_TRANSFORM.equals(JsonNodes.asText(transform));
        }
        if (transform.isArray()) {
            for (JsonNode t : transform) {
                if (SAM_TRANSFORM.equals(JsonNodes.asText(t))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Expands the template with no parameter values: a parameter reference SAM resolves falls back
     * to the parameter's {@code Default}. Every stack operation passes its values to
     * {@link #expandSamTemplate(JsonNode, Map)} instead.
     */
    JsonNode expandSamTemplate(JsonNode template) {
        return expandSamTemplate(template, Map.of());
    }

    /**
     * Expands the template with the stack's parameter values, which SAM's translator resolves
     * parameter references against (falling back to each parameter's {@code Default}).
     */
    JsonNode expandSamTemplate(JsonNode template, Map<String, String> parameterValues) {
        return expandSamTemplate(template, parameterValues, null);
    }

    /**
     * Expands the template with the stack's parameter values in the stack's {@code partition}, which decides the
     * name of an AWS managed policy SAM attaches (its X-Ray policy). Without a partition, a template needing one is
     * refused.
     */
    JsonNode expandSamTemplate(JsonNode template, Map<String, String> parameterValues, String partition) {
        if (!hasSamTransform(template)) {
            return template;
        }

        ObjectNode expanded = (ObjectNode) template.deepCopy();
        expanded.remove("Transform");

        // Globals is a SAM-only top-level section: capture it for merging into resources, then strip
        // it from the emitted CloudFormation template up front so it is removed on every return path
        // (including the early return below when Resources is absent or not an object).
        JsonNode globals = expanded.path("Globals");
        expanded.remove("Globals");
        // SAM refuses any Globals property it does not list for a section. AutoPublishCodeSha256 and
        // VersionDescription are two of them: one value there would name, or describe, every
        // function's version.
        for (String property : List.of("AutoPublishCodeSha256", "VersionDescription")) {
            refuseGlobal(globals, "Function", property);
        }
        refuseGlobal(globals, "HttpApi", "StageName");

        JsonNode resources = expanded.path("Resources");
        if (!resources.isObject()) {
            return expanded;
        }

        ObjectNode expandedResources = (ObjectNode) resources;
        List<String> samLogicalIds = new ArrayList<>();
        resources.propertyNames().iterator().forEachRemaining(logicalId -> {
            String type = JsonNodes.asText(resources.path(logicalId).path("Type"), "");
            if (type.startsWith("AWS::Serverless::")) {
                samLogicalIds.add(logicalId);
            }
        });

        expandServerlessLayers(expanded, expandedResources, globals, parameterValues);
        samLogicalIds.removeIf(id -> !expandedResources.has(id));

        // Collect implicit-API routes from function Api events before the functions are expanded.
        List<ApiRoute> apiRoutes = collectApiRoutes(samLogicalIds, resources);

        // Collect explicit HttpApi routes (Function Events of Type HttpApi bound to an
        // AWS::Serverless::HttpApi via ApiId: {Ref: <logicalId>}) before either side is expanded,
        // so expansion order between the Function and the HttpApi resource doesn't matter.
        List<HttpApiRoute> httpApiRoutes = collectHttpApiRoutes(samLogicalIds, resources);
        Map<String, String> generatedReferences = new LinkedHashMap<>();
        Map<String, List<String>> apiStageDependencies = new LinkedHashMap<>();

        for (String logicalId : samLogicalIds) {
            JsonNode resDef = resources.get(logicalId);
            String type = JsonNodes.asText(resDef.path("Type"));
            JsonNode properties = resDef.path("Properties");

            // SAM CLI writes SamResourceId (in Metadata) for every AWS::Serverless::* resource it
            // transforms, not only state machines, and CloudFormation carries a resource's
            // Metadata/DependsOn/Condition/DeletionPolicy/UpdateReplacePolicy through a transform
            // unchanged. Each arm's generated resource lands back at the same logicalId key, so
            // copyResourceLevelAttributes runs once per arm, right after that arm builds its node.
            switch (type) {
                case "AWS::Serverless::Function" -> {
                    String aliasId = expandServerlessFunction(logicalId, mergeGlobals(globals, "Function", properties),
                            resDef, expanded, expandedResources, parameterValues, partition);
                    if (aliasId != null) {
                        generatedReferences.put(logicalId + ".Alias", aliasId);
                    }
                    copyResourceLevelAttributes(resDef, (ObjectNode) expandedResources.path(logicalId));
                }
                case "AWS::Serverless::WebFunction" ->
                        expandWebFunction(logicalId, resDef, mergeGlobals(globals, "WebFunction", properties),
                                expandedResources, template, parameterValues, partition);
                case "AWS::Serverless::SimpleTable" -> {
                    expandServerlessSimpleTable(logicalId, mergeGlobals(globals, "SimpleTable", properties), expandedResources);
                    copyResourceLevelAttributes(resDef, (ObjectNode) expandedResources.path(logicalId));
                }
                case "AWS::Serverless::Api" -> {
                    String stageId = expandServerlessApi(logicalId, mergeGlobals(globals, "Api", properties),
                            expandedResources, apiStageDependencies);
                    generatedReferences.put(logicalId + ".Stage", stageId);
                    // The deployment expandServerlessApi generated, as its stage names it.
                    generatedReferences.put(logicalId + ".Deployment", JsonNodes.asText(
                            expandedResources.path(stageId).path("Properties").path("DeploymentId").path("Ref")));
                    copyResourceLevelAttributes(resDef, (ObjectNode) expandedResources.path(logicalId));
                }
                case "AWS::Serverless::HttpApi" -> {
                    String stageId = expandServerlessHttpApi(logicalId, mergeGlobals(globals, "HttpApi", properties),
                            httpApiRoutes, expandedResources, apiStageDependencies, expanded, parameterValues);
                    generatedReferences.put(logicalId + ".Stage", stageId);
                    copyResourceLevelAttributes(resDef, (ObjectNode) expandedResources.path(logicalId));
                }
                case "AWS::Serverless::StateMachine" ->
                        // Globals.StateMachine is intentionally not merged in: SAM's schema accepts
                        // exactly one key there (PropagateTags), unimplemented here, and
                        // mergeGlobals deep-merges any key it is given, which would make floci
                        // honour a Globals.StateMachine.Role that AWS itself rejects.
                        // copyResourceLevelAttributes runs inside expandServerlessStateMachine
                        // itself (its one caller already owning the source resDef).
                        expandServerlessStateMachine(logicalId, resDef, expandedResources);
                // Warn: the type stays in the template and the provisioner stubs it, so at debug
                // this is the first of two silences on one path and the stack still reports green.
                default -> LOG.warnv("Unsupported SAM resource type {0} ({1}): left in the "
                        + "template for the CloudFormation provisioner.", type, logicalId);
            }
        }

        // Synthesize the implicit REST API (RestApi + resources + methods + AWS_PROXY integrations +
        // deployment + stage + lambda permissions) for functions that declare Api events without an
        // explicit RestApiId — matching SAM's implicit-API behavior so the deployed service is reachable.
        if (!apiRoutes.isEmpty()) {
            generateImplicitApi(apiRoutes, globals(template), expandedResources);
        }

        apiStageDependencies.keySet().removeIf(template.path("Resources")::has);
        if (!apiStageDependencies.isEmpty()) {
            rewriteResourceDependencies(expandedResources, id -> resolveApiStageDependency(id, apiStageDependencies));
        }
        rewriteGeneratedReferences(expanded, generatedReferences);
        return expanded;
    }

    private static void refuseGlobal(JsonNode globals, String section, String property) {
        if (globals.path(section).has(property)) {
            throw new AwsException("ValidationError", "'Globals' section is invalid. '" + property
                    + "' is not a supported property of '" + section + "'.", 400);
        }
    }

    private void rewriteGeneratedReferences(JsonNode node, Map<String, String> generatedReferences) {
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            if (object.size() == 1 && object.path("Ref").isString()) {
                String generatedId = generatedReferences.get(JsonNodes.asText(object.path("Ref")));
                if (generatedId != null) {
                    object.put("Ref", generatedId);
                }
                return;
            }
            object.values().iterator().forEachRemaining(child -> rewriteGeneratedReferences(child, generatedReferences));
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                rewriteGeneratedReferences(child, generatedReferences);
            }
        }
    }

    private void expandServerlessLayers(ObjectNode template, ObjectNode resources, JsonNode globals,
                                        Map<String, String> parameterValues) {
        Map<String, String> layerIds = new LinkedHashMap<>();
        List<String> ids = new ArrayList<>();
        resources.propertyNames().iterator().forEachRemaining(ids::add);
        for (String id : ids) {
            JsonNode source = resources.path(id);
            if (!"AWS::Serverless::LayerVersion".equals(JsonNodes.asText(source.path("Type")))) {
                continue;
            }
            JsonNode properties = source.path("Properties");
            JsonNode resolvedProperties = resolveParameterRefs(properties, template, parameterValues);
            // Deploy with the original ContentUri expressions so CloudFormation resolves parameters
            // once, at deploy: a resolved value that itself holds a ${...} would resolve twice. The
            // resolved copy is what SAM hashes, so a versioned package still changes the logical id.
            JsonNode uri = properties.path("ContentUri");
            ObjectNode content = objectMapper.createObjectNode();
            if (uri.isObject() && uri.hasNonNull("Bucket") && uri.hasNonNull("Key")) {
                copyRenamed(uri, "Bucket", content, "S3Bucket");
                copyRenamed(uri, "Key", content, "S3Key");
                copyRenamed(uri, "Version", content, "S3ObjectVersion");
            } else {
                // A plain location is split as written, and a whole ContentUri reference resolves to
                // the location itself, so the resolved value is what gets split. The object form
                // above keeps its expressions for the template engine to resolve at deploy.
                JsonNode resolvedUri = resolvedProperties.path("ContentUri");
                String location = null;
                if (uri.isString()) {
                    location = JsonNodes.asText(uri);
                } else if (resolvedUri.isString()) {
                    location = JsonNodes.asText(resolvedUri);
                }
                if (location == null) {
                    throw invalidResource(id, "'ContentUri' requires Bucket and Key properties to be specified.");
                }
                Matcher match = S3_DEFINITION_URI.matcher(location);
                if (!match.matches()) {
                    throw invalidResource(id, "'ContentUri' must specify a packaged S3 location.");
                }
                content.put("S3Bucket", match.group("bucket"));
                content.put("S3Key", match.group("key"));
                if (match.group("version") != null) {
                    content.put("S3ObjectVersion", match.group("version"));
                }
            }
            String retention = JsonNodes.asText(resolvedProperties.path("RetentionPolicy"), null);
            if (retention != null && !List.of("Retain", "Delete").contains(retention)) {
                throw invalidResource(id, "'RetentionPolicy' must be 'Retain' or 'Delete'.");
            }
            ObjectNode layer = objectMapper.createObjectNode();
            layer.put("Type", "AWS::Lambda::LayerVersion");
            copyResourceLevelAttributes(source, layer);
            if (retention != null || !layer.has("DeletionPolicy")) {
                layer.put("DeletionPolicy", retention == null ? "Retain" : retention);
            }
            ObjectNode target = layer.putObject("Properties");
            target.set("Content", content);
            target.set("LayerName", properties.hasNonNull("LayerName")
                    ? properties.get("LayerName").deepCopy() : StringNode.valueOf(id));
            for (String key : List.of("Description", "LicenseInfo", "CompatibleRuntimes", "CompatibleArchitectures")) {
                copyIfPresent(properties, key, target);
            }
            ObjectNode hashResource = (ObjectNode) source.deepCopy();
            hashResource.set("Properties", resolvedProperties);
            hashResource.remove(List.of("Metadata", "DeletionPolicy", "UpdateReplacePolicy"));
            ObjectNode hashInput = objectMapper.createObjectNode();
            hashInput.set(id, hashResource);
            String generatedId = id + samHashSuffix(hashInput, id);
            if (resources.has(generatedId)) {
                throw invalidResource(id, "Generated layer logical id conflicts with resource '" + generatedId + "'.");
            }
            resources.remove(id);
            resources.set(generatedId, layer);
            layerIds.put(id, generatedId);
        }
        if (!layerIds.isEmpty()) {
            rewriteLayerReferences(template, layerIds);
            rewriteLayerReferences(globals, layerIds);
            rewriteResourceDependencies(resources, layerIds::get);
        }
    }

    private void rewriteLayerReferences(JsonNode node, Map<String, String> ids) {
        if (node instanceof ObjectNode object) {
            if (object.path("Ref").isString() && ids.containsKey(JsonNodes.asText(object.path("Ref")))) {
                object.put("Ref", ids.get(JsonNodes.asText(object.path("Ref"))));
            }
            JsonNode getAtt = object.path("Fn::GetAtt");
            if (getAtt instanceof ArrayNode array && !array.isEmpty() && ids.containsKey(JsonNodes.asText(array.get(0)))) {
                array.set(0, StringNode.valueOf(ids.get(JsonNodes.asText(array.get(0)))));
            } else if (getAtt.isString()) {
                object.put("Fn::GetAtt", rewriteLayerName(JsonNodes.asText(getAtt), ids));
            }
            JsonNode sub = object.path("Fn::Sub");
            if (sub.isString()) {
                object.put("Fn::Sub", rewriteLayerSub(JsonNodes.asText(sub), ids, objectMapper.createObjectNode()));
            } else if (sub instanceof ArrayNode array && array.size() == 2 && array.get(0).isString()) {
                array.set(0, StringNode.valueOf(rewriteLayerSub(JsonNodes.asText(array.get(0)), ids, array.get(1))));
                // Only the map's values are intrinsic contexts; its keys are local variable names
                // that may themselves be spelled Ref, so walk the values, never the map container.
                if (array.get(1) instanceof ObjectNode variables) {
                    variables.values().iterator().forEachRemaining(value -> rewriteLayerReferences(value, ids));
                }
            }
            // The Fn::Sub node is fully handled above, so skip it here; recursing into its variables
            // map would treat a variable literally named Ref as a Ref-intrinsic and rewrite it.
            List<String> keys = new ArrayList<>();
            object.propertyNames().iterator().forEachRemaining(keys::add);
            for (String key : keys) {
                if (!"Fn::Sub".equals(key)) {
                    rewriteLayerReferences(object.get(key), ids);
                }
            }
        } else if (node.isArray()) {
            node.forEach(child -> rewriteLayerReferences(child, ids));
        }
    }

    private static String resolveApiStageDependency(String id, Map<String, List<String>> stageIds) {
        List<String> targets = stageIds.get(id);
        if (targets == null) {
            return null;
        }
        if (targets.size() > 1) {
            throw new AwsException("ValidationError", "Ambiguous SAM API stage dependency '" + id + "'.", 400);
        }
        return targets.getFirst();
    }

    private static void rewriteResourceDependencies(ObjectNode resources, Function<String, String> resolve) {
        for (JsonNode resource : resources) {
            if (resource instanceof ObjectNode object) {
                rewriteDependencies(object, resolve);
            }
        }
    }

    private static void rewriteDependencies(ObjectNode resource, Function<String, String> resolve) {
        JsonNode dependsOn = resource.path("DependsOn");
        if (dependsOn.isString()) {
            String replacement = resolve.apply(dependsOn.asString());
            if (replacement != null) {
                resource.put("DependsOn", replacement);
            }
        } else if (dependsOn instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                String replacement = resolve.apply(JsonNodes.asText(array.get(i)));
                if (replacement != null) {
                    array.set(i, StringNode.valueOf(replacement));
                }
            }
        }
    }

    private static String rewriteLayerName(String name, Map<String, String> ids) {
        int dot = name.indexOf('.');
        String id = dot < 0 ? name : name.substring(0, dot);
        return ids.getOrDefault(id, id) + (dot < 0 ? "" : name.substring(dot));
    }

    private static String rewriteLayerSub(String text, Map<String, String> ids, JsonNode variables) {
        Matcher matcher = SUB_REFERENCE.matcher(text);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            String replacement = variables.has(name) ? name : rewriteLayerName(name, ids);
            matcher.appendReplacement(result, Matcher.quoteReplacement("${" + replacement + "}"));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private JsonNode globals(JsonNode template) {
        return template.path("Globals");
    }

    private record ApiRoute(String functionLogicalId, String path, String httpMethod, String authorizerName) {}

    private List<ApiRoute> collectApiRoutes(List<String> samLogicalIds, JsonNode resources) {
        List<ApiRoute> routes = new ArrayList<>();
        for (String logicalId : samLogicalIds) {
            JsonNode resDef = resources.get(logicalId);
            if (!"AWS::Serverless::Function".equals(JsonNodes.asText(resDef.path("Type")))) {
                continue;
            }
            JsonNode events = resDef.path("Properties").path("Events");
            if (!events.isObject()) {
                continue;
            }
            Iterator<Map.Entry<String, JsonNode>> it = events.properties().iterator();
            while (it.hasNext()) {
                JsonNode ev = it.next().getValue();
                if (!"Api".equals(JsonNodes.asText(ev.path("Type")))) {
                    continue;
                }
                JsonNode p = ev.path("Properties");
                JsonNode restApiId = p.path("RestApiId");
                if (!restApiId.isMissingNode() && !restApiId.isNull()) {
                    continue; // bound to an explicit API — not an implicit-API route (null == implicit)
                }
                JsonNode pathNode = p.path("Path");
                if (!pathNode.isString()) {
                    continue; // implicit routing needs a literal path; skip intrinsics (Ref/Fn::Sub)
                }
                JsonNode methodNode = p.path("Method");
                String method = methodNode.isString() ? JsonNodes.asText(methodNode) : "ANY";
                String authorizerName = JsonNodes.asText(p.path("Auth").path("Authorizer"), null);
                routes.add(new ApiRoute(logicalId, JsonNodes.asText(pathNode), method, authorizerName));
            }
        }
        return routes;
    }

    /**
     * @param noAuthorizer true when this event declares {@code Auth: {Authorizer: NONE}},
     *                     overriding the API's {@code DefaultAuthorizer} for this route specifically
     *                     (SAM's documented per-event opt-out of the default authorizer).
     */
    private record HttpApiRoute(String functionLogicalId, String apiLogicalId, String path, String httpMethod,
                                boolean noAuthorizer) {}

    /**
     * Collects HttpApi-typed Function events bound to an explicit {@code AWS::Serverless::HttpApi}
     * via {@code ApiId: {Ref: <logicalId>}}. Events with no {@code ApiId} (SAM's implicit HttpApi,
     * auto-created rather than declared as its own resource) are intentionally not handled here —
     * that is a separate expansion path, mirroring how {@link #collectApiRoutes} and
     * {@link #generateImplicitApi} are already split out from {@link #expandServerlessApi}'s
     * explicit-REST-API handling.
     */
    private List<HttpApiRoute> collectHttpApiRoutes(List<String> samLogicalIds, JsonNode resources) {
        List<HttpApiRoute> routes = new ArrayList<>();
        for (String logicalId : samLogicalIds) {
            JsonNode resDef = resources.get(logicalId);
            if (!"AWS::Serverless::Function".equals(JsonNodes.asText(resDef.path("Type")))) {
                continue;
            }
            JsonNode events = resDef.path("Properties").path("Events");
            if (!events.isObject()) {
                continue;
            }
            Iterator<Map.Entry<String, JsonNode>> it = events.properties().iterator();
            while (it.hasNext()) {
                JsonNode ev = it.next().getValue();
                if (!"HttpApi".equals(JsonNodes.asText(ev.path("Type")))) {
                    continue;
                }
                JsonNode p = ev.path("Properties");
                String apiLogicalId = JsonNodes.asText(p.path("ApiId").path("Ref"), null);
                if (apiLogicalId == null) {
                    continue; // no explicit ApiId (implicit HttpApi) — not handled by this path
                }
                JsonNode pathNode = p.path("Path");
                if (!pathNode.isString()) {
                    continue; // needs a literal path; skip intrinsics (Ref/Fn::Sub)
                }
                JsonNode methodNode = p.path("Method");
                String method = methodNode.isString() ? JsonNodes.asText(methodNode) : "ANY";
                boolean noAuthorizer = "NONE".equals(JsonNodes.asText(p.path("Auth").path("Authorizer"), null));
                routes.add(new HttpApiRoute(logicalId, apiLogicalId, JsonNodes.asText(pathNode), method, noAuthorizer));
            }
        }
        return routes;
    }

    /** Returns the logical ID of the stage it generates. */
    private String expandServerlessHttpApi(String logicalId, JsonNode properties, List<HttpApiRoute> allRoutes,
                                           ObjectNode resources, Map<String, List<String>> stageDependencies,
                                           JsonNode template, Map<String, String> parameterValues) {
        resources.remove(logicalId);

        ObjectNode apiDef = objectMapper.createObjectNode();
        apiDef.put("Type", "AWS::ApiGatewayV2::Api");
        ObjectNode apiProps = objectMapper.createObjectNode();
        JsonNode name = properties.path("Name");
        apiProps.set("Name", !name.isMissingNode() ? name.deepCopy() : objectMapper.getNodeFactory().textNode(logicalId));
        apiProps.put("ProtocolType", "HTTP");
        copyIfPresent(properties, "Description", apiProps);

        // Preserve inline OpenAPI route definitions so the ApiGatewayV2 provisioner can
        // materialize the routes and integrations declared by SAM DefinitionBody. An HttpApi
        // declaring neither DefinitionBody nor DefinitionUri is also accepted: measured against
        // real AWS, us-east-1, create-change-set, it still expands to a bare
        // AWS::ApiGatewayV2::Api and its default stage, carrying no Body and no BodyS3Location.
        applyDefinitionSource(logicalId, properties, apiProps);
        applyHttpApiCors(logicalId, properties.path("CorsConfiguration"), apiProps, template, parameterValues);
        apiDef.set("Properties", apiProps);
        resources.set(logicalId, apiDef);

        // Auth.Authorizers -> one AWS::ApiGatewayV2::Authorizer per entry, keyed by SAM authorizer
        // name so routes referencing Auth.DefaultAuthorizer (the only form handled here — per-route
        // Auth overrides are not expanded) can resolve the logical id to Ref.
        Map<String, String> authorizerLogicalIdsByName = new LinkedHashMap<>();
        JsonNode auth = properties.path("Auth");
        JsonNode authorizers = auth.path("Authorizers");
        if (authorizers.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = authorizers.properties().iterator();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> entry = it.next();
                String authorizerName = entry.getKey();
                String authorizerLogicalId = uniqueId(logicalId + sanitize(authorizerName) + "Authorizer", resources);
                resources.set(authorizerLogicalId, buildHttpApiAuthorizer(logicalId, authorizerName, entry.getValue()));
                authorizerLogicalIdsByName.put(authorizerName, authorizerLogicalId);
            }
        }
        String defaultAuthorizerName = JsonNodes.asText(auth.path("DefaultAuthorizer"), null);
        String defaultAuthorizerLogicalId = defaultAuthorizerName != null
                ? authorizerLogicalIdsByName.get(defaultAuthorizerName) : null;

        String stageLogicalId = uniqueId(logicalId + "ApiDefaultStage", resources);
        ObjectNode stageDef = objectMapper.createObjectNode();
        stageDef.put("Type", "AWS::ApiGatewayV2::Stage");
        ObjectNode stageProps = objectMapper.createObjectNode();
        stageProps.set("ApiId", ref(logicalId));
        JsonNode declaredStageName = properties.path("StageName");
        // SAM takes an empty name for an absent one.
        boolean namesStage = !declaredStageName.isMissingNode() && !declaredStageName.isNull()
                && !(declaredStageName.isString() && declaredStageName.asString().isEmpty());
        JsonNode stageName = namesStage ? declaredStageName : StringNode.valueOf(DEFAULT_HTTP_STAGE);
        stageProps.set("StageName", stageName.deepCopy());
        addStageDependency(logicalId, stageName, stageLogicalId, stageDependencies);
        stageProps.put("AutoDeploy", true);
        stageDef.set("Properties", stageProps);
        resources.set(stageLogicalId, stageDef);

        for (HttpApiRoute route : allRoutes) {
            if (!logicalId.equals(route.apiLogicalId())) {
                continue;
            }
            JsonNode defaultAuthorizer = defaultAuthorizerName == null
                    ? objectMapper.missingNode() : authorizers.path(defaultAuthorizerName);
            if (mergeHttpApiRouteIntoDefinitionBody(apiProps.path("Body"), route,
                    defaultAuthorizerName, defaultAuthorizer)) {
                expandHttpApiPermission(logicalId, route, resources);
                continue;
            }
            expandHttpApiRoute(logicalId, route, defaultAuthorizerLogicalId, resources);
        }
        return stageLogicalId;
    }

    /**
     * Sets the CORS configuration SAM gives an HTTP API, with SAM's own refusals. SAM writes it into the OpenAPI
     * document as {@code x-amazon-apigateway-cors}, over what the document declares there. Floci sets the API's
     * {@code CorsConfiguration}, which its provisioner reads. A property is checked with its parameters resolved,
     * as SAM does, but emitted as written, so a reference to a list parameter stays a list.
     */
    private void applyHttpApiCors(String logicalId, JsonNode cors, ObjectNode apiProps, JsonNode template,
                                  Map<String, String> parameterValues) {
        if (isPropertyPresent(cors) && !cors.isBoolean() && !cors.isObject()) {
            throw invalidResource(logicalId, "Type of property 'CorsConfiguration' is invalid.");
        }
        JsonNode resolved = resolveParameterRefs(cors, template, parameterValues);
        if (!isTruthy(resolved)) {
            return;
        }
        if (apiProps.has("BodyS3Location")) {
            throw invalidResource(logicalId,
                    "Cors works only with inline OpenApi specified in 'DefinitionBody' property.");
        }
        ArrayNode anyOrigin = objectMapper.createArrayNode().add("*");
        JsonNode given = cors;
        if (resolved.isBoolean()) {
            given = objectMapper.createObjectNode().set("AllowOrigins", anyOrigin);
            resolved = given;
        } else if (!resolved.isObject()) {
            throw invalidResource(logicalId, "Invalid value for 'Cors' property.");
        }
        boolean intrinsic = isIntrinsicObject(resolved);
        if (!intrinsic) {
            for (String key : resolved.propertyNames()) {
                if (!HTTP_API_CORS_PROPERTIES.contains(key)) {
                    throw invalidResource(logicalId, "Invalid key '" + key + "' for 'Cors' property.");
                }
            }
        }
        JsonNode body = apiProps.path("Body");
        // SAM generates a definition in place of an empty one.
        if (isTruthy(body) && !(body.path("paths").isObject()
                && SamRestApiAuth.isOpenApi3Version(body.path("openapi")))) {
            throw invalidResource(logicalId, "Unable to add Cors configuration because 'DefinitionBody' does not "
                    + "contain a valid OpenApi definition.");
        }
        if (intrinsic) {
            apiProps.set("CorsConfiguration", given.deepCopy());
            return;
        }
        if (isTrue(resolved.path("AllowCredentials")) && anyOrigin.equals(resolved.path("AllowOrigins"))) {
            throw invalidResource(logicalId, "Unable to add Cors configuration because 'AllowCredentials' can not be "
                    + "true when 'AllowOrigin' is \"'*'\" or not set.");
        }

        JsonNode declared = body.path("x-amazon-apigateway-cors");
        ObjectNode merged = objectMapper.createObjectNode();
        for (String property : HTTP_API_CORS_PROPERTIES) {
            JsonNode value = resolved.path(property);
            boolean overrides = switch (property) {
                case "MaxAge" -> isPropertyPresent(value);
                case "AllowCredentials" -> isTrue(value);
                default -> isTruthy(value);
            };
            JsonNode effective = overrides ? given.path(property)
                    : declared.path(Character.toLowerCase(property.charAt(0)) + property.substring(1));
            if (isPropertyPresent(effective)) {
                merged.set(property, effective.deepCopy());
            }
        }
        if (!merged.isEmpty()) {
            apiProps.set("CorsConfiguration", merged);
        }
    }

    private static boolean isTrue(JsonNode value) {
        return value.isBoolean() && isTruthy(value);
    }

    /**
     * Accepts the logical ID SAM gives an API's stage, which templates use in {@code DependsOn}, for the one it is
     * deployed under. The deployed ID stays as it is, so an update of an existing stack keeps its stage. A name that
     * is an intrinsic is not part of SAM's ID, and the hashed ID of a name with other characters is not accepted.
     */
    private static void addStageDependency(String apiLogicalId, JsonNode stageName, String stageLogicalId,
                                           Map<String, List<String>> stageDependencies) {
        String samStageId;
        if (!stageName.isString()) {
            samStageId = apiLogicalId + "Stage";
        } else if (DEFAULT_HTTP_STAGE.equals(stageName.asString())) {
            samStageId = apiLogicalId + "ApiGatewayDefaultStage";
        } else if (ALPHANUMERIC.matcher(stageName.asString()).matches()) {
            samStageId = apiLogicalId + stageName.asString() + "Stage";
        } else {
            return;
        }
        if (!samStageId.equals(stageLogicalId)) {
            stageDependencies.computeIfAbsent(samStageId, ignored -> new ArrayList<>()).add(stageLogicalId);
        }
    }

    /**
     * SAM merges a Function HttpApi event into an existing OpenAPI operation instead of emitting a
     * second route with the same key. Preserve the operation's documentation while adding the
     * Lambda integration only when the body does not already provide one.
     */
    private boolean mergeHttpApiRouteIntoDefinitionBody(JsonNode definitionBody, HttpApiRoute route,
                                                         String defaultAuthorizerName,
                                                         JsonNode defaultAuthorizer) {
        JsonNode pathItem = definitionBody.path("paths").path(route.path());
        if (!pathItem.isObject()) {
            return false;
        }
        String operationName = "ANY".equalsIgnoreCase(route.httpMethod())
                ? "x-amazon-apigateway-any-method" : route.httpMethod();
        JsonNode operation = fieldIgnoreCase(pathItem, operationName);
        if (!operation.isObject()) {
            return false;
        }
        ObjectNode operationObject = (ObjectNode) operation;
        if (!operationObject.path("x-amazon-apigateway-integration").isObject()) {
            ObjectNode integration = objectMapper.createObjectNode();
            integration.put("type", "aws_proxy");
            integration.put("httpMethod", "POST");
            integration.put("payloadFormatVersion", "2.0");
            integration.set("uri", lambdaInvokeUri(route.functionLogicalId()));
            operationObject.set("x-amazon-apigateway-integration", integration);
        }
        applyMergedHttpApiRouteAuthorization(definitionBody, operationObject, route,
                defaultAuthorizerName, defaultAuthorizer);
        return true;
    }

    /**
     * The SAM translator mutates matching DefinitionBody operations with both the Function event's
     * integration and its effective authorization. Without the latter, merging an authenticated
     * event would silently expose the route because the API Gateway V2 body importer defaults the
     * operation to {@code NONE}.
     */
    private void applyMergedHttpApiRouteAuthorization(JsonNode definitionBody, ObjectNode operation,
                                                       HttpApiRoute route, String defaultAuthorizerName,
                                                       JsonNode defaultAuthorizer) {
        if (route.noAuthorizer()) {
            // SAM represents this opt-out with a synthetic NONE requirement. An empty operation-level
            // OpenAPI security array is the standard equivalent and is understood by our body importer.
            operation.set("security", objectMapper.createArrayNode());
            return;
        }
        if (defaultAuthorizerName == null || !defaultAuthorizer.isObject()
                || hasNonEmptySecurity(operation.get("security"))) {
            return;
        }

        // AWS SAM deliberately treats an absent, null, or empty operation security value as unset
        // when applying DefaultAuthorizer. A public per-event override is represented separately by
        // Authorizer: NONE and is handled above. Keep this truthiness rule aligned with
        // OpenApiEditor.set_path_default_authorizer:
        // https://github.com/aws/serverless-application-model/blob/develop/samtranslator/open_api/open_api.py
        addOpenApiJwtAuthorizer(definitionBody, defaultAuthorizerName, defaultAuthorizer);
        ObjectNode requirement = objectMapper.createObjectNode();
        JsonNode configuredScopes = defaultAuthorizer.path("AuthorizationScopes");
        requirement.set(defaultAuthorizerName, configuredScopes.isArray()
                ? configuredScopes.deepCopy() : objectMapper.createArrayNode());
        ArrayNode security = objectMapper.createArrayNode();
        security.add(requirement);
        operation.set("security", security);
    }

    private static boolean hasNonEmptySecurity(JsonNode security) {
        return security != null && !security.isNull()
                && (!security.isContainer() || security.size() > 0);
    }

    /**
     * Emits the same JWT security-scheme shape as
     * {@code ApiGatewayV2Authorizer.generate_openapi} in AWS SAM. The ApiGatewayV2 body provisioner
     * materializes this scheme first, then binds the operation's security requirement to it.
     */
    private void addOpenApiJwtAuthorizer(JsonNode definitionBody, String authorizerName,
                                         JsonNode samAuthorizer) {
        ObjectNode body = (ObjectNode) definitionBody;
        ObjectNode components = objectChild(body, "components", "DefinitionBody.components");
        ObjectNode schemes = objectChild(components, "securitySchemes",
                "DefinitionBody.components.securitySchemes");

        ObjectNode scheme = objectMapper.createObjectNode();
        scheme.put("type", "oauth2");
        ObjectNode extension = objectMapper.createObjectNode();
        extension.set("identitySource", resolveIdentitySource(authorizerName, samAuthorizer));
        extension.put("type", "jwt");

        JsonNode samJwt = samAuthorizer.path("JwtConfiguration");
        ObjectNode jwt = objectMapper.createObjectNode();
        JsonNode issuer = fieldIgnoreCase(samJwt, "issuer");
        if (!issuer.isMissingNode()) {
            jwt.set("issuer", issuer.deepCopy());
        }
        JsonNode audience = fieldIgnoreCase(samJwt, "audience");
        if (audience.isArray()) {
            jwt.set("audience", audience.deepCopy());
        }
        extension.set("jwtConfiguration", jwt);
        scheme.set("x-amazon-apigateway-authorizer", extension);
        schemes.set(authorizerName, scheme);
    }

    private ObjectNode objectChild(ObjectNode parent, String fieldName, String fieldPath) {
        JsonNode existing = parent.get(fieldName);
        if (existing == null || existing.isNull()) {
            ObjectNode created = objectMapper.createObjectNode();
            parent.set(fieldName, created);
            return created;
        }
        if (!existing.isObject()) {
            throw new AwsException("ValidationError", fieldPath + " must be an object", 400);
        }
        return (ObjectNode) existing;
    }

    private ObjectNode buildHttpApiAuthorizer(String apiLogicalId, String authorizerName, JsonNode samAuthorizer) {
        ObjectNode authDef = objectMapper.createObjectNode();
        authDef.put("Type", "AWS::ApiGatewayV2::Authorizer");
        ObjectNode authProps = objectMapper.createObjectNode();
        authProps.set("ApiId", ref(apiLogicalId));
        authProps.put("Name", authorizerName);
        authProps.put("AuthorizerType", "JWT");

        JsonNode jwtConfig = samAuthorizer.path("JwtConfiguration");
        if (!jwtConfig.isObject()) {
            throw new AwsException("ValidationError",
                    "OAuth2 Authorizer must define 'JwtConfiguration'; authorizer " + authorizerName, 400);
        }

        authProps.set("IdentitySource", resolveIdentitySource(authorizerName, samAuthorizer));

        ObjectNode jwtProps = objectMapper.createObjectNode();
        JsonNode issuer = fieldIgnoreCase(jwtConfig, "issuer");
        if (!issuer.isMissingNode()) {
            jwtProps.set("Issuer", issuer.deepCopy());
        }
        JsonNode audience = fieldIgnoreCase(jwtConfig, "audience");
        if (audience.isArray()) {
            jwtProps.set("Audience", audience.deepCopy());
        }
        authProps.set("JwtConfiguration", jwtProps);

        authDef.set("Properties", authProps);
        return authDef;
    }

    /**
     * SAM's {@code _get_jwt_configuration} lower-cases every key of the {@code JwtConfiguration}
     * map before reading it ({@code {k.lower(): v for k, v in props.items()}} in
     * samtranslator/model/apigatewayv2.py), so any casing of {@code issuer}/{@code audience} is
     * accepted, not just the two spellings the docs happen to show.
     */
    private JsonNode fieldIgnoreCase(JsonNode node, String fieldName) {
        Iterator<Map.Entry<String, JsonNode>> fields = node.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (field.getKey().equalsIgnoreCase(fieldName)) {
                return field.getValue();
            }
        }
        return objectMapper.missingNode();
    }

    /**
     * Resolves the SAM authorizer's {@code IdentitySource}, accepting either the documented array
     * form or a single scalar string — mirroring
     * the {@code AWS::ApiGatewayV2::Authorizer} provisioner's own IdentitySource parsing, since the raw
     * {@code AWS::ApiGatewayV2::Authorizer} resource this expands to accepts both. SAM itself
     * rejects a JWT authorizer with no {@code IdentitySource} ({@code _validate_jwt_authorizer} in
     * samtranslator/model/apigatewayv2.py), so an absent or empty value is a template error here
     * too.
     */
    private ArrayNode resolveIdentitySource(String authorizerName, JsonNode samAuthorizer) {
        ArrayNode identitySource = objectMapper.createArrayNode();
        JsonNode raw = samAuthorizer.path("IdentitySource");
        if (raw.isString()) {
            identitySource.add(JsonNodes.asText(raw));
        } else if (raw.isArray() && !raw.isEmpty()) {
            raw.forEach(v -> identitySource.add(JsonNodes.asText(v)));
        } else {
            throw new AwsException("ValidationError",
                    "OAuth2 Authorizer must define 'IdentitySource'; authorizer " + authorizerName, 400);
        }
        return identitySource;
    }

    private void expandHttpApiRoute(String apiLogicalId, HttpApiRoute route,
                                    String defaultAuthorizerLogicalId, ObjectNode resources) {
        String integrationLogicalId = uniqueId(
                apiLogicalId + "Integration" + sanitize(route.functionLogicalId()), resources);
        ObjectNode integDef = objectMapper.createObjectNode();
        integDef.put("Type", "AWS::ApiGatewayV2::Integration");
        ObjectNode integProps = objectMapper.createObjectNode();
        integProps.set("ApiId", ref(apiLogicalId));
        integProps.put("IntegrationType", "AWS_PROXY");
        integProps.set("IntegrationUri", lambdaInvokeUri(route.functionLogicalId()));
        integProps.put("PayloadFormatVersion", "2.0");
        integDef.set("Properties", integProps);
        resources.set(integrationLogicalId, integDef);

        String routeKey = route.httpMethod().toUpperCase() + " " + route.path();
        String routeLogicalId = uniqueId(
                apiLogicalId + "Route" + sanitize(route.functionLogicalId()) + sanitize(route.path()), resources);
        ObjectNode routeDef = objectMapper.createObjectNode();
        routeDef.put("Type", "AWS::ApiGatewayV2::Route");
        ObjectNode routeProps = objectMapper.createObjectNode();
        routeProps.set("ApiId", ref(apiLogicalId));
        routeProps.put("RouteKey", routeKey);
        if (defaultAuthorizerLogicalId != null && !route.noAuthorizer()) {
            routeProps.put("AuthorizationType", "JWT");
            routeProps.set("AuthorizerId", ref(defaultAuthorizerLogicalId));
        } else {
            routeProps.put("AuthorizationType", "NONE");
        }
        ObjectNode join = objectMapper.createObjectNode();
        ArrayNode joinArgs = objectMapper.createArrayNode();
        joinArgs.add("/");
        ArrayNode joinValues = objectMapper.createArrayNode();
        joinValues.add("integrations");
        joinValues.add(ref(integrationLogicalId));
        joinArgs.add(joinValues);
        join.set("Fn::Join", joinArgs);
        routeProps.set("Target", join);
        routeDef.set("Properties", routeProps);
        resources.set(routeLogicalId, routeDef);

        expandHttpApiPermission(apiLogicalId, route, resources);
    }

    private void expandHttpApiPermission(String apiLogicalId, HttpApiRoute route, ObjectNode resources) {
        String permissionLogicalId = uniqueId(
                route.functionLogicalId() + "HttpApiPermission" + sanitize(apiLogicalId), resources);
        ObjectNode perm = objectMapper.createObjectNode();
        perm.put("Type", "AWS::Lambda::Permission");
        String path = "$default".equals(route.path()) ? "" : permittedPath(route.path(), HTTP_API_PARAMETER);
        ObjectNode permProps = SamPolicies.apiEventPermission("HttpApi", ref(apiLogicalId),
                permittedMethod(route.httpMethod()), path);
        permProps.set("FunctionName", ref(route.functionLogicalId()));
        perm.set("Properties", permProps);
        resources.set(permissionLogicalId, perm);
    }

    /** The method a permission names for a route's: the translator writes {@code *} for every one. */
    private static String permittedMethod(String method) {
        return "any".equalsIgnoreCase(method) || "x-amazon-apigateway-any-method".equalsIgnoreCase(method) ? "*"
                : method.toUpperCase(Locale.ROOT);
    }

    /** The path a permission names for a route's: no slash at its end, each {@code parameter} a {@code *}. */
    private static String permittedPath(String path, Pattern parameter) {
        String trimmed = path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        return parameter.matcher(trimmed).replaceAll("*");
    }

    private Map<String, String> expandImplicitRestApiAuthorizers(String apiId, JsonNode auth,
                                                                   ObjectNode resources) {
        Map<String, String> logicalIds = new LinkedHashMap<>();
        JsonNode authorizers = auth.path("Authorizers");
        if (authorizers.isString()) {
            if (!"AWS_IAM".equals(JsonNodes.asText(authorizers))) {
                throw new AwsException("ValidationError",
                        "SAM Api Auth.Authorizers must be AWS_IAM or an authorizer map.", 400);
            }
            return logicalIds;
        }
        if (!authorizers.isObject()) {
            return logicalIds;
        }
        Iterator<Map.Entry<String, JsonNode>> it = authorizers.properties().iterator();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> entry = it.next();
            String name = entry.getKey();
            JsonNode config = entry.getValue();
            if (config.has("UserPoolArn")
                    || "COGNITO_USER_POOLS".equals(JsonNodes.asText(config.path("AuthType")))) {
                throw new AwsException("ValidationError",
                        "SAM implicit REST API authorizer " + name
                                + " configures a Cognito user pool authorizer, which Floci does not "
                                + "support for SAM implicit REST APIs yet.", 400);
            }
            String payloadType = JsonNodes.asText(config.path("FunctionPayloadType"), "TOKEN");
            if (!"REQUEST".equals(payloadType)) {
                throw new AwsException("ValidationError",
                        "SAM implicit REST API authorizer " + name + " uses unsupported FunctionPayloadType "
                                + payloadType + "; Floci currently supports REQUEST authorizers only.", 400);
            }
            JsonNode functionArn = config.get("FunctionArn");
            if (functionArn == null || functionArn.isNull() || functionArn.isMissingNode()) {
                throw new AwsException("ValidationError",
                        "SAM REQUEST authorizer " + name + " must define FunctionArn.", 400);
            }
            JsonNode identity = config.path("Identity");
            if (!identity.isObject()) {
                throw new AwsException("ValidationError",
                        "SAM REQUEST authorizer " + name + " must define Identity.", 400);
            }
            if (config.has("FunctionInvokeRole") && !config.path("FunctionInvokeRole").isNull()) {
                throw new AwsException("ValidationError",
                        "SAM REQUEST authorizer " + name + " uses FunctionInvokeRole, which Floci does not "
                                + "model yet; refusing to drop authorizer credentials silently.", 400);
            }

            String logicalId = uniqueId(apiId + sanitize(name) + "Authorizer", resources);
            ObjectNode def = objectMapper.createObjectNode();
            def.put("Type", "AWS::ApiGateway::Authorizer");
            ObjectNode props = objectMapper.createObjectNode();
            props.set("RestApiId", ref(apiId));
            props.put("Name", name);
            props.put("Type", "REQUEST");
            props.set("AuthorizerUri", authorizerInvokeUri(functionArn));

            String identitySource = requestAuthorizerIdentitySource(identity);
            if (identitySource != null) {
                props.put("IdentitySource", identitySource);
            }
            JsonNode reauthorizeEvery = identity.path("ReauthorizeEvery");
            if (!reauthorizeEvery.isMissingNode() && !reauthorizeEvery.isNull()) {
                if (!reauthorizeEvery.isIntegralNumber()
                        || JsonNodes.asInt(reauthorizeEvery, 0) < 0 || JsonNodes.asInt(reauthorizeEvery, 0) > 3600) {
                    throw new AwsException("ValidationError",
                            "SAM REQUEST authorizer " + name
                                    + " Identity.ReauthorizeEvery must be an integer from 0 to 3600.", 400);
                }
                props.set("AuthorizerResultTtlInSeconds", reauthorizeEvery.deepCopy());
            }
            def.set("Properties", props);
            resources.set(logicalId, def);
            logicalIds.put(name, logicalId);

            if (!JsonNodes.asBoolean(config.path("DisableFunctionDefaultPermissions"), false)) {
                ObjectNode permission = objectMapper.createObjectNode();
                permission.put("Type", "AWS::Lambda::Permission");
                ObjectNode permissionProps = SamPolicies.apiPermission("ApiGenerator._get_permission", ref(apiId));
                permissionProps.set("FunctionName", functionArn.deepCopy());
                permission.set("Properties", permissionProps);
                resources.set(uniqueId(logicalId + "Permission", resources), permission);
            }
        }
        return logicalIds;
    }

    private String requestAuthorizerIdentitySource(JsonNode identity) {
        if (!identity.isObject()) {
            return null;
        }
        List<String> sources = new ArrayList<>();
        appendIdentitySources(identity.path("Headers"), "method.request.header.", sources);
        appendIdentitySources(identity.path("QueryStrings"), "method.request.querystring.", sources);
        appendIdentitySources(identity.path("StageVariables"), "stageVariables.", sources);
        appendIdentitySources(identity.path("Context"), "context.", sources);
        return sources.isEmpty() ? null : String.join(",", sources);
    }

    private void appendIdentitySources(JsonNode values, String prefix, List<String> target) {
        if (!values.isArray()) {
            return;
        }
        for (JsonNode value : values) {
            if (value.isString() && !JsonNodes.asText(value).isBlank()) {
                target.add(prefix + JsonNodes.asText(value));
            }
        }
    }

    private ObjectNode authorizerInvokeUri(JsonNode functionArn) {
        ObjectNode sub = objectMapper.createObjectNode();
        ArrayNode args = objectMapper.createArrayNode();
        args.add("arn:${AWS::Partition}:apigateway:${AWS::Region}:lambda:path/2015-03-31/functions/${AuthorizerArn}/invocations");
        ObjectNode vars = objectMapper.createObjectNode();
        vars.set("AuthorizerArn", functionArn.deepCopy());
        args.add(vars);
        sub.set("Fn::Sub", args);
        return sub;
    }

    private void applyImplicitRestApiAuthorization(ObjectNode methodProperties, String requestedAuthorizer,
                                                   String defaultAuthorizer,
                                                   Map<String, String> authorizerLogicalIds) {
        String effective = requestedAuthorizer != null ? requestedAuthorizer : defaultAuthorizer;
        if (effective == null || "NONE".equals(effective)) {
            methodProperties.put("AuthorizationType", "NONE");
            return;
        }
        if ("AWS_IAM".equals(effective)) {
            methodProperties.put("AuthorizationType", "AWS_IAM");
            return;
        }
        String logicalId = authorizerLogicalIds.get(effective);
        if (logicalId == null) {
            throw new AwsException("ValidationError",
                    "SAM Api authorizer '" + effective + "' is not defined in Auth.Authorizers.", 400);
        }
        methodProperties.put("AuthorizationType", "CUSTOM");
        methodProperties.set("AuthorizerId", ref(logicalId));
    }

    private void generateImplicitApi(List<ApiRoute> routes, JsonNode globals, ObjectNode resources) {
        // Collision-safe: reuse "ServerlessRestApi" when free, otherwise a suffixed id, so an existing
        // resource with that logical id is never silently overwritten.
        final String apiId = uniqueId("ServerlessRestApi", resources);

        ObjectNode api = objectMapper.createObjectNode();
        api.put("Type", "AWS::ApiGateway::RestApi");
        ObjectNode apiProps = objectMapper.createObjectNode();
        JsonNode globalName = globals.path("Api").path("Name");
        if (globalName.isMissingNode() || globalName.isNull()) {
            apiProps.put("Name", apiId);
        } else {
            apiProps.set("Name", globalName.deepCopy());
        }
        api.set("Properties", apiProps);
        resources.set(apiId, api);

        JsonNode auth = globals.path("Api").path("Auth");
        Map<String, String> authorizerLogicalIds = expandImplicitRestApiAuthorizers(apiId, auth, resources);
        String defaultAuthorizer = JsonNodes.asText(auth.path("DefaultAuthorizer"), null);
        if (defaultAuthorizer == null && auth.path("Authorizers").isString()
                && "AWS_IAM".equals(JsonNodes.asText(auth.path("Authorizers")))) {
            defaultAuthorizer = "AWS_IAM";
        }
        if (defaultAuthorizer != null && !"AWS_IAM".equals(defaultAuthorizer)
                && !"NONE".equals(defaultAuthorizer)
                && !authorizerLogicalIds.containsKey(defaultAuthorizer)) {
            throw new AwsException("ValidationError",
                    "SAM Api authorizer '" + defaultAuthorizer + "' is not defined in Auth.Authorizers.", 400);
        }

        Map<String, String> pathToResource = new LinkedHashMap<>();
        List<String> methodIds = new ArrayList<>();
        List<ApiRoute> permitted = new ArrayList<>();
        Set<String> seenRoutes = new LinkedHashSet<>();

        for (ApiRoute r : routes) {
            String method = r.httpMethod().toUpperCase();
            if (!seenRoutes.add(r.path() + " " + method)) {
                continue; // API Gateway allows one method per verb per resource — skip duplicate (path, method)
            }
            String resourceId = ensureResourcePath(apiId, r.path(), pathToResource, resources);

            String methodLogicalId = uniqueId(
                    apiId + "Method" + sanitize(r.path()) + capitalize(method.toLowerCase()), resources);
            ObjectNode m = objectMapper.createObjectNode();
            m.put("Type", "AWS::ApiGateway::Method");
            ObjectNode mp = objectMapper.createObjectNode();
            mp.set("RestApiId", ref(apiId));
            mp.set("ResourceId", resourceId == null ? getAtt(apiId, "RootResourceId") : ref(resourceId));
            mp.put("HttpMethod", method);
            applyImplicitRestApiAuthorization(mp, r.authorizerName(), defaultAuthorizer, authorizerLogicalIds);
            ObjectNode integ = objectMapper.createObjectNode();
            integ.put("Type", "AWS_PROXY");
            integ.put("IntegrationHttpMethod", "POST");
            integ.set("Uri", lambdaInvokeUri(r.functionLogicalId()));
            mp.set("Integration", integ);
            m.set("Properties", mp);
            resources.set(methodLogicalId, m);
            methodIds.add(methodLogicalId);
            permitted.add(r);
        }

        for (ApiRoute r : permitted) {
            ObjectNode perm = objectMapper.createObjectNode();
            perm.put("Type", "AWS::Lambda::Permission");
            ObjectNode pp = SamPolicies.apiEventPermission("Api", ref(apiId), permittedMethod(r.httpMethod()),
                    permittedPath(r.path(), REST_API_PARAMETER));
            pp.set("FunctionName", ref(r.functionLogicalId()));
            perm.set("Properties", pp);
            resources.set(uniqueId(r.functionLogicalId() + "ApiPermission", resources), perm);
        }

        String deploymentId = uniqueId(apiId + "Deployment", resources);
        ObjectNode dep = objectMapper.createObjectNode();
        dep.put("Type", "AWS::ApiGateway::Deployment");
        ObjectNode dp = objectMapper.createObjectNode();
        dp.set("RestApiId", ref(apiId));
        dep.set("Properties", dp);
        ArrayNode dependsOn = objectMapper.createArrayNode();
        methodIds.forEach(dependsOn::add);
        dep.set("DependsOn", dependsOn);
        resources.set(deploymentId, dep);

        ObjectNode stage = objectMapper.createObjectNode();
        stage.put("Type", ApiGatewayRestApiCfnProvisioner.STAGE);
        ObjectNode sp = objectMapper.createObjectNode();
        sp.set("RestApiId", ref(apiId));
        sp.set("DeploymentId", ref(deploymentId));
        sp.put("StageName", "Prod");
        stage.set("Properties", sp);
        resources.set(uniqueId(apiId + "ProdStage", resources), stage);
    }

    /** Builds the API Gateway resource chain for a path; returns the leaf resource logical id (null = root). */
    private String ensureResourcePath(String apiId, String path, Map<String, String> pathToResource, ObjectNode resources) {
        String trimmed = path.startsWith("/") ? path.substring(1) : path;
        if (trimmed.isEmpty()) {
            return null;
        }
        String cumulative = "";
        String parentResourceId = null;
        String leaf = null;
        for (String segment : trimmed.split("/")) {
            if (segment.isEmpty()) {
                continue;
            }
            cumulative = cumulative + "/" + segment;
            String resId = pathToResource.get(cumulative);
            if (resId == null) {
                resId = uniqueId(apiId + "Resource" + sanitize(cumulative), resources);
                ObjectNode res = objectMapper.createObjectNode();
                res.put("Type", "AWS::ApiGateway::Resource");
                ObjectNode rp = objectMapper.createObjectNode();
                rp.set("RestApiId", ref(apiId));
                rp.set("ParentId", parentResourceId == null ? getAtt(apiId, "RootResourceId") : ref(parentResourceId));
                rp.put("PathPart", segment);
                res.set("Properties", rp);
                resources.set(resId, res);
                pathToResource.put(cumulative, resId);
            }
            parentResourceId = resId;
            leaf = resId;
        }
        return leaf;
    }

    private ObjectNode ref(String logicalId) {
        ObjectNode n = objectMapper.createObjectNode();
        n.put("Ref", logicalId);
        return n;
    }

    private ObjectNode getAtt(String logicalId, String attribute) {
        ObjectNode n = objectMapper.createObjectNode();
        ArrayNode a = objectMapper.createArrayNode();
        a.add(logicalId);
        a.add(attribute);
        n.set("Fn::GetAtt", a);
        return n;
    }

    /** Two-arg Fn::Sub producing the AWS_PROXY integration URI for a function (the form floci resolves). */
    private ObjectNode lambdaInvokeUri(String functionLogicalId) {
        ObjectNode sub = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        arr.add("arn:${AWS::Partition}:apigateway:${AWS::Region}:lambda:path/2015-03-31/functions/${FnArn}/invocations");
        ObjectNode vars = objectMapper.createObjectNode();
        vars.set("FnArn", getAtt(functionLogicalId, "Arn"));
        arr.add(vars);
        sub.set("Fn::Sub", arr);
        return sub;
    }

    private String sanitize(String s) {
        StringBuilder b = new StringBuilder();
        boolean upper = true;
        for (char c : s.toCharArray()) {
            if (Character.isLetterOrDigit(c)) {
                b.append(upper ? Character.toUpperCase(c) : c);
                upper = false;
            } else {
                upper = true;
            }
        }
        return b.length() == 0 ? "Root" : b.toString();
    }

    private String capitalize(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private String uniqueId(String base, ObjectNode resources) {
        String id = base;
        int i = 2;
        while (resources.has(id)) {
            id = base + i++;
        }
        return id;
    }

    /**
     * Merges the matching {@code Globals.<section>} block into a resource's own {@code Properties},
     * with the resource's own values taking precedence (per the SAM Globals specification). Returns
     * {@code properties} unchanged when there is no matching globals block.
     *
     * <p>Nested objects (e.g. {@code Environment.Variables}, {@code Tags}) are merged key-wise, so a
     * resource only overrides the individual keys it sets and global entries are preserved — matching
     * SAM's map-merge behavior. Lists append global entries first, except
     * {@code Function.Architectures}, which the resource replaces; scalars are overridden.
     */
    private JsonNode mergeGlobals(JsonNode globals, String section, JsonNode properties) {
        JsonNode sectionGlobals = globals.path(section);
        if (!sectionGlobals.isObject()) {
            return properties;
        }
        if (!properties.isObject()) {
            return sectionGlobals.deepCopy();
        }
        ObjectNode merged = (ObjectNode) sectionGlobals.deepCopy();
        if ("Function".equals(section) && properties.has("Architectures")) {
            merged.remove("Architectures");
        }
        return deepMerge(merged, (ObjectNode) properties);
    }

    /**
     * Recursively merges {@code override} into {@code base}: when both sides hold an object for the
     * same key, plain objects are merged key-wise; lists are appended with base entries first;
     * intrinsic function objects and scalar values are replaced by the override value.
     * {@code base} is mutated and returned.
     */
    private ObjectNode deepMerge(ObjectNode base, ObjectNode override) {
        override.properties().iterator().forEachRemaining(entry -> {
            String key = entry.getKey();
            JsonNode overrideValue = entry.getValue();
            JsonNode baseValue = base.get(key);
            if (baseValue != null && baseValue.isObject() && overrideValue.isObject()
                    && !isIntrinsicObject(baseValue) && !isIntrinsicObject(overrideValue)) {
                base.set(key, deepMerge((ObjectNode) baseValue, (ObjectNode) overrideValue));
            } else if (baseValue instanceof ArrayNode baseArray && overrideValue.isArray()) {
                baseArray.addAll((ArrayNode) overrideValue.deepCopy());
            } else {
                base.set(key, overrideValue.deepCopy());
            }
        });
        return base;
    }

    private static boolean isIntrinsicObject(JsonNode value) {
        if (!value.isObject() || value.size() != 1) {
            return false;
        }
        String key = value.propertyNames().iterator().next();
        return key.equals("Ref") || key.startsWith("Fn::");
    }

    private String expandServerlessFunction(String logicalId, JsonNode properties, JsonNode source,
                                          ObjectNode template, ObjectNode resources,
                                          Map<String, String> parameterValues, String partition) {
        resources.remove(logicalId);
        ObjectNode passthrough = passthroughAttributes(source);

        boolean hasExplicitRole = !properties.path("Role").isMissingNode()
                && !properties.path("Role").isNull();
        String roleLogicalId = logicalId + "Role";
        JsonNode deadLetterQueue = properties.path("DeadLetterQueue");
        JsonNode deadLetterPolicy = deadLetterQueuePolicy(logicalId, deadLetterQueue);

        ObjectNode lambdaResource = createLambdaFunction(logicalId, roleLogicalId, properties, hasExplicitRole);
        if (deadLetterPolicy != null) {
            ((ObjectNode) lambdaResource.path("Properties")).putObject("DeadLetterConfig")
                    .set("TargetArn", deadLetterQueue.path("TargetArn").deepCopy());
        }
        resources.set(logicalId, lambdaResource);

        String aliasLogicalId = expandAutoPublishAlias(logicalId, properties,
                (ObjectNode) lambdaResource.path("Properties"), passthrough, template, parameterValues, resources);
        List<JsonNode> eventInvokePolicies = expandEventInvokeConfig(
                logicalId, properties, aliasLogicalId, passthrough, template, resources, parameterValues);

        if (!hasExplicitRole) {
            List<JsonNode> inlinePolicies = new ArrayList<>();
            if (deadLetterPolicy != null) {
                inlinePolicies.add(deadLetterPolicy);
            }
            inlinePolicies.addAll(eventInvokePolicies);
            List<JsonNode> managedPolicies = SamPolicies.managedPolicies(FUNCTION_ROLE, properties,
                    value -> resolveParameterRefs(value, template, parameterValues), partition);
            ObjectNode roleResource = createExecutionRole(managedPolicies, properties, inlinePolicies);
            roleResource.setAll(passthrough.deepCopy());
            resources.set(roleLogicalId, roleResource);
        }

        JsonNode events = properties.path("Events");
        if (events.isObject()) {
            EventTarget target = new EventTarget(logicalId, aliasLogicalId, hasExplicitRole ? null : roleLogicalId,
                    passthrough, template, parameterValues, resources, new HashSet<>());
            events.properties().stream().sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> expandFunctionEvent(target, entry.getKey(), entry.getValue()));
        }
        return aliasLogicalId;
    }

    /**
     * The inline policy SAM gives a function's execution role for its {@code DeadLetterQueue}, after checking the
     * property as SAM's {@code _validate_dlq} does; null when the function has none.
     */
    private JsonNode deadLetterQueuePolicy(String functionLogicalId, JsonNode deadLetterQueue) {
        if (!isTruthy(deadLetterQueue)) {
            return null;
        }
        if (!deadLetterQueue.isObject()) {
            throw invalidResource(functionLogicalId, "Type of property 'DeadLetterQueue' is invalid.");
        }
        JsonNode type = deadLetterQueue.path("Type");
        if (!isTruthy(type) || !isTruthy(deadLetterQueue.path("TargetArn"))) {
            throw invalidResource(functionLogicalId,
                    "'DeadLetterQueue' requires Type and TargetArn properties to be specified.");
        }
        if (!type.isString()) {
            throw invalidResource(functionLogicalId, "Property 'DeadLetterQueue.Type' should be a string.");
        }
        List<String> types = SamPolicies.deadLetterQueueTypes();
        if (!types.contains(JsonNodes.asText(type))) {
            throw invalidResource(functionLogicalId, "'DeadLetterQueue' requires Type of " + pythonRepr(types));
        }
        return SamPolicies.deadLetterQueuePolicy(JsonNodes.asText(type), deadLetterQueue.path("TargetArn"));
    }

    /**
     * Expands {@code AutoPublishAlias} into the {@code AWS::Lambda::Version} +
     * {@code AWS::Lambda::Alias} pair real SAM generates, so an alias-qualified invoke
     * ({@code <function>:production}) resolves instead of failing with "Alias not found".
     * Without this the property is silently dropped and the deploy still reports
     * CREATE_COMPLETE, so the failure only surfaces later, at invoke time.
     *
     * <p>The alias name is normally a literal, but SAM also allows an intrinsic (e.g.
     * {@code !Ref StageName}). The node is passed through to {@code Name} either way so the
     * template engine resolves it at provision time; only the generated logical id needs a
     * literal, and it drops the suffix when the value isn't textual.
     *
     * <p>The function reference and version attribute establish function → version → alias
     * dependencies, so the alias selects the immutable version published by this stack. The
     * version's logical id carries a hash of what a new version publishes (see
     * {@link #versionLogicalId}), so an update that changes the code names a new version resource,
     * which publishes, and the alias follows it; a given {@code AutoPublishCodeSha256} fixes the id
     * instead.
     */
    private String expandAutoPublishAlias(String functionLogicalId, JsonNode properties, ObjectNode functionProperties,
                                          ObjectNode passthrough, JsonNode template,
                                          Map<String, String> parameterValues, ObjectNode resources) {
        validateVersionProperties(functionLogicalId, properties);
        JsonNode aliasName = properties.path("AutoPublishAlias");
        if (aliasName.isMissingNode() || aliasName.isNull()
                || (aliasName.isString() && JsonNodes.asText(aliasName).isBlank())) {
            return null;
        }

        appendCodeSha256ToDescription(functionLogicalId, properties, functionProperties, template, parameterValues);
        String versionId = uniqueId(
                versionLogicalId(functionLogicalId, properties, functionProperties, template, parameterValues),
                resources);
        ObjectNode versionDef = objectMapper.createObjectNode();
        versionDef.put("Type", "AWS::Lambda::Version");
        ObjectNode versionProps = objectMapper.createObjectNode();
        versionProps.set("FunctionName", ref(functionLogicalId));
        copyRenamed(properties, "VersionDescription", versionProps, "Description");
        versionDef.set("Properties", versionProps);
        versionDef.setAll(passthrough.deepCopy());
        // The version a new hash replaces leaves the template on that update; like SAM, keep it
        // published unless the template says otherwise, so the update reports it DELETE_SKIPPED.
        if (!versionDef.has("DeletionPolicy")) {
            versionDef.set("DeletionPolicy", defaultVersionDeletionPolicy(properties));
        }
        resources.set(versionId, versionDef);

        // Alias names may legally contain '-' and '_', neither of which is valid in a
        // CloudFormation logical id, so the suffix goes through the same sanitize() every other
        // derived id in this file uses.
        String aliasSuffix = aliasName.isString() ? sanitize(JsonNodes.asText(aliasName)) : "";
        String aliasId = uniqueId(functionLogicalId + "Alias" + aliasSuffix, resources);
        ObjectNode aliasDef = objectMapper.createObjectNode();
        aliasDef.put("Type", "AWS::Lambda::Alias");
        ObjectNode aliasProps = objectMapper.createObjectNode();
        aliasProps.set("FunctionName", ref(functionLogicalId));
        aliasProps.set("Name", aliasName.deepCopy());
        aliasProps.set("FunctionVersion", getAtt(versionId, "Version"));
        copyIfPresent(properties, "ProvisionedConcurrencyConfig", aliasProps);
        aliasDef.set("Properties", aliasProps);
        aliasDef.setAll(passthrough.deepCopy());
        resources.set(aliasId, aliasDef);
        return aliasId;
    }

    /**
     * Appends a given {@code AutoPublishCodeSha256} to the function's {@code Description}, after a
     * space, as SAM does. Lambda publishes no version of a function that has not changed since its
     * last one, so without this a new value for the same code names a new version resource that
     * publishes nothing, and the alias stays where it was. Like SAM, it resolves the description's
     * template parameters first and joins any other intrinsic function with the value through
     * {@code Fn::Join}. SAM tests the property as written, not the value it resolves to, so a
     * {@code Ref} to an empty value appends an empty value.
     */
    private void appendCodeSha256ToDescription(String functionLogicalId, JsonNode properties,
                                               ObjectNode functionProperties, JsonNode template,
                                               Map<String, String> parameterValues) {
        if (!isTruthy(properties.path("AutoPublishCodeSha256"))) {
            return;
        }
        String codeSha256 = autoPublishCodeSha256(functionLogicalId, properties, template, parameterValues);
        JsonNode description = resolveParameterRefs(properties.path("Description"), template, parameterValues);
        if (!isTruthy(description)) {
            functionProperties.put("Description", codeSha256);
        } else if (description.isString()) {
            functionProperties.put("Description", JsonNodes.asText(description) + " " + codeSha256);
        } else {
            ObjectNode joined = objectMapper.createObjectNode();
            joined.set("Fn::Join", objectMapper.createArrayNode().add(" ")
                    .add(objectMapper.createArrayNode().add(description.deepCopy()).add(codeSha256)));
            functionProperties.set("Description", joined);
        }
    }

    /**
     * SAM's {@code DeletionPolicy} for the version when the function declares none: the function's
     * {@code VersionDeletionPolicy}, else {@code Delete} for a function on a capacity provider and
     * {@code Retain} for any other.
     */
    private JsonNode defaultVersionDeletionPolicy(JsonNode properties) {
        JsonNode versionDeletionPolicy = properties.path("VersionDeletionPolicy");
        if (isPropertyPresent(versionDeletionPolicy)) {
            return versionDeletionPolicy.deepCopy();
        }
        return StringNode.valueOf(isPropertyPresent(properties.path("CapacityProviderConfig")) ? "Delete" : "Retain");
    }

    /**
     * The checks SAM makes on every function's version properties before it transforms them: the
     * type each must have, and that {@code VersionDeletionPolicy} comes with an
     * {@code AutoPublishAlias}. Like SAM, it takes any one-key object for an intrinsic function where
     * the property allows one.
     */
    private void validateVersionProperties(String functionLogicalId, JsonNode properties) {
        JsonNode codeSha256 = properties.path("AutoPublishCodeSha256");
        if (isPropertyPresent(codeSha256) && !codeSha256.isString() && !isOneKeyObject(codeSha256)) {
            throw invalidResource(functionLogicalId, "Type of property 'AutoPublishCodeSha256' is invalid.");
        }
        JsonNode allProperties = properties.path("AutoPublishAliasAllProperties");
        if (isPropertyPresent(allProperties) && !allProperties.isBoolean()) {
            throw invalidResource(functionLogicalId, "Type of property 'AutoPublishAliasAllProperties' is invalid.");
        }
        JsonNode versionDeletionPolicy = properties.path("VersionDeletionPolicy");
        if (!isPropertyPresent(versionDeletionPolicy)) {
            return;
        }
        boolean allowed = versionDeletionPolicy.isString()
                && List.of("Delete", "Retain").contains(JsonNodes.asText(versionDeletionPolicy));
        if (!allowed && !isOneKeyObject(versionDeletionPolicy)) {
            throw invalidResource(functionLogicalId,
                    "Property 'VersionDeletionPolicy' should be a one of the strings: 'Delete' or 'Retain'.");
        }
        if (!isPropertyPresent(properties.path("AutoPublishAlias"))) {
            throw invalidResource(functionLogicalId, "'VersionDeletionPolicy' requires 'AutoPublishAlias'.");
        }
    }

    private static boolean isOneKeyObject(JsonNode node) {
        return node.isObject() && node.size() == 1;
    }

    /**
     * The logical id of the version the alias points at: {@code <Function>Version} and the first ten
     * hex digits of the SHA-1 of the function's {@code Code}, with references to template parameters
     * resolved, merged with its {@code Environment}, its {@code MemorySize} and a {@code SnapStart}
     * that applies, as sorted compact JSON with characters outside printable ASCII as lowercase hex
     * escapes, apart from JSON's short escapes such as a newline's; that is the id SAM gives. Under
     * {@code AutoPublishAliasAllProperties} the hash covers all the properties this transform gives
     * the function, the code's parameter references still resolved, plus its {@code SnapStart},
     * which makes the id floci's own. A string
     * {@code AutoPublishCodeSha256} names the version itself, by its first ten characters. A change
     * to the hashed input is a new logical id, so a new version resource, which publishes when the
     * function's code or configuration changed since its last version. Unchanged, the id and the
     * version it published stay, since the version provisioner never republishes under the same id.
     */
    private String versionLogicalId(String functionLogicalId, JsonNode samProperties, JsonNode functionProperties,
                                    JsonNode template, Map<String, String> parameterValues) {
        String codeSha256 = autoPublishCodeSha256(functionLogicalId, samProperties, template, parameterValues);
        if (codeSha256 != null && !codeSha256.isEmpty()) {
            String given = codeSha256.substring(0, Math.min(10, codeSha256.length()));
            if (!ALPHANUMERIC.matcher(given).matches()) {
                throw invalidResource(functionLogicalId + "Version" + given, "Logical ids must be alphanumeric.");
            }
            return functionLogicalId + "Version" + given;
        }
        // SAM resolves the code in place, so the all-properties hash sees it resolved as well.
        JsonNode code = resolveParameterRefs(functionProperties.path("Code"), template, parameterValues);
        ObjectNode hashed = objectMapper.createObjectNode();
        JsonNode snapStart = samProperties.path("SnapStart");
        if (JsonNodes.asBoolean(samProperties.path("AutoPublishAliasAllProperties"), false)) {
            hashed.setAll((ObjectNode) functionProperties.deepCopy());
            if (code.isObject()) {
                hashed.set("Code", code);
            }
            if (isPropertyPresent(snapStart)) {
                hashed.set("SnapStart", snapStart.deepCopy());
            }
        } else {
            if (code.isObject()) {
                hashed.setAll((ObjectNode) code);
            }
            JsonNode environment = functionProperties.path("Environment");
            if (environment.isObject()) {
                hashed.setAll((ObjectNode) environment.deepCopy());
            }
            if (functionProperties.has("MemorySize")) {
                hashed.set("MemorySize", functionProperties.get("MemorySize").deepCopy());
            }
            // SAM hashes a SnapStart that applies, so the id matches the one SAM gives. A missing
            // ApplyOn means None; a null one does not.
            JsonNode applyOn = snapStart.path("ApplyOn");
            if (snapStart.isObject() && !applyOn.isMissingNode() && !"None".equals(JsonNodes.asText(applyOn, null))) {
                hashed.set("SnapStart", snapStart.deepCopy());
            }
        }
        return functionLogicalId + "Version" + samHashSuffix(hashed, functionLogicalId);
    }

    /**
     * The function's {@code AutoPublishCodeSha256} with template parameters resolved, or null when it
     * declares none. As in SAM, an intrinsic function that does not resolve to a string is refused.
     */
    private String autoPublishCodeSha256(String functionLogicalId, JsonNode samProperties, JsonNode template,
                                         Map<String, String> parameterValues) {
        JsonNode given = samProperties.path("AutoPublishCodeSha256");
        if (!isPropertyPresent(given)) {
            return null;
        }
        JsonNode resolved = resolveParameterRefs(given, template, parameterValues);
        if (!resolved.isString()) {
            throw invalidResource(functionLogicalId, "AutoPublishCodeSha256 must be a string");
        }
        return JsonNodes.asText(resolved);
    }

    /**
     * {@code node} with each reference to a template parameter replaced by the stack's value for it,
     * or else its {@code Default}, as SAM resolves the code before hashing it: a {@code Ref}, and a
     * {@code ${Name}} in the string of an {@code Fn::Sub}. Any other reference is left as written.
     */
    private JsonNode resolveParameterRefs(JsonNode node, JsonNode template, Map<String, String> parameterValues) {
        if (node.isObject() && node.size() == 1 && node.path("Ref").isString()) {
            String value = parameterValue(JsonNodes.asText(node.path("Ref")), template, parameterValues);
            return value == null ? node : StringNode.valueOf(value);
        }
        if (node.isObject() && node.size() == 1 && node.has("Fn::Sub")) {
            JsonNode sub = node.get("Fn::Sub");
            ObjectNode resolved = objectMapper.createObjectNode();
            if (sub.isString()) {
                resolved.put("Fn::Sub", substituteParameters(JsonNodes.asText(sub), template, parameterValues, Set.of()));
            } else if (sub.isArray() && !sub.isEmpty() && sub.get(0).isString()) {
                Set<String> localVariables = new LinkedHashSet<>();
                if (sub.size() > 1 && sub.get(1).isObject()) {
                    sub.get(1).propertyNames().iterator().forEachRemaining(localVariables::add);
                }
                ArrayNode arguments = (ArrayNode) resolveParameterRefs(sub, template, parameterValues);
                arguments.set(0, StringNode.valueOf(substituteParameters(JsonNodes.asText(sub.get(0)), template,
                        parameterValues, localVariables)));
                resolved.set("Fn::Sub", arguments);
            } else {
                resolved.set("Fn::Sub", resolveParameterRefs(sub, template, parameterValues));
            }
            return resolved;
        }
        if (node.isObject()) {
            ObjectNode resolved = objectMapper.createObjectNode();
            node.properties().forEach(entry ->
                    resolved.set(entry.getKey(), resolveParameterRefs(entry.getValue(), template, parameterValues)));
            return resolved;
        }
        if (node.isArray()) {
            ArrayNode resolved = objectMapper.createArrayNode();
            node.forEach(element -> resolved.add(resolveParameterRefs(element, template, parameterValues)));
            return resolved;
        }
        return node;
    }

    /**
     * {@code text} with each {@code ${Name}} naming a template parameter replaced by its value. Names that
     * the same {@code Fn::Sub} localizes in its variable map are left for the template engine to resolve.
     */
    private static String substituteParameters(String text, JsonNode template, Map<String, String> parameterValues,
                                               Set<String> localVariables) {
        Matcher matcher = SUB_REFERENCE.matcher(text);
        StringBuilder substituted = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            String value = localVariables.contains(name) ? null : parameterValue(name, template, parameterValues);
            matcher.appendReplacement(substituted, Matcher.quoteReplacement(value == null ? matcher.group() : value));
        }
        matcher.appendTail(substituted);
        return substituted.toString();
    }

    /** The stack's value for a template parameter, else its {@code Default}, or null for any other name. */
    private static String parameterValue(String name, JsonNode template, Map<String, String> parameterValues) {
        if (parameterValues.containsKey(name)) {
            return parameterValues.get(name);
        }
        JsonNode defaultValue = template.path("Parameters").path(name).path("Default");
        return defaultValue.isValueNode() ? JsonNodes.asText(defaultValue) : null;
    }

    private static final List<String> EVENT_INVOKE_DESTINATION_TYPES =
            List.of("SQS", "SNS", "EventBridge", "Lambda", "S3Bucket");
    private static final List<String> WEB_AUTO_DEPLOYMENT_MODES = List.of("LatestRevision", "Disabled");

    /** The methods of SAM's translator that make a function's and a web function's execution role. */
    private static final String FUNCTION_ROLE = "SamFunction._construct_role";
    private static final String WEB_FUNCTION_ROLE = "SamWebFunction._construct_role";

    /** The resource attributes SAM copies from a function onto every resource it generates for it. */
    private static final List<String> PASSTHROUGH_ATTRIBUTES = List.of("Condition", "DeletionPolicy", "UpdateReplacePolicy");

    private ObjectNode passthroughAttributes(JsonNode source) {
        ObjectNode attributes = objectMapper.createObjectNode();
        for (String attribute : PASSTHROUGH_ATTRIBUTES) {
            if (isPropertyPresent(source.path(attribute))) {
                attributes.set(attribute, source.path(attribute).deepCopy());
            }
        }
        return attributes;
    }

    /** What expanding one function's EventInvokeConfig shares between its destinations. */
    private record EventInvokeContext(String functionLogicalId, String configLogicalId, ObjectNode passthrough,
                                      ObjectNode template, ObjectNode resources, List<JsonNode> policies,
                                      Map<String, String> parameterValues) {

        String functionCondition() {
            return JsonNodes.asText(passthrough.path("Condition"), null);
        }
    }

    /**
     * Expands {@code EventInvokeConfig} as SAM's translator does: an
     * {@code AWS::Lambda::EventInvokeConfig} named {@code <Function>EventInvokeConfig}, on
     * {@code $LATEST} or, with {@code AutoPublishAlias}, on that alias. Each destination's SAM-only
     * {@code Type} is dropped from the configuration and becomes the inline role policy letting
     * the function deliver there. An SQS or SNS destination given only its {@code Type} gets the
     * queue or topic SAM creates for it. Returns those policies, for the generated execution role.
     *
     * <p>A {@code Destination} that is an {@code Fn::If} with {@code AWS::NoValue} in one branch
     * creates the queue or topic only under that branch's condition, using the condition names
     * SAM generates, so the expanded template matches {@code sam deploy}'s.
     */
    private List<JsonNode> expandEventInvokeConfig(String functionLogicalId, JsonNode properties,
                                                     String aliasLogicalId, ObjectNode passthrough,
                                                     ObjectNode template, ObjectNode resources,
                                                     Map<String, String> parameterValues) {
        JsonNode config = properties.path("EventInvokeConfig");
        if (isPropertyPresent(config) && !config.isObject()) {
            throw invalidResource(functionLogicalId, "Property 'EventInvokeConfig' should be a map.");
        }
        if (!config.isObject() || config.isEmpty()) {
            return List.of();
        }
        EventInvokeContext context = new EventInvokeContext(functionLogicalId,
                functionLogicalId + "EventInvokeConfig", passthrough, template, resources, new ArrayList<>(),
                parameterValues);
        requireUnused(context.resources(), context.functionLogicalId(), context.configLogicalId(), "AWS::Lambda::EventInvokeConfig");
        ObjectNode destinations = objectMapper.createObjectNode();

        JsonNode destinationConfig = config.path("DestinationConfig");
        if (isTruthy(destinationConfig)) {
            if (!destinationConfig.isObject()) {
                throw invalidResource(functionLogicalId,
                        "Property 'EventInvokeConfig.DestinationConfig' should be a map.");
            }
            for (String event : List.of("OnSuccess", "OnFailure")) {
                JsonNode destination = destinationConfig.path(event);
                if (!isPropertyPresent(destination)) {
                    continue;
                }
                if (!destination.isObject()) {
                    throw invalidResource(functionLogicalId,
                            "Property 'EventInvokeConfig.DestinationConfig." + event + "' should be a map.");
                }
                ObjectNode target = objectMapper.createObjectNode();
                target.set("Destination", expandDestination(context, context.configLogicalId() + event, destination));
                destinations.set(event, target);
            }
        }

        ObjectNode configProps = objectMapper.createObjectNode();
        configProps.set("FunctionName", ref(functionLogicalId));
        if (aliasLogicalId != null) {
            configProps.set("Qualifier", properties.path("AutoPublishAlias").deepCopy());
        } else {
            configProps.put("Qualifier", "$LATEST");
        }
        configProps.set("DestinationConfig", destinations);
        copyIfPresent(config, "MaximumEventAgeInSeconds", configProps);
        copyIfPresent(config, "MaximumRetryAttempts", configProps);

        ObjectNode configDef = objectMapper.createObjectNode();
        configDef.put("Type", "AWS::Lambda::EventInvokeConfig");
        configDef.set("Properties", configProps);
        if (aliasLogicalId != null) {
            configDef.set("DependsOn", objectMapper.createArrayNode().add(aliasLogicalId));
        }
        configDef.setAll(passthrough.deepCopy());
        resources.set(context.configLogicalId(), configDef);
        return context.policies();
    }

    /** The queue or topic SAM creates for an SQS or SNS destination given only its Type. */
    private record CreatedDestination(String suffix, String resourceType, boolean arnIsRef) {

        static CreatedDestination forType(String type) {
            return switch (type) {
                case "SQS" -> new CreatedDestination("Queue", "AWS::SQS::Queue", false);
                case "SNS" -> new CreatedDestination("Topic", "AWS::SNS::Topic", true);
                default -> null;
            };
        }
    }

    /**
     * One destination's ARN for the configuration, creating the queue or topic SAM creates when
     * none is given, and adding the policy that lets the function deliver to it.
     */
    private JsonNode expandDestination(EventInvokeContext context, String destinationLogicalId, JsonNode destination) {
        String type = destinationType(destination.path("Type"), context.template(), context.parameterValues());
        if (type == null) {
            throw invalidResource(context.functionLogicalId(), "'Type: " + pythonRepr(destination.path("Type"))
                    + "' must be one of " + pythonRepr(EVENT_INVOKE_DESTINATION_TYPES));
        }
        JsonNode given = destination.path("Destination");
        boolean hasDestination = isPropertyPresent(given);

        String propertyCondition = null;
        JsonNode otherBranch = null;
        if (hasDestination && given.isObject() && given.size() == 1 && given.path("Fn::If").isArray()
                && given.path("Fn::If").size() == 3 && given.path("Fn::If").get(0).isString()) {
            JsonNode branches = given.path("Fn::If");
            boolean trueIsNoValue = isNoValue(branches.get(1));
            boolean falseIsNoValue = isNoValue(branches.get(2));
            if (trueIsNoValue && !falseIsNoValue) {
                propertyCondition = JsonNodes.asText(branches.get(0));
                otherBranch = branches.get(2);
            } else if (falseIsNoValue && !trueIsNoValue) {
                propertyCondition = generatedConditionName("NOT" + JsonNodes.asText(branches.get(0)), context.configLogicalId());
                ObjectNode not = objectMapper.createObjectNode();
                not.set("Fn::Not", objectMapper.createArrayNode().add(conditionRef(JsonNodes.asText(branches.get(0)))));
                conditions(context.template()).set(propertyCondition, not);
                otherBranch = branches.get(1);
            }
        }

        JsonNode resolved = given.deepCopy();
        if (!hasDestination || propertyCondition != null) {
            CreatedDestination created = CreatedDestination.forType(type);
            if (created == null) {
                throw invalidResource(context.functionLogicalId(), "Destination is required if Type is not "
                        + pythonRepr(List.of("SQS", "SNS")));
            }
            String createdLogicalId = destinationLogicalId + created.suffix();
            requireUnused(context.resources(), context.functionLogicalId(), createdLogicalId, created.resourceType());
            ObjectNode createdDef = objectMapper.createObjectNode();
            createdDef.put("Type", created.resourceType());
            createdDef.set("Properties", objectMapper.createObjectNode());
            createdDef.setAll(context.passthrough().deepCopy());
            String createdCondition = andConditions(context, propertyCondition);
            if (createdCondition != null) {
                createdDef.put("Condition", createdCondition);
            }
            context.resources().set(createdLogicalId, createdDef);
            JsonNode createdArn = created.arnIsRef() ? ref(createdLogicalId) : getAtt(createdLogicalId, "Arn");
            if (propertyCondition != null) {
                ObjectNode conditional = objectMapper.createObjectNode();
                conditional.set("Fn::If", objectMapper.createArrayNode()
                        .add(propertyCondition).add(createdArn).add(otherBranch.deepCopy()));
                resolved = conditional;
            } else {
                resolved = createdArn;
            }
        }
        context.policies().add(SamPolicies.destinationPolicy(type, destinationLogicalId, resolved));
        return resolved;
    }

    /**
     * The destination type, one of {@link #EVENT_INVOKE_DESTINATION_TYPES} exactly as SAM spells
     * them, or null. SAM resolves a {@code Ref} to a template parameter before checking it: to the
     * value the stack was given, or else to the parameter's {@code Default}.
     */
    private static String destinationType(JsonNode type, JsonNode template, Map<String, String> parameterValues) {
        String value = type.isString() ? JsonNodes.asText(type) : null;
        if (type.isObject() && type.size() == 1 && type.path("Ref").isString()) {
            value = parameterValue(JsonNodes.asText(type.path("Ref")), template, parameterValues);
        }
        return value != null && EVENT_INVOKE_DESTINATION_TYPES.contains(value) ? value : null;
    }

    /** SAM refuses to replace a resource the template already declares with one it generates. */
    private static void requireUnused(ObjectNode resources, String functionId, String logicalId, String resourceType) {
        if (resources.has(logicalId)) {
            throw new AwsException("ValidationError", "Transforming resource with id [" + functionId
                    + "] attempts to create a new resource with id [" + logicalId + "] and type \"" + resourceType
                    + "\". A resource with that id already exists within this template. Please use a different id"
                    + " for that resource.", 400);
        }
    }

    /**
     * The condition a created destination carries: the function's, the destination's, or a new
     * one requiring both, named and built as SAM's translator builds it. SAM nests each operand
     * as {@code {"Condition": {"Condition": name}}}, which CloudFormation rejects ("every Condition
     * object must have a single String value."); the shape is kept so floci rejects the stack as
     * AWS does.
     */
    private String andConditions(EventInvokeContext context, String propertyCondition) {
        String functionCondition = context.functionCondition();
        if (functionCondition == null) {
            return propertyCondition;
        }
        if (propertyCondition == null) {
            return functionCondition;
        }
        String name = generatedConditionName(functionCondition + "AND" + propertyCondition, context.functionLogicalId());
        ObjectNode and = objectMapper.createObjectNode();
        and.set("Fn::And", objectMapper.createArrayNode()
                .add(objectMapper.createObjectNode().set("Condition", conditionRef(functionCondition)))
                .add(objectMapper.createObjectNode().set("Condition", conditionRef(propertyCondition))));
        conditions(context.template()).set(name, and);
        return name;
    }

    /**
     * The first ten hex digits of the SHA-1 of SAM's canonical form of {@code hashInput}: properties
     * sorted, non-ASCII escaped, and DEL escaped as well, because ESCAPE_NON_ASCII leaves DEL as it is
     * while SAM's hash input escapes it. A generated logical id is its subject plus this suffix, so a
     * layer version and a function version hash their input exactly alike.
     */
    private String samHashSuffix(JsonNode hashInput, String subject) {
        String serialized;
        try {
            serialized = objectMapper.writer()
                    .with(JsonNodeFeature.WRITE_PROPERTIES_SORTED)
                    .with(JsonWriteFeature.ESCAPE_NON_ASCII)
                    .without(JsonWriteFeature.WRITE_HEX_UPPER_CASE)
                    .writeValueAsString(hashInput)
                    .replace("\u007f", "\\u007f");
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot serialize the hash input of " + subject, e);
        }
        return Digests.sha1Hex(serialized).substring(0, 10);
    }

    /**
     * SAM's generated condition name: the name plus the first ten hex digits of the SHA-1 of
     * {@code hashInput}, cut to CloudFormation's 255-character limit. SHA-1 is SAM's choice and is
     * kept so the names match; nothing here relies on it being collision-resistant.
     */
    private static String generatedConditionName(String name, String hashInput) {
        String conditionName = name + Digests.sha1Hex(hashInput).substring(0, 10);
        return conditionName.length() > 255 ? conditionName.substring(0, 255) : conditionName;
    }

    private ObjectNode conditionRef(String conditionName) {
        return objectMapper.createObjectNode().put("Condition", conditionName);
    }

    private static ObjectNode conditions(ObjectNode template) {
        JsonNode existing = template.path("Conditions");
        return existing.isObject() ? (ObjectNode) existing : template.putObject("Conditions");
    }

    private static boolean isNoValue(JsonNode node) {
        return node.isObject() && node.size() == 1 && "AWS::NoValue".equals(JsonNodes.asText(node.path("Ref")));
    }

    /** Python truthiness, which SAM applies to an optional property before reading it. */
    static boolean isTruthy(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return false;
        }
        if (node.isContainer()) {
            return !node.isEmpty();
        }
        if (node.isString()) {
            return !JsonNodes.asText(node).isEmpty();
        }
        if (node.isBoolean()) {
            return JsonNodes.asBoolean(node, false);
        }
        return node.isNumber() ? JsonNodes.asDouble(node, 0.0) != 0 : true;
    }

    /**
     * How Python's {@code format} prints a value, which is how SAM's messages show one: a top-level
     * string bare, strings inside a dict or list quoted with {@code '}, a missing value as
     * {@code None}.
     */
    private static String pythonRepr(JsonNode value) {
        return value.isString() ? JsonNodes.asText(value) : pythonNested(value);
    }

    private static String pythonRepr(List<String> values) {
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            out.append(i == 0 ? "" : ", ").append('\'').append(values.get(i)).append('\'');
        }
        return out.append(']').toString();
    }

    private static String pythonNested(JsonNode value) {
        if (value.isMissingNode() || value.isNull()) {
            return "None";
        }
        if (value.isString()) {
            return "'" + JsonNodes.asText(value) + "'";
        }
        if (value.isBoolean()) {
            return JsonNodes.asBoolean(value, false) ? "True" : "False";
        }
        if (value.isArray()) {
            List<String> items = new ArrayList<>();
            value.forEach(item -> items.add(pythonNested(item)));
            return "[" + String.join(", ", items) + "]";
        }
        if (value.isObject()) {
            List<String> entries = new ArrayList<>();
            value.properties().forEach(entry -> entries.add("'" + entry.getKey() + "': " + pythonNested(entry.getValue())));
            return "{" + String.join(", ", entries) + "}";
        }
        return JsonNodes.asText(value);
    }

    private static AwsException invalidResource(String logicalId, String reason) {
        return new AwsException("ValidationError", "Resource with id [" + logicalId + "] is invalid. " + reason, 400);
    }

    private void expandWebFunction(String id, JsonNode source, JsonNode properties, ObjectNode resources,
                                   JsonNode template, Map<String, String> parameterValues, String partition) {
        JsonNode resolved = resolveParameterRefs(properties, template, parameterValues);
        validateWebRouting(id, properties, resolved);
        String revisionId = id + "Revision";
        String endpointId = id + "Endpoint";
        String roleId = id + "Role";
        requireUnused(resources, id, revisionId, "AWS::Lambda::WebFunctionRevision");
        requireUnused(resources, id, endpointId, "AWS::Lambda::WebFunctionEndpoint");
        JsonNode roleArn = properties.get("ExecutionRoleArn");
        if (roleArn == null || roleArn.isNull()) {
            requireUnused(resources, id, roleId, "AWS::IAM::Role");
            ObjectNode role = createExecutionRole(SamPolicies.managedPolicies(WEB_FUNCTION_ROLE,
                    objectMapper.createObjectNode(), value -> value, partition), objectMapper.createObjectNode(),
                    List.of());
            role.setAll(passthroughAttributes(source));
            resources.set(roleId, role);
            roleArn = getAtt(roleId, "Arn");
        }

        ObjectNode function = resources.putObject(id).put("Type", "AWS::Lambda::WebFunction");
        copyResourceLevelAttributes(source, function);
        ObjectNode functionProps = function.putObject("Properties");
        functionProps.set("FunctionName", properties.hasNonNull("FunctionName")
                ? properties.get("FunctionName") : webFunctionName(id));
        copyIfPresent(properties, "Tags", functionProps);

        ObjectNode revision = passthroughAttributes(source).put("Type", "AWS::Lambda::WebFunctionRevision");
        if (!revision.has("UpdateReplacePolicy")) {
            revision.put("UpdateReplacePolicy", "Retain");
        }
        revision.putArray("DependsOn").add(id);
        resources.set(revisionId, revision);
        ObjectNode revisionProps = revision.putObject("Properties");
        revisionProps.set("FunctionName", ref(id));
        copyRenamed(properties, "RevisionDescription", revisionProps, "Description");
        copyIfPresent(properties, "KmsKeyArn", revisionProps);
        configureWebRevision(id, properties, revisionProps, roleArn);

        ObjectNode endpoint = passthroughAttributes(source).put("Type", "AWS::Lambda::WebFunctionEndpoint");
        endpoint.putArray("DependsOn").add(id).add(revisionId);
        resources.set(endpointId, endpoint);
        ObjectNode endpointProps = endpoint.putObject("Properties");
        endpointProps.set("FunctionName", ref(id));
        endpointProps.put("EndpointName", "prod");
        endpointProps.put("EndpointType", "HomeRegion");
        for (String key : List.of("EndpointName", "EndpointType", "AuthType", "ScalingConfig", "ThrottleConfig")) {
            copyIfPresent(properties, key, endpointProps);
        }
        copyRenamed(properties, "EndpointDescription", endpointProps, "Description");
        copyRenamed(properties, "ReplicaRegions", endpointProps, "Regions");
        ArrayNode weights = endpointProps.putArray("RevisionWeights");
        if (isTruthy(properties.path("RevisionWeights"))) {
            properties.path("RevisionWeights").properties().forEach(entry ->
                    weights.addObject().put("RevisionId", entry.getKey()).set("Weight", entry.getValue()));
        } else {
            weights.addObject().put("Weight", 100).set("RevisionId", getAtt(revisionId, "RevisionId"));
        }
    }

    /** AutoDeploymentMode never reaches CloudFormation, so the transform is the only place that can refuse a bad value. */
    private static void validateWebRouting(String id, JsonNode properties, JsonNode resolved) {
        JsonNode givenMode = resolved.path("AutoDeploymentMode");
        String mode = isTruthy(givenMode) ? pythonRepr(givenMode) : "LatestRevision";
        String allowedModes = pythonRepr(WEB_AUTO_DEPLOYMENT_MODES);
        if (isIntrinsicObject(givenMode)) {
            throw invalidResource(id, "'AutoDeploymentMode' must resolve to one of " + allowedModes + " at transform time; "
                    + "unresolved intrinsic functions are not supported because it is not passed through to CloudFormation.");
        }
        if (!WEB_AUTO_DEPLOYMENT_MODES.contains(mode)) {
            throw invalidResource(id, "'AutoDeploymentMode' must be one of " + allowedModes + ", got '" + mode + "'.");
        }
        JsonNode weights = properties.path("RevisionWeights");
        String endpointType = JsonNodes.asText(resolved.path("EndpointType"), "HomeRegion");
        boolean regional = "MultiRegion".equals(endpointType) || "PerRegion".equals(endpointType);
        boolean latestRevision = "LatestRevision".equals(mode);
        if (latestRevision && isTruthy(weights)) {
            throw invalidResource(id, "'RevisionWeights' cannot be specified when 'AutoDeploymentMode' is 'LatestRevision'.");
        }
        if (latestRevision && regional) {
            throw invalidResource(id, "'AutoDeploymentMode' must be 'Disabled' when 'EndpointType' is '" + endpointType + "'.");
        }
        if (!latestRevision && !regional && !isTruthy(weights)) {
            throw invalidResource(id, "'RevisionWeights' must be specified when 'AutoDeploymentMode' is 'Disabled'. Set "
                    + "'AutoDeploymentMode' to 'LatestRevision' to route all traffic to the latest revision.");
        }
        if (isIntrinsicObject(weights)) {
            throw invalidResource(id, "'RevisionWeights' does not support top-level intrinsic functions; provide a map of "
                    + "revision IDs to weights (e.g., {\"rev-id\": 100}). Intrinsic functions may be used for individual "
                    + "weight values.");
        }
    }

    private void configureWebRevision(String id, JsonNode properties, ObjectNode revisionProps, JsonNode roleArn) {
        ObjectNode build = revisionProps.putObject("BuildConfig");
        JsonNode uri = properties.path("CodeUri");
        if (properties.hasNonNull("InlineCode")) {
            throw invalidResource(id, isPropertyPresent(uri) ? "Only one of 'InlineCode' or 'CodeUri' can be set."
                    : "'InlineCode' is not yet supported for 'AWS::Serverless::WebFunction'. Please use 'CodeUri' instead.");
        }
        ObjectNode code = samUriToS3Location(uri);
        if (code == null) {
            if (!isPropertyPresent(uri)) {
                throw invalidResource(id, "Either 'InlineCode' or 'CodeUri' must be set.");
            }
            throw invalidResource(id, uri.isString()
                    ? "'CodeUri' is not a valid S3 Uri of the form 's3://bucket/key' with optional versionId query parameter."
                    : "'CodeUri' requires Bucket and Key properties to be specified.");
        }
        if (code.has("Version")) {
            code.set("VersionId", code.remove("Version"));
        }
        build.putObject("CodeConfig").set("S3Object", code);
        copyIfPresent(properties, "Runtime", build.putObject("RuntimeConfig"));
        ObjectNode service = revisionProps.putObject("ServiceConfig");
        service.set("ExecutionRoleArn", roleArn);
        service.put("TimeoutSeconds", 30);
        copyRenamed(properties, "Timeout", service, "TimeoutSeconds");
        copyIfPresent(properties, "MaxConcurrencyPerEnvironment", service);
        copyIfPresent(properties, "EgressNetworkConnectorArn", service);
        if (properties.hasNonNull("LoggingConfig")) {
            copyIfPresent(properties, "LoggingConfig", service.putObject("TelemetryConfig"));
        }
        if (isIntrinsicObject(properties.path("EnvironmentVariables"))) {
            if (isTruthy(properties.path("EntryPoint"))) {
                throw invalidResource(id, "'EntryPoint' cannot be used when 'EnvironmentVariables' is an intrinsic function.");
            }
            copyIfPresent(properties, "EnvironmentVariables", service);
        } else if (properties.hasNonNull("EnvironmentVariables") || properties.hasNonNull("EntryPoint")) {
            ObjectNode env = service.putObject("EnvironmentVariables");
            properties.path("EnvironmentVariables").properties().forEach(entry -> {
                JsonNode value = entry.getValue();
                env.set(entry.getKey(), value.isNumber() || value.isBoolean() ? StringNode.valueOf(JsonNodes.asText(value)) : value);
            });
            // aws-sam-translator 1.118.0 writes the Node.js variable for every runtime.
            copyRenamed(properties, "EntryPoint", env, "AWS_LAMBDA_NODEJS_ENTRYPOINT");
        }
    }

    private JsonNode webFunctionName(String id) {
        // SAM reserves nine characters for the separator and the first segment of the stack UUID.
        JsonNode stackUuid = objectMapper.valueToTree(Map.of("Fn::Select", List.of(2,
                Map.of("Fn::Split", List.of("/", ref("AWS::StackId"))))));
        JsonNode suffix = objectMapper.valueToTree(Map.of("Fn::Select", List.of(0,
                Map.of("Fn::Split", List.of("-", stackUuid)))));
        String prefix = id.substring(0, Math.min(55, id.length()));
        return objectMapper.valueToTree(Map.of("Fn::Join", List.of("-", List.of(prefix, suffix))));
    }

    /**
     * The execution role SAM creates: its trust policy, the AWS managed policies SAM's translator attaches to it
     * ({@code samPolicies}, read from its source), the managed policies the resource's {@code Policies} name, and
     * {@code inlinePolicies}.
     */
    private ObjectNode createExecutionRole(List<JsonNode> samPolicies, JsonNode properties,
                                           List<JsonNode> inlinePolicies) {
        ObjectNode roleDef = objectMapper.createObjectNode();
        roleDef.put("Type", "AWS::IAM::Role");

        ObjectNode roleProps = objectMapper.createObjectNode();

        roleProps.set("AssumeRolePolicyDocument", SamPolicies.functionTrustPolicy());

        ArrayNode managedPolicies = objectMapper.createArrayNode().addAll(samPolicies);

        JsonNode userPolicies = properties.path("Policies");
        if (userPolicies.isArray()) {
            for (JsonNode policy : userPolicies) {
                if (policy.isString()) {
                    managedPolicies.add(JsonNodes.asText(policy));
                }
            }
        } else if (userPolicies.isString()) {
            managedPolicies.add(JsonNodes.asText(userPolicies));
        }
        roleProps.set("ManagedPolicyArns", managedPolicies);
        if (!inlinePolicies.isEmpty()) {
            roleProps.set("Policies", objectMapper.createArrayNode().addAll(inlinePolicies));
        }

        roleDef.set("Properties", roleProps);
        return roleDef;
    }

    private ObjectNode createLambdaFunction(String logicalId, String roleLogicalId,
                                            JsonNode properties, boolean hasExplicitRole) {
        ObjectNode lambdaDef = objectMapper.createObjectNode();
        lambdaDef.put("Type", "AWS::Lambda::Function");

        ObjectNode lambdaProps = objectMapper.createObjectNode();

        copyIfPresent(properties, "FunctionName", lambdaProps);
        copyIfPresent(properties, "PackageType", lambdaProps);
        copyIfPresent(properties, "Handler", lambdaProps);
        copyIfPresent(properties, "Runtime", lambdaProps);
        copyIfPresent(properties, "Description", lambdaProps);
        copyIfPresent(properties, "ImageConfig", lambdaProps);

        lambdaProps.set("Code", buildLambdaCode(properties));

        if (hasExplicitRole) {
            lambdaProps.set("Role", properties.get("Role").deepCopy());
        } else {
            ObjectNode roleRef = objectMapper.createObjectNode();
            ArrayNode getAtt = objectMapper.createArrayNode();
            getAtt.add(roleLogicalId);
            getAtt.add("Arn");
            roleRef.set("Fn::GetAtt", getAtt);
            lambdaProps.set("Role", roleRef);
        }

        copyIfPresent(properties, "Timeout", lambdaProps);
        copyIfPresent(properties, "MemorySize", lambdaProps);
        copyIfPresent(properties, "Environment", lambdaProps);
        copyIfPresent(properties, "Layers", lambdaProps);
        copyIfPresent(properties, "Tags", lambdaProps);
        copyIfPresent(properties, "Architectures", lambdaProps);
        copyIfPresent(properties, "ReservedConcurrentExecutions", lambdaProps);
        copyIfPresent(properties, "EphemeralStorage", lambdaProps);
        copyIfPresent(properties, "VpcConfig", lambdaProps);
        copyIfPresent(properties, "FileSystemConfigs", lambdaProps);
        copyIfPresent(properties, "LoggingConfig", lambdaProps);
        copyIfPresent(properties, "DurableConfig", lambdaProps);

        JsonNode tracing = properties.path("Tracing");
        if (!tracing.isMissingNode()) {
            ObjectNode tracingConfig = objectMapper.createObjectNode();
            tracingConfig.set("Mode", tracing.deepCopy());
            lambdaProps.set("TracingConfig", tracingConfig);
        }

        lambdaDef.set("Properties", lambdaProps);
        return lambdaDef;
    }

    private ObjectNode buildLambdaCode(JsonNode properties) {
        ObjectNode code = objectMapper.createObjectNode();

        JsonNode inlineCode = properties.path("InlineCode");
        if (!inlineCode.isMissingNode()) {
            code.set("ZipFile", inlineCode.deepCopy());
            return code;
        }

        JsonNode codeUri = properties.path("CodeUri");
        if (codeUri.isString()) {
            String uri = JsonNodes.asText(codeUri);
            if (uri.startsWith("s3://")) {
                String withoutScheme = uri.substring(5);
                int slash = withoutScheme.indexOf('/');
                if (slash > 0) {
                    code.put("S3Bucket", withoutScheme.substring(0, slash));
                    code.put("S3Key", withoutScheme.substring(slash + 1));
                }
            } else {
                code.put("ZipFile", "// SAM local code: " + uri);
            }
            return code;
        }

        if (codeUri.isObject()) {
            JsonNode bucket = codeUri.path("Bucket");
            if (!bucket.isMissingNode()) code.set("S3Bucket", bucket.deepCopy());
            JsonNode key = codeUri.path("Key");
            if (!key.isMissingNode()) code.set("S3Key", key.deepCopy());
            JsonNode version = codeUri.path("Version");
            if (!version.isMissingNode()) code.set("S3ObjectVersion", version.deepCopy());
            return code;
        }

        JsonNode imageUri = properties.path("ImageUri");
        if (!imageUri.isMissingNode()) {
            code.set("ImageUri", imageUri.deepCopy());
            return code;
        }

        code.put("ZipFile", "// No code specified");
        return code;
    }

    /**
     * What a function's events are expanded against: SAM links them to the function's alias where it publishes one,
     * and gives every resource it makes for them the function's passthrough attributes. {@code made} holds the logical
     * ids of those resources.
     */
    private record EventTarget(String functionLogicalId, String aliasLogicalId, String roleLogicalId,
                               ObjectNode passthrough, JsonNode template, Map<String, String> parameterValues,
                               ObjectNode resources, Set<String> made) {
    }

    /** The AWS managed policies SAM adds to the role it created for the function for a pull event of {@code type}. */
    private void linkEventPolicies(EventTarget target, String type) {
        if (target.roleLogicalId() == null) {
            return;
        }
        ArrayNode attached = (ArrayNode) target.resources().path(target.roleLogicalId()).path("Properties")
                .path("ManagedPolicyArns");
        for (JsonNode policy : SamPolicies.eventPolicies(type)) {
            if (attached.valueStream().noneMatch(policy::equals)) {
                attached.add(policy);
            }
        }
    }

    private void expandFunctionEvent(EventTarget target, String eventName, JsonNode eventDef) {
        String functionLogicalId = target.functionLogicalId();
        ObjectNode resources = target.resources();
        String eventType = JsonNodes.asText(eventDef.path("Type"), "");
        JsonNode eventProps = eventDef.path("Properties");

        switch (eventType) {
            case "SQS", "Kinesis", "DynamoDB" -> {
                expandEventSourceMapping(functionLogicalId, eventName, eventProps, resources);
                linkEventPolicies(target, eventType);
            }
            case "SNS" -> expandSnsEvent(target, eventName, eventProps);
            case "S3" -> expandS3Event(target, eventName, eventProps);
            case "EventBridgeRule", "CloudWatchEvent", "Schedule" ->
                    expandRuleEvent(target, eventName, eventType, eventProps);
            case "ScheduleV2" -> expandSchedulerEvent(target, eventName, eventProps);
            case "AlexaSkill" -> expandAlexaSkillEvent(target, eventName, eventProps);
            case "IoTRule" -> expandIotRuleEvent(target, eventName, eventProps);
            case "Cognito" -> expandCognitoEvent(target, eventName, eventProps);
            case "Api" ->
                    LOG.debugv("SAM Api event for {0}.{1} — handled by Api resource",
                            functionLogicalId, eventName);
            case "HttpApi" ->
                    LOG.debugv("SAM HttpApi event for {0}.{1} — handled by HttpApi resource",
                            functionLogicalId, eventName);
            default ->
                    LOG.warnv("Unsupported SAM event type {0} for {1}.{2}: not expanded, so it does not invoke the "
                            + "function.", eventType, functionLogicalId, eventName);
        }
    }

    /** The function's name as SAM gives it to what an event makes: the alias where there is one, which has none. */
    private JsonNode eventFunctionName(EventTarget target) {
        return ref(target.aliasLogicalId() != null ? target.aliasLogicalId() : target.functionLogicalId());
    }

    private JsonNode eventFunctionArn(EventTarget target) {
        return target.aliasLogicalId() != null ? ref(target.aliasLogicalId())
                : getAtt(target.functionLogicalId(), "Arn");
    }

    private ObjectNode eventResource(EventTarget target, String logicalId, String type) {
        requireUnused(target.resources(), target.functionLogicalId(), logicalId, type);
        ObjectNode resource = objectMapper.createObjectNode();
        resource.put("Type", type);
        resource.setAll(target.passthrough().deepCopy());
        target.resources().set(logicalId, resource);
        target.made().add(logicalId);
        return resource.putObject("Properties");
    }

    /** The permission an event of {@code type} gives its service on the function, from SAM's translator. */
    private void addEventPermission(EventTarget target, String eventLogicalId, String type, JsonNode eventProps) {
        ObjectNode properties = eventResource(target, eventLogicalId + "Permission", "AWS::Lambda::Permission");
        properties.setAll(SamPolicies.eventPermission(type, eventLogicalId, eventProps));
        properties.set("FunctionName", eventFunctionName(target));
    }

    private static AwsException invalidEvent(String functionLogicalId, String eventId, String reason) {
        return invalidResource(functionLogicalId, "Event with id [" + eventId + "] is invalid. " + reason);
    }

    /**
     * An {@code SNS} event as SAM's translator expands it: a subscription of the function, with the permission it
     * gives SNS, or, with {@code SqsSubscription}, of a queue the topic may send to, which the function polls.
     */
    private void expandSnsEvent(EventTarget target, String eventName, JsonNode eventProps) {
        String eventLogicalId = target.functionLogicalId() + eventName;
        JsonNode topic = eventProps.path("Topic");
        if (!isPropertyPresent(topic)) {
            throw invalidResource(eventLogicalId, "Missing required property 'Topic'.");
        }
        JsonNode sqsSubscription = eventProps.path("SqsSubscription");
        if (!isTruthy(sqsSubscription)) {
            addEventPermission(target, eventLogicalId, "SNS", eventProps);
            addSubscription(target, eventLogicalId, "lambda", eventFunctionArn(target), eventProps);
            return;
        }
        JsonNode queueArn;
        JsonNode queueUrl;
        String policyLogicalId = eventLogicalId + "QueuePolicy";
        JsonNode batchSize = sqsSubscription.path("BatchSize");
        if (sqsSubscription.isBoolean()) {
            String queueLogicalId = eventLogicalId + "Queue";
            ObjectNode queue = eventResource(target, queueLogicalId, "AWS::SQS::Queue");
            JsonNode fifoTopic = fifoTopic(target, topic);
            if (fifoTopic != null && isTruthy(fifoTopic)) {
                queue.set("FifoQueue", fifoTopic.deepCopy());
            }
            queueArn = getAtt(queueLogicalId, "Arn");
            queueUrl = ref(queueLogicalId);
        } else if (sqsSubscription.isObject()) {
            queueArn = sqsSubscription.path("QueueArn");
            queueUrl = sqsSubscription.path("QueueUrl");
            if (!isTruthy(queueArn) || !isTruthy(queueUrl)) {
                throw invalidEvent(target.functionLogicalId(), eventName, "No QueueARN or QueueURL provided.");
            }
            if (isTruthy(sqsSubscription.path("QueuePolicyLogicalId"))) {
                policyLogicalId = JsonNodes.asText(sqsSubscription.path("QueuePolicyLogicalId"));
            }
        } else {
            throw invalidEvent(target.functionLogicalId(), eventName, "Property 'SqsSubscription' should be a map.");
        }
        ObjectNode policy = eventResource(target, policyLogicalId, "AWS::SQS::QueuePolicy");
        Map<String, JsonNode> parameters = new LinkedHashMap<>();
        parameters.put("topic_arn", topic);
        parameters.put("queue_arn", queueArn);
        policy.set("PolicyDocument", SamPolicies.queuePolicy("sns_topic_send_message_role_policy", parameters));
        policy.putArray("Queues").add(queueUrl.deepCopy());
        addSubscription(target, eventLogicalId, "sqs", queueArn, eventProps);
        ObjectNode mapping = eventResource(target, eventLogicalId + "EventSourceMapping",
                "AWS::Lambda::EventSourceMapping");
        // SAM's translator writes 10 where no batch size is given, and enables the mapping whatever it is given.
        mappingProperties(mapping, eventFunctionName(target), queueArn,
                isTruthy(batchSize) ? batchSize : IntNode.valueOf(10), BooleanNode.TRUE);
        linkEventPolicies(target, "SQS");
    }

    private void addSubscription(EventTarget target, String eventLogicalId, String protocol, JsonNode endpoint,
                                 JsonNode eventProps) {
        ObjectNode subscription = eventResource(target, eventLogicalId, "AWS::SNS::Subscription");
        subscription.put("Protocol", protocol);
        subscription.set("Endpoint", endpoint.deepCopy());
        subscription.set("TopicArn", eventProps.path("Topic").deepCopy());
        for (String property : List.of("Region", "FilterPolicy", "FilterPolicyScope", "RedrivePolicy")) {
            if (eventProps.hasNonNull(property)) {
                subscription.set(property, eventProps.path(property).deepCopy());
            }
        }
    }

    /** The {@code FifoTopic} of the template's topic the event names by {@code Ref} or {@code GetAtt}. */
    private JsonNode fifoTopic(EventTarget target, JsonNode topic) {
        String topicId = null;
        if (topic.isObject() && topic.size() == 1 && topic.path("Ref").isString()) {
            topicId = JsonNodes.asText(topic.path("Ref"));
        } else if (topic.isObject() && topic.size() == 1 && topic.has("Fn::GetAtt")) {
            JsonNode getAtt = topic.path("Fn::GetAtt");
            if (getAtt.isArray() && getAtt.size() == 2 && getAtt.path(0).isString()) {
                topicId = JsonNodes.asText(getAtt.path(0));
            } else if (getAtt.isString() && JsonNodes.asText(getAtt).split("\\.").length == 2) {
                topicId = JsonNodes.asText(getAtt).split("\\.")[0];
            }
        }
        if (topicId == null) {
            return null;
        }
        JsonNode fifo = target.template().path("Resources").path(topicId).path("Properties").path("FifoTopic");
        return fifo.isMissingNode() ? null : resolveParameterRefs(fifo, target.template(), target.parameterValues());
    }

    /**
     * An {@code S3} event as SAM's translator expands it: the permission it gives S3 on the function, and a
     * notification of the template's bucket for each of its {@code Events}. The bucket is made after the permission,
     * as S3 refuses to notify a function it may not invoke.
     */
    private void expandS3Event(EventTarget target, String eventName, JsonNode eventProps) {
        String eventLogicalId = target.functionLogicalId() + eventName;
        if (!isPropertyPresent(eventProps.path("Bucket"))) {
            throw invalidResource(eventLogicalId, "Missing required property 'Bucket'.");
        }
        requireTextOrTexts(eventLogicalId, eventProps, "Events");
        JsonNode events = eventProps.path("Events");
        JsonNode bucketRef = eventProps.path("Bucket").path("Ref");
        if (!bucketRef.isMissingNode() && !bucketRef.isString()) {
            throw invalidEvent(target.functionLogicalId(), eventName,
                    "'Ref' value in S3 events is not a valid string.");
        }
        String bucketId = JsonNodes.asText(bucketRef, "");
        if (!(target.resources().path(bucketId) instanceof ObjectNode bucket)) {
            throw invalidEvent(target.functionLogicalId(), eventName,
                    "S3 events must reference an S3 bucket in the same template.");
        }
        requireResourceType(bucketId, bucket, "AWS::S3::Bucket");
        ObjectNode properties = mapOf(bucket, "Properties", bucketId, "Properties should be a map.");

        addEventPermission(target, eventLogicalId, "S3", eventProps);
        String permissionId = eventLogicalId + "Permission";
        String condition = JsonNodes.asText(target.passthrough().path("Condition"), null);
        if (condition == null) {
            addDependency(bucket, permissionId);
        } else {
            // DependsOn cannot be conditional, so SAM has a tag refer to the permission instead.
            ObjectNode tag = listOf(properties, "Tags", bucketId, "Property 'Tags' should be a list.").addObject();
            tag.put("Key", "sam:ConditionalDependsOn:" + permissionId);
            tag.putObject("Value").putArray("Fn::If").add(condition).add(ref(permissionId)).add("no dependency");
        }

        ObjectNode configuration = mapOf(properties, "NotificationConfiguration", bucketId,
                "Property 'NotificationConfiguration' should be a map.");
        ArrayNode notifications = listOf(configuration, "LambdaConfigurations", bucketId,
                "Invalid type for LambdaConfigurations. Must be a list.");
        for (JsonNode event : events.isString() ? List.of(events) : events) {
            ObjectNode notification = objectMapper.createObjectNode();
            notification.set("Function", eventFunctionArn(target));
            copyIfPresent(eventProps, "Filter", notification);
            notification.set("Event", event);
            if (condition != null) {
                ObjectNode conditional = objectMapper.createObjectNode();
                conditional.putArray("Fn::If").add(condition).add(notification).add(ref("AWS::NoValue"));
                notification = conditional;
            }
            if (notifications.valueStream().noneMatch(notification::equals)) {
                notifications.add(notification);
            }
        }
    }

    private void addDependency(ObjectNode resource, String logicalId) {
        JsonNode given = resource.path("DependsOn");
        ArrayNode dependsOn = objectMapper.createArrayNode();
        if (given.isArray()) {
            given.forEach(dependsOn::add);
        } else if (isPropertyPresent(given)) {
            dependsOn.add(given);
        }
        if (dependsOn.valueStream().noneMatch(id -> logicalId.equals(JsonNodes.asText(id, null)))) {
            dependsOn.add(logicalId);
        }
        resource.set("DependsOn", dependsOn);
    }

    private ObjectNode mapOf(ObjectNode holder, String name, String resourceId, String refusal) {
        return containerOf(holder, name, ObjectNode.class, holder::putObject, resourceId, refusal);
    }

    private ArrayNode listOf(ObjectNode holder, String name, String resourceId, String refusal) {
        return containerOf(holder, name, ArrayNode.class, holder::putArray, resourceId, refusal);
    }

    /** What {@code holder} has as {@code name}, a new one where it has none; {@code refusal} for another type. */
    private <T extends JsonNode> T containerOf(ObjectNode holder, String name, Class<T> type,
                                               Function<String, T> create, String resourceId, String refusal) {
        JsonNode held = holder.path(name);
        if (!isPropertyPresent(held)) {
            return create.apply(name);
        }
        if (!type.isInstance(held)) {
            throw invalidResource(resourceId, refusal);
        }
        return type.cast(held);
    }

    /**
     * An {@code EventBridgeRule}, {@code CloudWatchEvent} or {@code Schedule} event as SAM's translator expands it: a
     * rule targeting the function, the permission it gives EventBridge, and a dead-letter queue of the target with its
     * policy. SAM names a {@code Schedule} event's rule by {@code Name}, the others' by {@code RuleName}.
     */
    private void expandRuleEvent(EventTarget target, String eventName, String type, JsonNode eventProps) {
        String functionLogicalId = target.functionLogicalId();
        String eventLogicalId = functionLogicalId + eventName;
        boolean scheduled = "Schedule".equals(type);
        if (scheduled && !isPropertyPresent(eventProps.path("Schedule"))) {
            throw invalidResource(eventLogicalId, "Missing required property 'Schedule'.");
        }
        JsonNode deadLetterConfig = eventProps.path("DeadLetterConfig");
        JsonNode deadLetterArn = null;
        if (!deadLetterConfig.isMissingNode() && !deadLetterConfig.isNull()) {
            deadLetterArn = ruleDeadLetterQueue(target, eventLogicalId, deadLetterConfig);
        }
        JsonNode state = eventProps.path("State");
        JsonNode enabled = eventProps.path("Enabled");
        boolean enabledGiven = !enabled.isMissingNode() && !enabled.isNull();
        if (isTruthy(state) && enabledGiven) {
            throw invalidEvent(functionLogicalId, eventName, "State and Enabled Properties cannot both be specified.");
        }
        ObjectNode rule = eventResource(target, eventLogicalId, "AWS::Events::Rule");
        if (scheduled) {
            copyRenamed(eventProps, "Schedule", rule, "ScheduleExpression");
            copyIfPresent(eventProps, "Name", rule);
            copyIfPresent(eventProps, "Description", rule);
        } else {
            copyIfPresent(eventProps, "EventBusName", rule);
            copyRenamed(eventProps, "Pattern", rule, "EventPattern");
            copyRenamed(eventProps, "RuleName", rule, "Name");
        }
        if (isTruthy(state)) {
            rule.set("State", state.deepCopy());
        }
        if (enabledGiven) {
            rule.put("State", isTruthy(enabled) ? "ENABLED" : "DISABLED");
        }
        ObjectNode ruleTarget = rule.putArray("Targets").addObject();
        fillFunctionTarget(ruleTarget, target, eventProps, deadLetterArn);
        JsonNode targetId = eventProps.path("Target").path("Id");
        ruleTarget.set("Id", eventProps.path("Target").has("Id") ? targetId.deepCopy()
                : StringNode.valueOf(ruleTargetId(eventLogicalId)));
        copyIfPresent(eventProps, "InputPath", ruleTarget);
        copyIfPresent(eventProps, "InputTransformer", ruleTarget);
        addEventPermission(target, eventLogicalId, type, eventProps);
    }

    /** What a rule's target and a schedule's have in common, {@code deadLetterArn} being null for no queue. */
    private void fillFunctionTarget(ObjectNode functionTarget, EventTarget target, JsonNode eventProps,
                                    JsonNode deadLetterArn) {
        functionTarget.set("Arn", eventFunctionArn(target));
        copyIfPresent(eventProps, "Input", functionTarget);
        if (deadLetterArn != null) {
            functionTarget.putObject("DeadLetterConfig").set("Arn", deadLetterArn.deepCopy());
        }
        copyIfPresent(eventProps, "RetryPolicy", functionTarget);
    }

    /** SAM's target id for a rule's function: its logical id and {@code LambdaTarget}, cut to EventBridge's 64. */
    private static String ruleTargetId(String eventLogicalId) {
        String suffix = "LambdaTarget";
        int length = 64;
        return eventLogicalId.length() + suffix.length() <= length ? eventLogicalId + suffix
                : eventLogicalId.substring(0, length - suffix.length()) + suffix;
    }

    /**
     * A {@code ScheduleV2} event as SAM's translator expands it: a schedule of EventBridge Scheduler that targets the
     * function, with the role Scheduler invokes it as unless the event names one. That role, not a queue policy, is
     * what lets the schedule send to its dead-letter queue.
     */
    private void expandSchedulerEvent(EventTarget target, String eventName, JsonNode eventProps) {
        String eventLogicalId = target.functionLogicalId() + eventName;
        if (!isPropertyPresent(eventProps.path("ScheduleExpression"))) {
            throw invalidResource(eventLogicalId, "Missing required property 'ScheduleExpression'.");
        }
        JsonNode name = eventProps.path("Name");
        JsonNode omitName = eventProps.path("OmitName");
        if (isPropertyPresent(omitName) && !omitName.isBoolean()) {
            throw invalidResource(eventLogicalId, "Type of property 'OmitName' is invalid.");
        }
        if (isTruthy(omitName) && isTruthy(name)) {
            throw invalidEvent(target.functionLogicalId(), eventLogicalId, "Name cannot be set when OmitName is True");
        }
        JsonNode deadLetterConfig = eventProps.path("DeadLetterConfig");
        JsonNode deadLetterArn = isPropertyPresent(deadLetterConfig)
                ? deadLetterQueue(target, eventLogicalId, deadLetterConfig).arn() : null;

        ObjectNode schedule = eventResource(target, eventLogicalId, "AWS::Scheduler::Schedule");
        if (!isTruthy(omitName)) {
            schedule.set("Name", isTruthy(name) ? name.deepCopy() : StringNode.valueOf(eventLogicalId));
        }
        for (String property : SCHEDULE_PROPERTIES) {
            copyIfPresent(eventProps, property, schedule);
        }
        if (isTruthy(eventProps.path("State"))) {
            schedule.set("State", eventProps.path("State").deepCopy());
        }
        JsonNode window = eventProps.path("FlexibleTimeWindow");
        schedule.set("FlexibleTimeWindow", isTruthy(window) ? window.deepCopy()
                : objectMapper.createObjectNode().put("Mode", "OFF"));

        JsonNode role = eventProps.path("RoleArn");
        ObjectNode scheduleTarget = schedule.putObject("Target");
        fillFunctionTarget(scheduleTarget, target, eventProps, deadLetterArn);
        scheduleTarget.set("RoleArn", isTruthy(role) ? role.deepCopy()
                : schedulerRole(target, eventLogicalId, eventProps.path("PermissionsBoundary"), deadLetterArn));
    }

    /** The ARN of the role SAM makes for a {@code ScheduleV2} event, {@code deadLetterArn} being null for no queue. */
    private JsonNode schedulerRole(EventTarget target, String eventLogicalId, JsonNode permissionsBoundary,
                                   JsonNode deadLetterArn) {
        String roleLogicalId = eventLogicalId + "Role";
        ObjectNode role = eventResource(target, roleLogicalId, "AWS::IAM::Role");
        role.set("AssumeRolePolicyDocument", SamPolicies.schedulerTrustPolicy());
        ArrayNode policies = role.putArray("Policies");
        policies.add(SamPolicies.functionInvokePolicy(eventLogicalId, eventFunctionArn(target)));
        if (deadLetterArn != null) {
            policies.add(SamPolicies.queueSendPolicy(eventLogicalId, deadLetterArn));
        }
        if (isTruthy(permissionsBoundary)) {
            role.set("PermissionsBoundary", permissionsBoundary.deepCopy());
        }
        return getAtt(roleLogicalId, "Arn");
    }

    /** The dead-letter queue of a rule event's target, with the policy that lets the rule send to one SAM makes. */
    private JsonNode ruleDeadLetterQueue(EventTarget target, String eventLogicalId, JsonNode deadLetterConfig) {
        DeadLetterQueue queue = deadLetterQueue(target, eventLogicalId, deadLetterConfig);
        if (queue.madeLogicalId() != null) {
            ObjectNode policy = eventResource(target, eventLogicalId + "QueuePolicy", "AWS::SQS::QueuePolicy");
            Map<String, JsonNode> parameters = new LinkedHashMap<>();
            parameters.put("rule_arn", getAtt(eventLogicalId, "Arn"));
            parameters.put("queue_arn", queue.arn());
            policy.set("PolicyDocument",
                    SamPolicies.queuePolicy("eventbridge_dlq_send_message_resource_based_policy", parameters));
            policy.putArray("Queues").add(ref(queue.madeLogicalId()));
        }
        return queue.arn();
    }

    /** An {@code AlexaSkill} event as SAM's translator expands it: the permission it gives the skill, or any skill. */
    private void expandAlexaSkillEvent(EventTarget target, String eventName, JsonNode eventProps) {
        String eventLogicalId = target.functionLogicalId() + eventName;
        requireEventText(eventLogicalId, eventProps, "SkillId", false);
        ObjectNode permissionProps = objectMapper.createObjectNode();
        permissionProps.set("SkillId", isPropertyPresent(eventProps.path("SkillId"))
                ? eventProps.path("SkillId").deepCopy() : NullNode.getInstance());
        addEventPermission(target, eventLogicalId, "AlexaSkill", permissionProps);
    }

    /**
     * An {@code IoTRule} event as SAM's translator expands it: a topic rule whose action is the function, and the
     * permission it gives AWS IoT on it.
     */
    private void expandIotRuleEvent(EventTarget target, String eventName, JsonNode eventProps) {
        String eventLogicalId = target.functionLogicalId() + eventName;
        requireEventText(eventLogicalId, eventProps, "Sql", true);
        requireEventText(eventLogicalId, eventProps, "AwsIotSqlVersion", false);
        ObjectNode payload = eventResource(target, eventLogicalId, "AWS::IoT::TopicRule")
                .putObject("TopicRulePayload");
        copyIfPresent(eventProps, "Sql", payload);
        payload.put("RuleDisabled", false);
        payload.putArray("Actions").addObject().putObject("Lambda").set("FunctionArn", eventFunctionArn(target));
        if (isTruthy(eventProps.path("AwsIotSqlVersion"))) {
            copyIfPresent(eventProps, "AwsIotSqlVersion", payload);
        }
        addEventPermission(target, eventLogicalId, "IoTRule", eventProps);
    }

    /**
     * A {@code Cognito} event as SAM's translator expands it: the function as each {@code Trigger} of the template's
     * user pool, and the permission it gives Cognito on it. SAM names that permission by the function alone, so the
     * events of a function share one, for the user pool of the last by name.
     */
    private void expandCognitoEvent(EventTarget target, String eventName, JsonNode eventProps) {
        String functionLogicalId = target.functionLogicalId();
        String eventLogicalId = functionLogicalId + eventName;
        JsonNode trigger = eventProps.path("Trigger");
        requireEventText(eventLogicalId, eventProps, "UserPool", true);
        requireTextOrTexts(eventLogicalId, eventProps, "Trigger");
        String userPoolId = eventUserPool(target, eventName, eventProps.path("UserPool"));

        String permissionPrefix = functionLogicalId + "Cognito";
        if (target.made().contains(permissionPrefix + "Permission")) {
            target.resources().remove(permissionPrefix + "Permission");
        }
        addEventPermission(target, permissionPrefix, "Cognito",
                objectMapper.createObjectNode().put("userpool_id", userPoolId));

        ObjectNode lambdaConfig = userPoolLambdaConfig(target, userPoolId);
        Iterable<JsonNode> triggers = trigger.isArray() ? trigger : List.of(trigger);
        for (JsonNode name : triggers) {
            String triggerName = JsonNodes.asText(name);
            if (lambdaConfig.has(triggerName)) {
                throw invalidEvent(functionLogicalId, eventName,
                        "Cognito trigger \"" + pythonRepr(trigger) + "\" defined multiple times.");
            }
            lambdaConfig.set(triggerName, eventFunctionArn(target));
        }
    }

    /** The logical id of the user pool a {@code Cognito} event names, which SAM takes only by {@code Ref}. */
    private String eventUserPool(EventTarget target, String eventName, JsonNode userPool) {
        if (userPool.isObject() && userPool.has("Ref")) {
            JsonNode ref = userPool.path("Ref");
            if (!ref.isString()) {
                throw invalidEvent(target.functionLogicalId(), target.functionLogicalId() + eventName,
                        "Ref in Userpool is not a string.");
            }
            String userPoolId = JsonNodes.asText(ref);
            if (target.resources().has(userPoolId)) {
                return userPoolId;
            }
        }
        throw invalidEvent(target.functionLogicalId(), eventName,
                "Cognito events must reference a Cognito UserPool in the same template.");
    }

    /** The {@code LambdaConfig} of the template's user pool, made where it has none. */
    private ObjectNode userPoolLambdaConfig(EventTarget target, String userPoolId) {
        JsonNode userPool = target.resources().path(userPoolId);
        requireResourceType(userPoolId, userPool, USER_POOL);
        ObjectNode properties = mapOf((ObjectNode) userPool, "Properties", userPoolId,
                "Properties of a resource must be an object.");
        return mapOf(properties, "LambdaConfig", userPoolId, "Property 'LambdaConfig' should be a map.");
    }

    /** Checks that a referenced template resource has the Type an event expansion expects. */
    private static void requireResourceType(String logicalId, JsonNode resource, String expectedType) {
        String actualType = JsonNodes.asText(resource.path("Type"), "");
        if (!expectedType.equals(actualType)) {
            throw invalidResource(logicalId, "Resource has incorrect Type; expected '" + expectedType + "', got '"
                    + actualType + "'");
        }
    }

    /** Checks an event's property as SAM does a string's: an intrinsic function is left to CloudFormation. */
    private void requireEventText(String eventLogicalId, JsonNode eventProps, String name, boolean required) {
        JsonNode value = eventProps.path(name);
        if (!isPropertyPresent(value)) {
            if (required) {
                throw invalidResource(eventLogicalId, "Missing required property '" + name + "'.");
            }
            return;
        }
        if (!value.isString() && !isIntrinsicObject(value)) {
            throw invalidResource(eventLogicalId, "Property '" + name + "' should be a string.");
        }
    }

    /** Checks an event's property as SAM does a string's or a list of strings'. */
    private void requireTextOrTexts(String eventLogicalId, JsonNode eventProps, String name) {
        JsonNode value = eventProps.path(name);
        if (!isPropertyPresent(value)) {
            throw invalidResource(eventLogicalId, "Missing required property '" + name + "'.");
        }
        if (!value.isString() && !(value.isArray() && value.valueStream().allMatch(JsonNode::isString))) {
            throw invalidResource(eventLogicalId, "Type of property '" + name + "' is invalid.");
        }
    }

    /** An event's dead-letter queue. {@code madeLogicalId} is that of a queue SAM makes, null for one it is given. */
    private record DeadLetterQueue(JsonNode arn, String madeLogicalId) {
    }

    /**
     * The dead-letter queue of an event's target, after checking it as SAM's {@code validate_dlq_config} does: the one
     * its {@code Arn} names, or a queue SAM makes.
     */
    private DeadLetterQueue deadLetterQueue(EventTarget target, String eventLogicalId, JsonNode deadLetterConfig) {
        String functionLogicalId = target.functionLogicalId();
        boolean arnGiven = deadLetterConfig.has("Arn");
        boolean typeGiven = deadLetterConfig.has("Type");
        if (arnGiven && typeGiven) {
            throw invalidEvent(functionLogicalId, eventLogicalId,
                    "You can either define 'Arn' or 'Type' property of DeadLetterConfig.");
        }
        if (typeGiven && !"SQS".equals(JsonNodes.asText(deadLetterConfig.path("Type"), null))) {
            throw invalidEvent(functionLogicalId, eventLogicalId,
                    "The only valid value for 'Type' property of DeadLetterConfig is 'SQS'.");
        }
        if (!arnGiven && !typeGiven) {
            throw invalidEvent(functionLogicalId, eventLogicalId,
                    "No 'Arn' or 'Type' property provided for DeadLetterConfig.");
        }
        JsonNode arn = deadLetterConfig.path("Arn");
        if (arnGiven && !arn.isNull()) {
            return new DeadLetterQueue(arn, null);
        }
        JsonNode queueId = deadLetterConfig.path("QueueLogicalId");
        if (!queueId.isMissingNode() && !queueId.isNull() && !queueId.isString()) {
            throw invalidEvent(functionLogicalId, eventLogicalId, "QueueLogicalId must be a string");
        }
        String queueLogicalId = isTruthy(queueId) ? JsonNodes.asText(queueId) : eventLogicalId + "Queue";
        eventResource(target, queueLogicalId, "AWS::SQS::Queue");
        return new DeadLetterQueue(getAtt(queueLogicalId, "Arn"), queueLogicalId);
    }

    private void expandEventSourceMapping(String functionLogicalId, String eventName,
                                          JsonNode eventProps, ObjectNode resources) {
        String esmLogicalId = functionLogicalId + eventName;

        ObjectNode esmDef = objectMapper.createObjectNode();
        esmDef.put("Type", "AWS::Lambda::EventSourceMapping");

        ObjectNode esmProps = objectMapper.createObjectNode();
        JsonNode sourceArn = eventProps.path("Queue");
        if (sourceArn.isMissingNode()) {
            sourceArn = eventProps.path("Stream");
        }
        mappingProperties(esmProps, ref(functionLogicalId), sourceArn, eventProps.path("BatchSize"),
                eventProps.path("Enabled"));

        esmDef.set("Properties", esmProps);
        ArrayNode dependsOn = objectMapper.createArrayNode();
        dependsOn.add(functionLogicalId);
        esmDef.set("DependsOn", dependsOn);

        resources.set(esmLogicalId, esmDef);
    }

    /**
     * The properties of the mapping an event invokes the function through: the function, the queue or stream it reads
     * where one is given, and the batch size and enabled state where each is present.
     */
    private void mappingProperties(ObjectNode properties, JsonNode functionName, JsonNode sourceArn,
                                   JsonNode batchSize, JsonNode enabled) {
        properties.set("FunctionName", functionName);
        if (!sourceArn.isMissingNode()) {
            properties.set("EventSourceArn", sourceArn.deepCopy());
        }
        if (isPropertyPresent(batchSize)) {
            properties.set("BatchSize", batchSize.deepCopy());
        }
        if (isPropertyPresent(enabled)) {
            properties.set("Enabled", enabled.deepCopy());
        }
    }

    private void expandServerlessSimpleTable(String logicalId, JsonNode properties, ObjectNode resources) {
        resources.remove(logicalId);

        ObjectNode tableDef = objectMapper.createObjectNode();
        tableDef.put("Type", "AWS::DynamoDB::Table");

        ObjectNode tableProps = objectMapper.createObjectNode();

        copyIfPresent(properties, "TableName", tableProps);

        JsonNode primaryKey = properties.path("PrimaryKey");
        ArrayNode keySchema = objectMapper.createArrayNode();
        ArrayNode attrDefs = objectMapper.createArrayNode();

        if (primaryKey.isObject()) {
            String pkName = JsonNodes.asText(primaryKey.path("Name"), "id");
            String pkType = mapSamAttributeType(JsonNodes.asText(primaryKey.path("Type"), "String"));

            ObjectNode hashKey = objectMapper.createObjectNode();
            hashKey.put("AttributeName", pkName);
            hashKey.put("KeyType", "HASH");
            keySchema.add(hashKey);

            ObjectNode hashAttr = objectMapper.createObjectNode();
            hashAttr.put("AttributeName", pkName);
            hashAttr.put("AttributeType", pkType);
            attrDefs.add(hashAttr);
        } else {
            ObjectNode hashKey = objectMapper.createObjectNode();
            hashKey.put("AttributeName", "id");
            hashKey.put("KeyType", "HASH");
            keySchema.add(hashKey);

            ObjectNode hashAttr = objectMapper.createObjectNode();
            hashAttr.put("AttributeName", "id");
            hashAttr.put("AttributeType", "S");
            attrDefs.add(hashAttr);
        }

        tableProps.set("KeySchema", keySchema);
        tableProps.set("AttributeDefinitions", attrDefs);
        tableProps.put("BillingMode", "PAY_PER_REQUEST");

        copyIfPresent(properties, "Tags", tableProps);

        tableDef.set("Properties", tableProps);
        resources.set(logicalId, tableDef);
    }

    private String expandServerlessApi(String logicalId, JsonNode properties, ObjectNode resources,
                                       Map<String, List<String>> stageDependencies) {
        resources.remove(logicalId);

        ObjectNode apiDef = objectMapper.createObjectNode();
        apiDef.put("Type", "AWS::ApiGateway::RestApi");
        ObjectNode apiProps = objectMapper.createObjectNode();

        JsonNode name = properties.path("Name");
        if (!name.isMissingNode()) {
            apiProps.set("Name", name.deepCopy());
        } else {
            apiProps.put("Name", logicalId);
        }
        copyIfPresent(properties, "Description", apiProps);

        // Preserve the inline OpenAPI document so the REST API provisioner can materialize the
        // resources and methods declared by SAM DefinitionBody. An Api declaring neither
        // DefinitionBody nor DefinitionUri is also accepted: measured against real AWS,
        // us-east-1, create-change-set, it synthesizes a Body of {"swagger": "2.0", "info": {
        // "version": "1.0", "title": {"Ref": "AWS::StackName"}}, "paths": {}}, while floci emits
        // no Body and no BodyS3Location for that case. The paths are empty either way, so the
        // runtime outcome (no method reachable) is the same, even though the stored Body differs.
        applyDefinitionSource(logicalId, properties, apiProps);
        new SamRestApiAuth(objectMapper).apply(properties.path("Auth"), apiProps.path("Body"));

        apiDef.set("Properties", apiProps);
        resources.set(logicalId, apiDef);

        String deploymentLogicalId = logicalId + "Deployment";
        ObjectNode deployDef = objectMapper.createObjectNode();
        deployDef.put("Type", "AWS::ApiGateway::Deployment");
        ObjectNode deployProps = objectMapper.createObjectNode();
        ObjectNode restApiRef = objectMapper.createObjectNode();
        restApiRef.put("Ref", logicalId);
        deployProps.set("RestApiId", restApiRef);
        deployDef.set("Properties", deployProps);
        ArrayNode deployDeps = objectMapper.createArrayNode();
        deployDeps.add(logicalId);
        deployDef.set("DependsOn", deployDeps);
        resources.set(deploymentLogicalId, deployDef);

        String stageLogicalId = logicalId + "Stage";
        ObjectNode stageDef = objectMapper.createObjectNode();
        stageDef.put("Type", ApiGatewayRestApiCfnProvisioner.STAGE);
        ObjectNode stageProps = objectMapper.createObjectNode();
        stageProps.set("RestApiId", restApiRef.deepCopy());
        ObjectNode deployRef = objectMapper.createObjectNode();
        deployRef.put("Ref", deploymentLogicalId);
        stageProps.set("DeploymentId", deployRef);

        JsonNode stageName = properties.has("StageName") ? properties.get("StageName") : StringNode.valueOf("Prod");
        stageProps.set("StageName", stageName.deepCopy());
        addStageDependency(logicalId, stageName, stageLogicalId, stageDependencies);

        stageDef.set("Properties", stageProps);
        ArrayNode stageDeps = objectMapper.createArrayNode();
        stageDeps.add(deploymentLogicalId);
        stageDef.set("DependsOn", stageDeps);
        resources.set(stageLogicalId, stageDef);
        return stageLogicalId;
    }

    /**
     * Expands {@code AWS::Serverless::StateMachine} into {@code AWS::StepFunctions::StateMachine}.
     * Every mapped value is copied as a node, never read with {@code asText()}: {@code RoleArn}
     * and {@code StateMachineName} are commonly intrinsics ({@code Fn::GetAtt}, {@code Fn::Sub})
     * in the templates SAM itself produces, and {@code JsonNode.asText()} on an object node
     * silently returns {@code ""}, dropping the intrinsic instead of failing loudly.
     *
     * <p>Every sibling key of {@code Type} and {@code Properties} on the SAM resource node (for
     * example {@code Metadata}, {@code DependsOn}, {@code Condition}, {@code DeletionPolicy},
     * {@code UpdateReplacePolicy}) is carried onto the emitted native resource, the way
     * CloudFormation itself carries a transformed resource's own attributes through.
     *
     * <p>Does not handle {@code Events}, {@code Policies}, {@code PermissionsBoundary},
     * {@code AutoPublishAlias} or {@code UseAliasAsEventTarget}: none appeared in the
     * {@code AWS::Serverless::StateMachine} declarations measured against real AWS.
     */
    private void expandServerlessStateMachine(String logicalId, JsonNode samResource, ObjectNode resources) {
        resources.remove(logicalId);
        JsonNode properties = samResource.path("Properties");

        JsonNode definition = properties.path("Definition");
        JsonNode definitionUri = properties.path("DefinitionUri");
        boolean hasDefinition = isPropertyPresent(definition);
        boolean hasDefinitionUri = isPropertyPresent(definitionUri);
        rejectBothDefinitionSources(logicalId, "Definition", "DefinitionUri", hasDefinition && hasDefinitionUri);
        if (!hasDefinition && !hasDefinitionUri) {
            throw new AwsException("ValidationError",
                    "Resource with id [" + logicalId + "] is invalid. Either 'Definition' or "
                            + "'DefinitionUri' property must be specified.", 400);
        }

        ObjectNode stateMachineDef = objectMapper.createObjectNode();
        stateMachineDef.put("Type", "AWS::StepFunctions::StateMachine");
        copyResourceLevelAttributes(samResource, stateMachineDef);
        ObjectNode smProps = objectMapper.createObjectNode();

        copyRenamed(properties, "Name", smProps, "StateMachineName");
        copyRenamed(properties, "Type", smProps, "StateMachineType");
        copyRenamed(properties, "Role", smProps, "RoleArn");
        copyRenamed(properties, "Logging", smProps, "LoggingConfiguration");
        copyRenamed(properties, "Tracing", smProps, "TracingConfiguration");
        copyIfPresent(properties, "DefinitionSubstitutions", smProps);
        if (hasDefinition) {
            smProps.set("Definition", definition.deepCopy());
        } else {
            resolveDefinitionUriOrThrow(definitionUri, "DefinitionS3Location", logicalId, smProps);
        }

        smProps.set("Tags", samTagsToCfnTags(properties.path("Tags")));

        stateMachineDef.set("Properties", smProps);
        resources.set(logicalId, stateMachineDef);
    }

    /**
     * Copies every sibling key of {@code Type} and {@code Properties} from {@code source} onto
     * {@code target}, the way CloudFormation carries a resource's {@code Metadata},
     * {@code DependsOn}, {@code Condition}, {@code DeletionPolicy} and
     * {@code UpdateReplacePolicy} through a transform unchanged.
     */
    private void copyResourceLevelAttributes(JsonNode source, ObjectNode target) {
        Iterator<Map.Entry<String, JsonNode>> fields = source.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            String key = field.getKey();
            if ("Type".equals(key) || "Properties".equals(key)) {
                continue;
            }
            target.set(key, field.getValue().deepCopy());
        }
    }

    /**
     * Converts SAM's string-to-string {@code Tags} map into the {@code {Key, Value}} list
     * {@code AWS::StepFunctions::StateMachine} reads (see {@code parseCfnTags} in
     * {@code StepFunctionsCfnProvisioner}, which returns an empty set for anything that is
     * not an array; a verbatim map copy would silently tag nothing). Emitted unconditionally,
     * even for an absent or empty {@code Tags} map: measured against real AWS, us-east-1, a
     * change set's Processed template for a state machine with no source {@code Tags} declared
     * still carried exactly {@code [{"Key": "stateMachine:createdBy", "Value": "SAM"}]}, so real
     * SAM adds this tag regardless of what the template declares.
     *
     * <p>A tag value keeps its own JSON type (number, intrinsic) in this expanded template. The
     * native provisioner's {@code parseCfnTags} still reads every value with {@code asText("")}
     * once it applies the tags to the state machine, so the type is preserved only up to the
     * expanded template, not into the deployed resource.
     */
    private ArrayNode samTagsToCfnTags(JsonNode tagsMap) {
        ArrayNode tags = objectMapper.createArrayNode();
        ObjectNode samTag = objectMapper.createObjectNode();
        samTag.put("Key", "stateMachine:createdBy");
        samTag.put("Value", "SAM");
        tags.add(samTag);

        if (tagsMap.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = tagsMap.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                ObjectNode tag = objectMapper.createObjectNode();
                tag.put("Key", entry.getKey());
                tag.set("Value", entry.getValue().deepCopy());
                tags.add(tag);
            }
        }
        return tags;
    }

    /** Copies {@code source.<field>} to {@code target.<targetField>} when present and non-null. */
    private void copyRenamed(JsonNode source, String field, ObjectNode target, String targetField) {
        JsonNode value = source.path(field);
        if (isPropertyPresent(value)) {
            target.set(targetField, value.deepCopy());
        }
    }

    /** True when {@code value} is neither an absent property nor an explicit JSON null. */
    private boolean isPropertyPresent(JsonNode value) {
        return !value.isMissingNode() && !value.isNull();
    }

    /**
     * Resolves a resource's {@code Body} or {@code BodyS3Location} from its {@code DefinitionBody}
     * or {@code DefinitionUri} properties and sets it on {@code apiProps}, rejecting a resource
     * that declares both. Shared by {@link #expandServerlessApi} ({@code AWS::ApiGateway::RestApi}'s
     * {@code Body}/{@code BodyS3Location}) and {@link #expandServerlessHttpApi}
     * ({@code AWS::ApiGatewayV2::Api}'s {@code Body}/{@code BodyS3Location}): both resource types
     * accept the identical {@code DefinitionBody}/{@code DefinitionUri} shape and the identical
     * mutual-exclusion rule.
     */
    private void applyDefinitionSource(String logicalId, JsonNode properties, ObjectNode apiProps) {
        JsonNode definitionBody = properties.path("DefinitionBody");
        JsonNode definitionUri = properties.path("DefinitionUri");
        boolean hasDefinitionBody = isPropertyPresent(definitionBody);
        boolean hasDefinitionUri = isPropertyPresent(definitionUri);
        rejectBothDefinitionSources(logicalId, "DefinitionUri", "DefinitionBody", hasDefinitionUri && hasDefinitionBody);

        if (hasDefinitionBody) {
            apiProps.set("Body", definitionBody.deepCopy());
        } else if (hasDefinitionUri) {
            resolveDefinitionUriOrThrow(definitionUri, "BodyS3Location", logicalId, apiProps);
        }
    }

    /**
     * Rejects a resource that declares both of a pair of mutually exclusive definition-source
     * properties, with AWS's own two-property wording. Shared by {@link #expandServerlessStateMachine}
     * (for {@code Definition}/{@code DefinitionUri}) and {@link #applyDefinitionSource} (for
     * {@code DefinitionUri}/{@code DefinitionBody}, itself shared by the
     * {@code AWS::Serverless::Api} and {@code AWS::Serverless::HttpApi} arms): measured against
     * real AWS, us-east-1, {@code create-change-set}, both resource types are rejected before a
     * single resource is provisioned, and each names its two properties in its own order,
     * {@code firstPropertyName} before {@code secondPropertyName}.
     */
    private void rejectBothDefinitionSources(String logicalId, String firstPropertyName,
                                             String secondPropertyName, boolean bothDeclared) {
        if (bothDeclared) {
            throw new AwsException("ValidationError",
                    "Resource with id [" + logicalId + "] is invalid. Specify either '" + firstPropertyName
                            + "' or '" + secondPropertyName + "' property and not both.", 400);
        }
    }

    /**
     * Splits a SAM {@code *Uri} property into the literal {@code {Bucket, Key}} (or
     * {@code {Bucket, Key, Version}}) shape the native ApiGatewayV2 {@code BodyS3Location} and
     * Step Functions {@code DefinitionS3Location} properties both accept. Accepts a textual
     * {@code s3://bucket/key} URI, optionally suffixed with {@code ?versionId=<id>}, or an object
     * form carrying non-null {@code Bucket} and {@code Key} values. Shared by
     * {@link #applyDefinitionSource} (for {@code DefinitionUri} to {@code BodyS3Location}, itself
     * shared by the {@code AWS::Serverless::Api} and {@code AWS::Serverless::HttpApi} arms) and
     * {@link #expandServerlessStateMachine} (for {@code DefinitionUri} to
     * {@code DefinitionS3Location}); {@link #resolveDefinitionUriOrThrow} is every caller's single
     * entry point, so this predicate for "an S3 location is a literal Bucket and a literal Key"
     * lives here once.
     *
     * <p>Returns {@code null} whenever the value cannot be resolved to a literal Bucket and Key:
     * an absent or null property; a textual value that is not a valid {@code s3://bucket/key}
     * URI (a local path or an {@code s3://} value with no key); an object missing {@code Bucket}
     * or {@code Key}, or carrying either as an explicit JSON null (YAML's {@code Key:} with no
     * value parses this way); or a value of any other JSON type (array, number, boolean). An
     * object whose {@code Bucket}/{@code Key} is itself an unresolved intrinsic (for example
     * {@code Ref} or {@code Fn::Sub}) is not distinguished from one carrying a literal value
     * here: {@link #resolveDefinitionUriOrThrow} only calls this method for the top-level
     * {@code DefinitionUri} node, and an intrinsic at that level (rather than nested inside
     * {@code Bucket}/{@code Key}) is the shape measured against real AWS and rejected.
     */
    private ObjectNode samUriToS3Location(JsonNode definitionUri) {
        if (definitionUri.isString()) {
            Matcher matcher = S3_DEFINITION_URI.matcher(JsonNodes.asText(definitionUri));
            if (!matcher.matches()) {
                return null;
            }
            ObjectNode location = objectMapper.createObjectNode();
            location.put("Bucket", matcher.group("bucket"));
            location.put("Key", matcher.group("key"));
            String version = matcher.group("version");
            if (version != null) {
                location.put("Version", version);
            }
            return location;
        }
        if (definitionUri.isObject()) {
            ObjectNode location = objectMapper.createObjectNode();
            copyIfPresent(definitionUri, "Bucket", location);
            copyIfPresent(definitionUri, "Key", location);
            copyIfPresent(definitionUri, "Version", location);
            return location.has("Bucket") && location.has("Key") ? location : null;
        }
        return null;
    }

    /**
     * Resolves {@code definitionUri} to a literal Bucket/Key location and sets it on
     * {@code target.<propertyName>}, or throws when it cannot be resolved. Shared by
     * {@code AWS::Serverless::StateMachine} and {@link #applyDefinitionSource} (itself shared by
     * the {@code AWS::Serverless::Api} and {@code AWS::Serverless::HttpApi} arms): real AWS
     * (measured against us-east-1 via {@code create-change-set}) rejects every unresolvable
     * {@code DefinitionUri} shape with the same wording on both resource types, before
     * CloudFormation ever sees the resource, so both fail the SAM transform itself rather than
     * reaching provisioning with no usable definition.
     *
     * <p>Both callers check {@code definitionUri} for presence before calling this method:
     * {@link #expandServerlessStateMachine} only reaches this call once it has rejected the
     * "neither Definition nor DefinitionUri" and "both" shapes, and {@link #applyDefinitionSource}
     * only reaches it once it knows {@code DefinitionBody} is absent and {@code DefinitionUri} is
     * present. {@code definitionUri} here is therefore always present and non-null.
     */
    private void resolveDefinitionUriOrThrow(JsonNode definitionUri, String propertyName, String logicalId,
                                             ObjectNode target) {
        ObjectNode s3Location = samUriToS3Location(definitionUri);
        if (s3Location != null) {
            target.set(propertyName, s3Location);
            return;
        }
        String reason;
        if (definitionUri.isString()) {
            reason = "'DefinitionUri' is not a valid S3 Uri of the form 's3://bucket/key' "
                    + "with optional versionId query parameter.";
        } else if (definitionUri.isObject()) {
            reason = "'DefinitionUri' requires Bucket and Key properties to be specified.";
        } else {
            reason = "Type of property 'DefinitionUri' is invalid.";
        }
        throw invalidResource(logicalId, reason);
    }

    /** Copies {@code source.<field>} to {@code target.<field>} when present and non-null. */
    private void copyIfPresent(JsonNode source, String field, ObjectNode target) {
        copyRenamed(source, field, target, field);
    }

    private String mapSamAttributeType(String samType) {
        return switch (samType) {
            case "String" -> "S";
            case "Number" -> "N";
            case "Binary" -> "B";
            default -> "S";
        };
    }
}
