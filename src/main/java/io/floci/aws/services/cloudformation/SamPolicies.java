package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The policies AWS's SAM translator writes into the template it generates, from {@code aws/sam-policies.json}, which
 * {@code tools/aws/fetch_sam_policies.py} vendors from the translator's source.
 */
final class SamPolicies {

    static final String RESOURCE = "aws/sam-policies.json";
    private static final JsonNode TABLE = VendoredResources.read(RESOURCE, "SAM policies",
            input -> JacksonConfig.jsonMapper().readTree(input));
    private static final String LOGICAL_ID_NAME = "logical_id";
    private static final String LOGICAL_ID = "${" + LOGICAL_ID_NAME + "}";
    private static final String METHOD = "${method}";
    private static final String PATH = "${path}";
    private static final String API_ID = "__ApiId__";
    /** The method of the translator every event's permission is made by. */
    private static final String EVENT_PERMISSION = "PushEventSource._construct_permission";
    /** The method and the path of a route the translator grants without its method, HttpApi's {@code /$default}. */
    private static final String EVERY_METHOD_DEFAULT = "*/$default";
    /** The role policy the translator adds for a function's dead-letter queue. */
    private static final String DEAD_LETTER_QUEUE_POLICY = "dead_letter_queue_policy";
    /** What the fetcher appends to a member's name for the variables of its {@code Fn::Sub}. */
    private static final String VARIABLES = "Variables";
    private static final String SUB = "Fn::Sub";
    /** A name the translator gives a value, in a text it writes: not a pseudo parameter, which holds {@code ::}. */
    private static final Pattern NAME = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");

    private SamPolicies() {
    }

    /** The trust policy of the execution role SAM creates for a function. */
    static JsonNode functionTrustPolicy() {
        return given(TABLE, "rolePolicies", "lambda_assume_role_policy").deepCopy();
    }

    /** The trust policy of the role SAM creates for EventBridge Scheduler to run a {@code ScheduleV2} event. */
    static JsonNode schedulerTrustPolicy() {
        return given(TABLE, "rolePolicies", "scheduler_assume_role_policy").deepCopy();
    }

    /** The inline policy letting that role invoke {@code functionArn}, with {@code logicalId} in its name. */
    static JsonNode functionInvokePolicy(String logicalId, JsonNode functionArn) {
        return filled(given(TABLE, "rolePolicies", "lambda_invoke_function_role_policy"), logicalId, functionArn);
    }

    /** The inline policy letting that role send to its dead-letter queue, with {@code logicalId} in its name. */
    static JsonNode queueSendPolicy(String logicalId, JsonNode queueArn) {
        return filled(given(TABLE, "rolePolicies", "sqs_send_message_role_policy"), logicalId, queueArn);
    }

    /**
     * The inline policy SAM adds to a function's execution role for an asynchronous invocation destination of
     * {@code type}, reaching {@code destination}, with {@code logicalId} in its name.
     */
    static JsonNode destinationPolicy(String type, String logicalId, JsonNode destination) {
        String method = given(TABLE, "destinationPolicies", type).asString();
        return filled(given(TABLE, "rolePolicies", method), logicalId, destination);
    }

    /**
     * The permission a function's event of {@code type}, on {@code method} and {@code path} of the API {@code apiId},
     * gives API Gateway on the function, but for the function's name. A type with several source ARNs has one without
     * the method, for a route that is every method of a path of its own.
     */
    static ObjectNode apiEventPermission(String type, JsonNode apiId, String method, String path) {
        JsonNode event = given(TABLE, "eventPermissions", type);
        String form = event.path("SourceArn").valueStream().map(JsonNode::asString)
                .filter(source -> source.contains(METHOD) == !EVERY_METHOD_DEFAULT.equals(method + path))
                .findFirst().orElseGet(() -> sourceArn(event));
        return permission(given(TABLE, "functionPermissions", EVENT_PERMISSION).path("Action").asString(),
                event.path("Principal").asString(), form.replace(METHOD, method).replace(PATH, path), apiId);
    }

    /**
     * The permission the translator's {@code maker}, {@code <class>.<method>}, gives the API {@code apiId} on a
     * function, but for the function's name.
     */
    static ObjectNode apiPermission(String maker, JsonNode apiId) {
        JsonNode made = given(TABLE, "functionPermissions", maker);
        return permission(made.path("Action").asString(), made.path("Principal").asString(), sourceArn(made), apiId);
    }

