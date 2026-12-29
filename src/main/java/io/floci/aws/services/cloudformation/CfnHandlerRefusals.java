package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.VendoredResources;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Handler;
import io.floci.aws.services.iam.AccessDeniedMessages;
import tools.jackson.databind.JsonNode;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * How CloudFormation reports a stack resource whose handler's call was refused: the reason quotes the message the
 * handler's SDK raised, the called service's refusal followed by the SDK's diagnostic of the call, in the envelope
 * naming the resource request and the class the refusal falls in.
 *
 * <pre>Resource handler returned message: "User: arn:aws:sts::123456789012:assumed-role/deployer/AWSCloudFormation is
 * not authorized to perform: sqs:createqueue on resource: arn:aws:sqs:us-east-1:123456789012:q because no
 * identity-based policy allows the sqs:createqueue action (Service: Sqs, Status Code: 403, Request ID: ...) (SDK
 * Attempt Count: 1)" (RequestToken: ..., HandlerErrorCode: AccessDenied)</pre>
 *
 * <p>Every part is the vendored {@code aws/cfn-handler-refusals.json}'s, written by
 * {@code tools/aws/fetch_cfn_handler_refusals.py} from AWS's emulator of CloudFormation, which words each part, and
 * from AWS's evaluation suite, whose record of what AWS reports a service's refused call with (its status, the shape
 * of the diagnostic and how the refusal writes the action) is the evidence where it has one. A service neither names
 * relays the refusal with no diagnostic, as the emulator does. The file also holds how the emulator refuses a stack
 * operation naming a role CloudFormation cannot assume, and which roles a resource's properties hand to its service,
 * which the stack's caller passes. A missing or malformed file is a build defect, so loading fails.
 */
public final class CfnHandlerRefusals {

    static final String RESOURCE_NAME = "aws/cfn-handler-refusals.json";

    /** The SDK's name of a service and the shape of its diagnostic. */
    private record Named(String name, String shape) {
    }

    /** A shape's wording, the call's operation it needs where it names one, and the one class it is worded for. */
    private record Shape(String template, boolean needsOperation, String onlyClass) {
    }

    /** What AWS was recorded reporting a service's refused call with; a null spelling where it names no action. */
    private record Observed(int status, String shape, String spelling) {
    }

    private record ErrorClass(String name, List<String> fragments) {
    }

    private record RequestIds(String one, String extended, List<String> extendedServices, List<String> shortServices,
                              int shortCharacters, int extendedCharacters) {
    }

    private record Tagging(String errorClass, String message, List<String> operationPrefixes,
                           List<String> writingVerbs, String verbObject) {
    }

    private record Unassumable(String message, String code, int status, Map<String, String> members) {
    }

    /**
     * The roles a resource's properties hand to its service ({@code passed_roles}): a property whose name, less the
     * first of {@code suffixes} it ends in, ends in {@code stem} and whose value is the ARN of a resource of
     * {@code roleType} of {@code roleVendor}, from {@code fromDepth} down to {@code maxDepth}; {@code action} is
     * decided on each, as the stack's caller alone where {@code asCaller}, before a call of {@code handlers}, and a
     * refusal carries {@code code}.
     */
    private record PassRole(String action, List<String> suffixes, String stem, int fromDepth, int maxDepth,
                            String roleVendor, String roleType, boolean asCaller, Set<Handler> handlers,
                            String code) {
    }

    private record Table(String sessionName, int unauthorizedStatus, String unauthorizedCode,
                         Map<String, Observed> observed, Map<String, Named> services, Map<String, Named> sharedNames,
                         Map<String, String> providerShapes, Map<String, String> providerNames,
                         Map<String, Shape> shapes, RequestIds requestIds, int retriedAttempts, int singleAttempt,
                         List<String> retriedClasses, List<ErrorClass> errorClasses, String defaultClass,
                         String envelope, String quoted, Tagging tagging, Unassumable unassumableRole,
                         PassRole passRole, Map<String, Set<String>> ownWords) {
    }