    /**
     * The permission a function's event of {@code type} gives its service on the function, but for the function's name:
     * each value the translator gives it, a name in it filled with the event's logical id ({@code ${logical_id}}) or
     * its property of that name. A text still naming a value after that is an {@code Fn::Sub}, with its variables. A
     * value that is null is left out, as the translator leaves out an argument that is {@code None}.
     */
    static ObjectNode eventPermission(String type, String logicalId, JsonNode properties) {
        JsonNode event = given(TABLE, "eventPermissions", type);
        ObjectNode permission = JsonNodeFactory.instance.objectNode();
        permission.put("Action", given(TABLE, "functionPermissions", EVENT_PERMISSION).path("Action").asString());
        for (Map.Entry<String, JsonNode> member : event.properties()) {
            JsonNode forms = member.getValue();
            if (forms.isString()) {
                permission.set(member.getKey(), forms);
            } else if (!member.getKey().endsWith(VARIABLES)) {
                if (forms.size() != 1) {
                    throw new IllegalStateException(RESOURCE + " gives the " + type + " event's " + member.getKey()
                            + " in " + forms.size() + " forms, not one");
                }
                JsonNode variables = event.path(member.getKey() + VARIABLES);
                JsonNode value = eventValue(type, forms.get(0), variables, logicalId, properties);
                if (!value.isNull()) {
                    permission.set(member.getKey(), value);
                }
            }
        }
        return permission;
    }

    /**
     * The inline policy SAM adds to a function's execution role for its {@code DeadLetterQueue} of {@code type},
     * reaching {@code target}: each parameter the translator looks up by the type filled with what its table gives it,
     * the other with the target.
     */
    static JsonNode deadLetterQueuePolicy(String type, JsonNode target) {
        Map<String, JsonNode> values = new LinkedHashMap<>();
        JsonNode tables = given(TABLE, "policyArguments", DEAD_LETTER_QUEUE_POLICY);
        for (Map.Entry<String, JsonNode> table : tables.properties()) {
            JsonNode value = table.getValue().path(type);
            if (value.isMissingNode()) {
                throw new IllegalStateException(RESOURCE + " gives " + DEAD_LETTER_QUEUE_POLICY + " no "
                        + table.getKey() + " for " + type);
            }
            values.put(table.getKey(), value);
        }
        return named(given(TABLE, "rolePolicies", DEAD_LETTER_QUEUE_POLICY), values, target);
    }

    /** The types of dead-letter queue the translator takes, in the order its table gives them. */
    static List<String> deadLetterQueueTypes() {
        List<String> types = new ArrayList<>();
        given(TABLE, "policyArguments", DEAD_LETTER_QUEUE_POLICY).values().iterator().next().propertyNames()
                .forEach(types::add);
        return types;
    }

    /**
     * The AWS managed policies the translator's {@code maker} ({@code <class>.<method>}) attaches to the role it makes
     * for a resource of {@code properties}, each as the {@code Fn::Sub} of its ARN: those whose conditions hold, a
     * property's value read with the template's parameters {@code resolved}, in the stack's {@code partition}.
     */
    static List<JsonNode> managedPolicies(String maker, JsonNode properties, UnaryOperator<JsonNode> resolved,
                                          String partition) {
        return attached(given(TABLE, "managedPolicies", maker), properties, resolved, partition);
    }

    /** The AWS managed policies a pull event of {@code type} adds to its function's role; none for a type with none. */
    static List<JsonNode> eventPolicies(String type) {
        JsonNode entries = TABLE.path("eventPolicies").path(type);
        return attached(entries, JsonNodeFactory.instance.objectNode(), UnaryOperator.identity(), null);
    }

    private static List<JsonNode> attached(JsonNode entries, JsonNode properties, UnaryOperator<JsonNode> resolved,
                                           String partition) {
        List<JsonNode> arns = new ArrayList<>();
        for (JsonNode entry : entries) {
            boolean holds = true;
            for (JsonNode condition : entry.path("When")) {
                holds = holds && holds(condition, entry.path("PolicyArn").asString(), properties, resolved, partition);
            }
            if (holds) {
                arns.add(JsonNodeFactory.instance.objectNode().set(SUB, entry.path("PolicyArn")));
            }
        }
        return arns;
    }

    private static boolean holds(JsonNode condition, String arn, JsonNode properties,
                                 UnaryOperator<JsonNode> resolved, String partition) {
        boolean not = condition.path("Not").asBoolean(false);
        if (condition.has("Partition")) {
            if (partition == null) {
                throw new IllegalStateException(RESOURCE + " decides " + arn + " by the stack's partition, which the "
                        + "transform is not given");
            }
            boolean listed = condition.path("Partition").valueStream()
                    .anyMatch(held -> partition.equals(held.asString()));
            return listed != not;
        }
        JsonNode value = properties.path(condition.path("Property").asString());
        if (condition.has("IsNot")) {
            JsonNode read = resolved.apply(value);
            return !(read.isString() && read.asString().equals(condition.path("IsNot").asString()));
        }
        return SamTransformProcessor.isTruthy(value) != not;
    }

    /** The policy of SQSQueuePolicies' {@code method}, each parameter filled with the value of its name. */
    static JsonNode queuePolicy(String method, Map<String, JsonNode> parameters) {
        JsonNode policy = given(TABLE, "queuePolicies", method);
        Set<String> missing = names(policy);
        missing.removeAll(parameters.keySet());
        if (!missing.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " gives " + method + " the parameters " + missing
                    + ", which it is not given");
        }
        return named(policy, parameters, null);
    }

    /**
     * One form of a value of an event's permission, its names filled: a text form, which still names its variables or
     * pseudo parameters, is the {@code Fn::Sub} the translator writes of it.
     */
    private static JsonNode eventValue(String type, JsonNode form, JsonNode variables, String logicalId,
                                       JsonNode properties) {
        Map<String, JsonNode> given = new LinkedHashMap<>();
        given.put(LOGICAL_ID_NAME, JsonNodeFactory.instance.stringNode(logicalId));
        properties.properties().forEach(property -> given.put(property.getKey(), property.getValue()));
        Set<String> missing = names(form);
        missing.addAll(names(variables));
        missing.removeAll(given.keySet());
        missing.removeAll(variables.propertyNames());
        if (!missing.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " gives the " + type + " event's permission a value of its "
                    + missing + ", which it does not have");
        }
        JsonNode value = named(form, given, null);
        if (!form.isString() || NAME.matcher(form.asString()).matches()) {
            return value;
        }
        ObjectNode sub = JsonNodeFactory.instance.objectNode();
        if (variables.isMissingNode()) {
            sub.set(SUB, value);
        } else {
            sub.putArray(SUB).add(value).add(named(variables, given, null));
        }
        return sub;
    }

    /** Each name the translator writes ({@code ${name}}) in a text of {@code value}. */
    private static Set<String> names(JsonNode value) {
        Set<String> found = new LinkedHashSet<>();
        if (value.isContainer()) {
            value.values().forEach(element -> found.addAll(names(element)));
        } else if (value.isString()) {
            Matcher names = NAME.matcher(value.asString());
            while (names.find()) {
                found.add(names.group(1));
            }
        }
        return found;
    }

    /**
     * {@code value} with each name the translator writes ({@code ${name}}) that {@code values} gives filled: a text
     * that is only the name becomes the value given, a name in a longer text its text. A whole name not given is
     * {@code rest} where that is given; any other name not given stays.
     */
    private static JsonNode named(JsonNode value, Map<String, JsonNode> values, JsonNode rest) {
        if (value.isObject()) {
            ObjectNode object = JsonNodeFactory.instance.objectNode();
            value.properties().forEach(member -> object.set(member.getKey(), named(member.getValue(), values, rest)));
            return object;
        }
        if (value.isArray()) {
            ArrayNode array = JsonNodeFactory.instance.arrayNode();
            value.forEach(element -> array.add(named(element, values, rest)));
            return array;
        }
        if (!value.isString()) {
            return value;
        }
        String text = value.asString();
        Matcher whole = NAME.matcher(text);
        if (whole.matches() && (values.containsKey(whole.group(1)) || rest != null)) {
            return values.getOrDefault(whole.group(1), rest).deepCopy();
        }
        StringBuilder filled = new StringBuilder();
        Matcher names = NAME.matcher(text);
        while (names.find()) {
            JsonNode given = values.get(names.group(1));
            String replacement = given != null && given.isString() ? given.asString() : names.group();
            names.appendReplacement(filled, Matcher.quoteReplacement(replacement));
        }
        names.appendTail(filled);
        return JsonNodeFactory.instance.stringNode(filled.toString());
    }

    private static ObjectNode permission(String action, String principal, String sourceArn, JsonNode apiId) {
        ObjectNode permission = JsonNodeFactory.instance.objectNode();
        permission.put("Action", action);
        permission.put("Principal", principal);
        permission.putObject("SourceArn").putArray("Fn::Sub").add(sourceArn).addObject().set(API_ID, apiId);
        return permission;
    }

    private static String sourceArn(JsonNode permission) {
        String sourceArn = permission.path("SourceArn").path(0).asString("");
        if (sourceArn.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " carries no SourceArn of " + permission);
        }
        return sourceArn;
    }

    /** {@code policy} with the parameters its method takes: the logical id where it is named, else the destination. */
    private static JsonNode filled(JsonNode policy, String logicalId, JsonNode destination) {
        if (policy.isObject()) {
            ObjectNode object = JsonNodeFactory.instance.objectNode();
            for (Map.Entry<String, JsonNode> member : policy.properties()) {
                object.set(member.getKey(), filled(member.getValue(), logicalId, destination));
            }
            return object;
        }
        if (policy.isArray()) {
            ArrayNode array = JsonNodeFactory.instance.arrayNode();
            policy.forEach(element -> array.add(filled(element, logicalId, destination)));
            return array;
        }
        String text = policy.asString();
        if (text.contains(LOGICAL_ID)) {
            return JsonNodeFactory.instance.stringNode(text.replace(LOGICAL_ID, logicalId));
        }
        return text.startsWith("${") ? destination.deepCopy() : policy;
    }

    private static JsonNode given(JsonNode table, String section, String name) {
        JsonNode value = table.path(section).path(name);
        if (value.isMissingNode()) {
            throw new IllegalStateException(RESOURCE + " carries no " + section + " " + name);
        }
        return value;
    }
}