    private static final class Holder {
        static final Table TABLE = VendoredResources.read(RESOURCE_NAME, "CloudFormation handler refusals",
                CfnHandlerRefusals::vendored);
    }

    private CfnHandlerRefusals() {
    }

    /** The role session a stack's handlers make their calls under, which a refusal names the caller by. */
    public static String sessionName() {
        return Holder.TABLE.sessionName();
    }

    /**
     * What a stack operation naming the role {@code roleArn}, which CloudFormation cannot assume, is refused with, as
     * AWS's emulator answers it ({@code refuse_unassumable_role}).
     */
    public static AwsException unassumableRole(String roleArn) {
        Unassumable refusal = Holder.TABLE.unassumableRole();
        return new AwsException(refusal.code(), worded(refusal.message(), Map.of("role_arn", roleArn)),
                refusal.status());
    }

    /**
     * The member of {@code operation}'s request naming a role the operation is refused for when CloudFormation cannot
     * assume it ({@link #unassumableRole}), as AWS's emulator's handler of the operation refuses it; empty for an
     * operation that refuses none.
     */
    public static Optional<String> unassumableRoleMember(String operation) {
        return Optional.ofNullable(Holder.TABLE.unassumableRole().members().get(operation));
    }

    /** The action deciding a role a resource's properties hand to its service ({@code PASS_ROLE}). */
    public static String passRoleAction() {
        return Holder.TABLE.passRole().action();
    }

    /**
     * Whether the roles a resource's properties name are decided before a call of {@code handler}, the stack's
     * operation acting as its caller where {@code asCaller} and as a role otherwise: AWS's emulator decides them as
     * the caller alone ({@code principal_of}).
     */
    public static boolean passesRoles(Handler handler, boolean asCaller) {
        PassRole rule = Holder.TABLE.passRole();
        return rule.handlers().contains(handler) && (asCaller || !rule.asCaller());
    }

    /** The roles {@code properties} hand to the resource's service, as AWS's emulator reads them. */
    public static List<String> passedRoles(JsonNode properties) {
        PassRole rule = Holder.TABLE.passRole();
        List<String> found = new ArrayList<>();
        collectRoles(rule, properties, rule.fromDepth(), found);
        return List.copyOf(found);
    }

    private static void collectRoles(PassRole rule, JsonNode value, int depth, List<String> found) {
        if (value == null || depth > rule.maxDepth()) {
            return;
        }
        if (value.isObject()) {
            for (Map.Entry<String, JsonNode> member : value.properties()) {
                JsonNode held = member.getValue();
                if (held.isString() && namesARole(rule, member.getKey())
                        && RequestResources.isOfType(rule.roleVendor(), rule.roleType(), held.stringValue())
                        && !found.contains(held.stringValue())) {
                    found.add(held.stringValue());
                }
                collectRoles(rule, held, depth + 1, found);
            }
        } else if (value.isArray()) {
            for (JsonNode item : value) {
                collectRoles(rule, item, depth + 1, found);
            }
        }
    }

    private static boolean namesARole(PassRole rule, String name) {
        String stem = name;
        for (String suffix : rule.suffixes()) {
            if (name.endsWith(suffix)) {
                stem = name.substring(0, name.length() - suffix.length());
                break;
            }
        }
        return stem.endsWith(rule.stem());
    }

    /**
     * The reason CloudFormation records for a resource of {@code typeName} whose properties hand its service a role
     * the stack's caller may not pass, refused with {@code message}: the refusal quoted as it reads, with no call's
     * diagnostic, under the class of the code the emulator refuses it with; or the refusal alone for a type
     * CloudFormation reports in its own words, unless its provider still quotes that code ({@code ownWords}).
     */
    public static String passRoleReason(String typeName, String message) {
        Table table = Holder.TABLE;
        String code = table.passRole().code();
        Set<String> quotedCodes = table.ownWords().get(typeName);
        if (quotedCodes != null && !quotedCodes.contains(code)) {
            return message;
        }
        return worded(table.envelope(), Map.of("quoted", quoted(table, message), "token",
                UUID.randomUUID().toString(), "class", errorClass(table, code)));
    }

    /**
     * The reason CloudFormation records for a resource whose handler's call {@code operation} was refused with
     * {@code message}, a call of the service signed as the first of {@code signingNames} the table names (the names a
     * request authorized under the call's namespace is signed as, the namespace first). The status is the one AWS was
     * recorded reporting the service's refusal with, and otherwise the one the emulator reports every refusal with.
     */
    public static String reason(List<String> signingNames, String operation, String message) {
        Table table = Holder.TABLE;
        String signingName = signingNames.stream().filter(name -> known(table, name, operation)).findFirst()
                .orElse(null);
        Optional<Named> named = signingName == null ? Optional.empty() : named(table, signingName, operation);
        Observed observed = named.map(found -> table.observed().get(found.name())).orElse(null);
        String worded = observed == null || observed.spelling() == null ? message
                : AccessDeniedMessages.withAction(message, action -> spelled(observed.spelling(), action));
        String code = table.unauthorizedCode();
        String diagnosed = named.flatMap(found -> diagnostic(table, signingName, operation, found, observed, code))
                .map(diagnostic -> worded + " " + diagnostic).orElse(worded);
        String quoted = quoted(table, diagnosed);
        boolean tagging = appliesTags(table.tagging(), operation);
        String handlerClass = tagging ? table.tagging().errorClass() : errorClass(table, code);
        String reported = tagging ? quoted(table, worded(table.tagging().message(), Map.of("message", quoted)))
                : quoted;
        return worded(table.envelope(), Map.of("quoted", reported, "token", UUID.randomUUID().toString(),
                "class", handlerClass));
    }

    private static boolean known(Table table, String signingName, String operation) {
        return table.services().containsKey(signingName)
                || table.sharedNames().containsKey(signingName + ":" + operation);
    }

    /** The SDK's name of the service and the shape of its diagnostic, as the provider making the call words them. */
    private static Optional<Named> named(Table table, String signingName, String operation) {
        String call = signingName + ":" + operation;
        Named named = table.services().getOrDefault(signingName, table.sharedNames().get(call));
        if (named == null) {
            return Optional.empty();
        }
        return Optional.of(new Named(table.providerNames().getOrDefault(call, named.name()),
                table.providerShapes().getOrDefault(call, named.shape())));
    }

    private static Optional<String> diagnostic(Table table, String signingName, String operation, Named named,
                                               Observed observed, String code) {
        Shape shape = table.shapes().get(observed == null ? named.shape() : observed.shape());
        if (shape.needsOperation() && operation == null
                || shape.onlyClass() != null && !shape.onlyClass().equals(errorClass(table, code))) {
            return Optional.empty();
        }
        int status = observed == null ? table.unauthorizedStatus() : observed.status();
        Map<String, String> values = new HashMap<>();
        values.put("service", named.name());
        values.put("status", Integer.toString(status));
        values.put("operation", operation);
        values.put("code", code);
        values.put("ids", requestIds(table.requestIds(), signingName));
        values.put("attempts", Integer.toString(table.retriedClasses().contains(errorClass(table, code))
                ? table.retriedAttempts() : table.singleAttempt()));
        values.put("envelope", worded(table.shapes().get("envelope").template(), values));
        return Optional.of(worded(shape.template(), values));
    }

    private static String requestIds(RequestIds ids, String signingName) {
        if (!ids.extendedServices().contains(signingName)) {
            return worded(ids.one(), Map.of("request_id", UUID.randomUUID().toString()));
        }
        String requestId = ids.shortServices().contains(signingName)
                ? digits(ids.shortCharacters()).toUpperCase(Locale.ROOT) : UUID.randomUUID().toString();
        return worded(ids.extended(), Map.of("request_id", requestId, "extended", digits(ids.extendedCharacters())));
    }

    private static String digits(int count) {
        byte[] random = new byte[(count + 1) / 2];
        ThreadLocalRandom.current().nextBytes(random);
        return HexFormat.of().formatHex(random).substring(0, count);
    }

    /** The class a refusal answered with {@code code} falls in: the first naming a fragment of it. */
    private static String errorClass(Table table, String code) {
        return table.errorClasses().stream()
                .filter(errorClass -> errorClass.fragments().stream().anyMatch(code::contains))
                .map(ErrorClass::name).findFirst().orElse(table.defaultClass());
    }

    /** Whether {@code operation} writes tags, the call a refusal of which the handler reports as its own class. */
    private static boolean appliesTags(Tagging tagging, String operation) {
        for (String prefix : tagging.operationPrefixes()) {
            if (operation.startsWith(prefix) && operation.length() > prefix.length()
                    && Character.isUpperCase(operation.charAt(prefix.length()))) {
                return true;
            }
        }
        return tagging.writingVerbs().stream()
                .anyMatch(verb -> operation.startsWith(verb + tagging.verbObject()));
    }

    private static String spelled(String spelling, String action) {
        int colon = action.indexOf(':');
        return switch (spelling) {
            case "upper" -> action.substring(0, colon).toUpperCase(Locale.ROOT) + action.substring(colon);
            case "lower" -> action.toLowerCase(Locale.ROOT);
            default -> action;
        };
    }

    private static String quoted(Table table, String message) {
        return worded(table.quoted(), Map.of("message", message));
    }

    private static String worded(String template, Map<String, String> values) {
        return VendoredResources.worded(RESOURCE_NAME, template, values);
    }

    static Table vendored(InputStream in) {
        JsonNode root = JacksonConfig.jsonMapper().readTree(in);
        Map<String, Shape> shapes = new HashMap<>();
        for (Map.Entry<String, JsonNode> shape : object(root, "shapes").properties()) {
            JsonNode entry = shape.getValue();
            shapes.put(shape.getKey(), new Shape(text(entry, "template"), entry.path("needsOperation").asBoolean(false),
                    entry.has("onlyClass") ? text(entry, "onlyClass") : null));
        }
        if (!shapes.containsKey("envelope")) {
            throw malformed("no envelope shape");
        }
        Map<String, Observed> observed = new HashMap<>();
        for (Map.Entry<String, JsonNode> service : object(root, "observed").properties()) {
            JsonNode entry = service.getValue();
            observed.put(service.getKey(), new Observed(number(entry, "status"), shape(shapes, text(entry, "shape")),
                    entry.has("spelling") ? text(entry, "spelling") : null));
        }
        Map<String, Named> services = new HashMap<>();
        for (Map.Entry<String, JsonNode> service : object(root, "services").properties()) {
            services.put(service.getKey(), new Named(text(service.getValue(), "name"),
                    shape(shapes, text(service.getValue(), "shape"))));
        }
        Map<String, Named> sharedNames = new HashMap<>();
        for (JsonNode row : array(root, "sharedNames")) {
            sharedNames.put(call(row), new Named(text(row, "name"), shape(shapes, text(row, "shape"))));
        }
        Map<String, String> providerShapes = new HashMap<>();
        for (JsonNode row : array(root, "providerShapes")) {
            providerShapes.put(call(row), shape(shapes, text(row, "shape")));
        }
        Map<String, String> providerNames = new HashMap<>();
        for (JsonNode row : array(root, "providerNames")) {
            providerNames.put(call(row), text(row, "name"));
        }
        JsonNode ids = object(root, "requestIds");
        JsonNode attempts = object(root, "attempts");
        List<ErrorClass> errorClasses = new ArrayList<>();
        for (JsonNode row : array(root, "handlerErrorClasses")) {
            errorClasses.add(new ErrorClass(text(row, "class"), texts(row, "fragments")));
        }
        JsonNode unauthorized = object(root, "unauthorized");
        JsonNode report = object(root, "report");
        JsonNode tagging = object(root, "tagging");
        JsonNode unassumable = object(root, "unassumableRole");
        Map<String, String> roleMembers = new HashMap<>();
        for (Map.Entry<String, JsonNode> member : object(unassumable, "members").properties()) {
            roleMembers.put(member.getKey(), text(unassumable.path("members"), member.getKey()));
        }
        JsonNode passRole = object(root, "passRole");
        JsonNode roleArn = object(passRole, "roleArn");
        Map<String, Set<String>> ownWords = new HashMap<>();
        for (Map.Entry<String, JsonNode> type : object(root, "ownWords").properties()) {
            ownWords.put(type.getKey(), Set.copyOf(texts(root.path("ownWords"), type.getKey())));
        }
        return new Table(text(root, "sessionName"), number(unauthorized, "status"), text(unauthorized, "code"),
                Map.copyOf(observed), Map.copyOf(services), Map.copyOf(sharedNames), Map.copyOf(providerShapes),
                Map.copyOf(providerNames), Map.copyOf(shapes),
                new RequestIds(text(ids, "one"), text(ids, "extended"), texts(ids, "extendedServices"),
                        texts(ids, "shortServices"), number(ids, "shortCharacters"),
                        number(ids, "extendedCharacters")),
                number(attempts, "retried"), number(attempts, "single"), texts(attempts, "retriedClasses"),
                List.copyOf(errorClasses), text(root, "defaultClass"), text(report, "envelope"),
                text(report, "quoted"),
                new Tagging(text(tagging, "class"), text(tagging, "message"), texts(tagging, "operationPrefixes"),
                        texts(tagging, "writingVerbs"), text(tagging, "verbObject")),
                new Unassumable(text(unassumable, "message"), text(unassumable, "code"),
                        number(unassumable, "status"), Map.copyOf(roleMembers)),
                new PassRole(text(passRole, "action"), texts(passRole, "suffixes"), text(passRole, "stem"),
                        number(passRole, "fromDepth"), number(passRole, "maxDepth"), text(roleArn, "vendor"),
                        text(roleArn, "type"), flag(passRole, "asCaller"), handlers(passRole, "handlers"),
                        text(passRole, "code")),
                Map.copyOf(ownWords));
    }

    private static Set<Handler> handlers(JsonNode node, String field) {
        Set<Handler> found = new HashSet<>();
        for (String name : texts(node, field)) {
            found.add(Arrays.stream(Handler.values())
                    .filter(handler -> handler.name().toLowerCase(Locale.ROOT).equals(name)).findFirst()
                    .orElseThrow(() -> malformed("the handler " + name + " no resource type has")));
        }
        return Set.copyOf(found);
    }

    private static boolean flag(JsonNode node, String field) {
        return VendoredResources.flag(RESOURCE_NAME, node, field);
    }

    private static String call(JsonNode row) {
        return text(row, "signingName") + ":" + text(row, "operation");
    }

    private static String shape(Map<String, Shape> shapes, String name) {
        if (!shapes.containsKey(name) || "envelope".equals(name)) {
            throw malformed("the unworded shape " + name);
        }
        return name;
    }

    private static JsonNode object(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isObject()) {
            throw malformed("no " + field);
        }
        return value;
    }

    private static JsonNode array(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isArray()) {
            throw malformed("no " + field);
        }
        return value;
    }

    private static String text(JsonNode node, String field) {
        return VendoredResources.text(RESOURCE_NAME, node, field);
    }

    private static List<String> texts(JsonNode node, String field) {
        List<String> found = new ArrayList<>();
        for (JsonNode value : array(node, field)) {
            if (!value.isString()) {
                throw malformed(field + " holding a value that is no text");
            }
            found.add(value.stringValue());
        }
        return List.copyOf(found);
    }

    private static int number(JsonNode node, String field) {
        return VendoredResources.number(RESOURCE_NAME, node, field);
    }

    private static IllegalStateException malformed(String what) {
        return new IllegalStateException(RESOURCE_NAME + " gives " + what);
    }
}
