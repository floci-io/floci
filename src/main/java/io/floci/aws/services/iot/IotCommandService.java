package io.floci.aws.services.iot;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iot.model.IotCommand;
import io.floci.aws.services.iot.model.IotCommandExecution;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.JsonNodeType;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;

import static io.floci.aws.services.iot.IotRequestBody.requireObject;
import static io.floci.aws.services.iot.IotRequestBody.serializationError;
import static io.floci.aws.services.iot.IotRequestBody.text;

/**
 * AWS IoT commands and their executions. Records only: Floci does not publish an execution to the
 * device's MQTT topics or read device responses, so an execution ends by timing out.
 */
@ApplicationScoped
public class IotCommandService {

    static final String CREATED = "CREATED";
    static final String TIMED_OUT = "TIMED_OUT";

    /** The maximum execution timeout, which is also how long a command waits to be removed. */
    private static final Duration MAX_TIMEOUT = Duration.ofHours(12);
    private static final long DEFAULT_TIMEOUT_SECONDS = 10;
    private static final int MAX_PAGE = 100;
    private static final int MAX_PAYLOAD_SIZE = 32 * 1024;
    private static final String DEFAULT_NAMESPACE = "AWS-IoT";
    private static final List<String> NAMESPACES = List.of(DEFAULT_NAMESPACE, "AWS-IoT-FleetWise");
    private static final List<String> STATUSES =
            List.of(CREATED, "IN_PROGRESS", "SUCCEEDED", "FAILED", "REJECTED", TIMED_OUT);
    private static final List<String> SORT_ORDERS = List.of("ASCENDING", "DESCENDING");
    private static final List<String> DEFINITION = List.of("payload", "payloadTemplate", "preprocessor",
            "mandatoryParameters", "roleArn");
    private static final String ID_REGEX = "[a-zA-Z0-9_-]+";
    private static final Pattern ID_PATTERN = Pattern.compile(ID_REGEX);
    private static final Pattern TEXT_PATTERN = Pattern.compile("[^\\p{C}]*");
    private static final DateTimeFormatter FILTER_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm");

    private final StorageBackend<String, IotCommand> commandStore;
    private final StorageBackend<String, IotCommandExecution> executionStore;
    private final IotService iotService;
    private final RegionResolver regionResolver;
    private final Clock clock;
    /** Guards every check-then-write on both stores. */
    private final Object lock = new Object();

    @Inject
    public IotCommandService(StorageFactory storageFactory, IotService iotService, RegionResolver regionResolver) {
        this(storageFactory.create("iot", "iot-commands.json", new TypeReference<Map<String, IotCommand>>() {}),
                storageFactory.create("iot", "iot-command-executions.json",
                        new TypeReference<Map<String, IotCommandExecution>>() {}),
                iotService, regionResolver, Clock.systemUTC());
    }

    IotCommandService(StorageBackend<String, IotCommand> commandStore,
                      StorageBackend<String, IotCommandExecution> executionStore,
                      IotService iotService, RegionResolver regionResolver, Clock clock) {
        this.commandStore = commandStore;
        this.executionStore = executionStore;
        this.iotService = iotService;
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    public IotCommand createCommand(String commandId, JsonNode request, String region) {
        requireObject(request);
        requireId(commandId, "commandId");
        String requestedNamespace = text(request.path("namespace"), "namespace");
        String namespace = requestedNamespace == null ? DEFAULT_NAMESPACE : requestedNamespace;
        oneOf(namespace, "namespace", NAMESPACES);
        String displayName = label(request, "displayName", 64);
        String description = label(request, "description", 2028);
        validateDefinition(request, namespace);
        ObjectNode definition = JsonNodeFactory.instance.objectNode();
        DEFINITION.stream()
                .filter(request::hasNonNull)
                .forEach(member -> definition.set(member, request.get(member)));
        synchronized (lock) {
            if (findCommand(commandId, region).isPresent()) {
                throw conflict("Command " + commandId + " already exists");
            }
            Instant now = clock.instant();
            IotCommand command = new IotCommand();
            command.setCommandId(commandId);
            command.setCommandArn(regionResolver.buildArn("iot", region, "command/" + commandId));
            command.setNamespace(namespace);
            command.setDisplayName(displayName);
            command.setDescription(description);
            command.setDefinition(definition);
            command.setCreatedAt(now);
            command.setLastUpdatedAt(now);
            commandStore.put(commandKey(region, commandId), command);
            return command;
        }
    }

    public IotCommand getCommand(String commandId, String region) {
        requireId(commandId, "commandId");
        return findCommand(commandId, region).orElseThrow(() -> notFound("Command " + commandId + " cannot be found."));
    }

    /** Newest first unless ASCENDING. Commands pending deletion are not listed. */
    public PaginatedResult<IotCommand> listCommands(String namespace, String parameterName, String sortOrder,
                                                    Integer maxResults, String nextToken, String region) {
        if (namespace != null) {
            oneOf(namespace, "namespace", NAMESPACES);
        }
        if (sortOrder != null) {
            oneOf(sortOrder, "sortOrder", SORT_ORDERS);
        }
        String prefix = commandKey(region, "");
        List<IotCommand> commands = commandStore.scan(key -> key.startsWith(prefix)).stream()
                .filter(command -> command.getDeletesAt() == null)
                .filter(command -> namespace == null || namespace.equals(command.getNamespace()))
                .filter(command -> parameterName == null || declaresParameter(command, parameterName))
                .toList();
        return paginate(commands, command -> IotSortKeys.byTime(command.getCreatedAt(), command.getCommandId(), "ASCENDING".equals(sortOrder)),
                maxResults, nextToken);
    }

    public IotCommand updateCommand(String commandId, JsonNode request, String region) {
        requireObject(request);
        String displayName = label(request, "displayName", 64);
        String description = label(request, "description", 2028);
        JsonNode deprecated = request.path("deprecated");
        if (!deprecated.isMissingNode() && !deprecated.isNull() && !deprecated.isBoolean()) {
            throw serializationError("deprecated", JsonNodeType.BOOLEAN);
        }
        synchronized (lock) {
            IotCommand command = getCommand(commandId, region);
            if (command.getDeletesAt() != null) {
                throw conflict("Failed to update command " + commandId + " as it's pending deletion.");
            }
            Instant now = clock.instant();
            if (displayName != null) {
                command.setDisplayName(displayName);
            }
            if (description != null) {
                command.setDescription(description);
            }
            if (deprecated.isBoolean() && deprecated.booleanValue(false) != command.isDeprecated()) {
                command.setDeprecated(!command.isDeprecated());
                command.setDeprecatedAt(command.isDeprecated() ? now : null);
            }
            command.setLastUpdatedAt(now);
            commandStore.put(commandKey(region, commandId), command);
            return command;
        }
    }

    /**
     * Removes a command deprecated for at least the maximum timeout at once (204). Any other is deprecated
     * and marked pending deletion (202), and disappears when that time has passed. A missing command answers 204,
     * as the operation models no not-found error.
     */
    public int deleteCommand(String commandId, String region) {
        requireId(commandId, "commandId");
        synchronized (lock) {
            Optional<IotCommand> found = findCommand(commandId, region);
            if (found.isEmpty()) {
                return 204;
            }
            IotCommand command = found.get();
            Instant now = clock.instant();
            Instant since = command.getDeprecatedAt() != null ? command.getDeprecatedAt() : now;
            Instant deletesAt = since.plus(MAX_TIMEOUT);
            if (!deletesAt.isAfter(now)) {
                commandStore.delete(commandKey(region, commandId));
                return 204;
            }
            if (command.getDeletesAt() == null) {
                command.setDeletesAt(deletesAt);
                command.setDeprecated(true);
                command.setDeprecatedAt(since);
                command.setLastUpdatedAt(now);
                commandStore.put(commandKey(region, commandId), command);
            }
            return 202;
        }
    }

    public String startCommandExecution(JsonNode request, String accountId, String region) {
        requireObject(request);
        String targetArn = text(request.path("targetArn"), "targetArn");
        String commandArn = text(request.path("commandArn"), "commandArn");
        String clientToken = text(request.path("clientToken"), "clientToken");
        if (targetArn == null || commandArn == null) {
            throw invalid("targetArn and commandArn are required");
        }
        long timeout = timeoutSeconds(request.path("executionTimeoutSeconds"));
        ObjectNode compared = (ObjectNode) request.deepCopy();
        compared.remove("clientToken");
        synchronized (lock) {
            if (clientToken != null) {
                Optional<IotCommandExecution> earlier = executions(region).stream()
                        .filter(execution -> clientToken.equals(execution.clientToken()))
                        .findFirst();
                if (earlier.isPresent()) {
                    if (!compared.equals(earlier.get().request())) {
                        throw conflict("clientToken was already used with different parameters");
                    }
                    return earlier.get().executionId();
                }
            }
            IotCommand command = commandByArn(commandArn, region);
            if (command.isDeprecated() || command.getDeletesAt() != null) {
                throw invalid("The command " + command.getCommandId() + " has been deprecated.");
            }
            requireTarget(targetArn, accountId, region);
            if (isStatic(command) && request.hasNonNull("parameters")) {
                throw invalid("The parameters option is unsupported for commands with static payloads.");
            }
            IotCommandExecution execution = new IotCommandExecution(UUID.randomUUID().toString(), commandArn,
                    command.getNamespace(), targetArn, parameters(command, request.path("parameters")), timeout,
                    clock.instant(), clientToken, compared);
            executionStore.put(executionKey(region, execution.executionId()), execution);
            return execution.executionId();
        }
    }

    public IotCommandExecution getCommandExecution(String executionId, String targetArn, String region) {
        requireId(executionId, "executionId");
        if (targetArn == null) {
            throw invalid("targetArn is required");
        }
        return executionStore.get(executionKey(region, executionId))
                .filter(execution -> execution.targetArn().equals(targetArn))
                .orElseThrow(() -> notFound("Command execution " + executionId + " cannot be found."));
    }

    /** Newest first unless ASCENDING. No device reports a start, so startedTimeFilter reads the creation time. */
    public PaginatedResult<IotCommandExecution> listCommandExecutions(JsonNode request, Integer maxResults,
                                                                      String nextToken, String region) {
        requireObject(request);
        String namespace = optionalOneOf(request, "namespace", NAMESPACES);
        String status = optionalOneOf(request, "status", STATUSES);
        String sortOrder = optionalOneOf(request, "sortOrder", SORT_ORDERS);
        String targetArn = text(request.path("targetArn"), "targetArn");
        String commandArn = text(request.path("commandArn"), "commandArn");
        if (targetArn != null && commandArn != null) {
            throw bothProvided("targetArn", "commandArn");
        }
        TimeRange started = timeRange(request.path("startedTimeFilter"), "startedTimeFilter");
        TimeRange completed = timeRange(request.path("completedTimeFilter"), "completedTimeFilter");
        if (started != null && completed != null) {
            throw bothProvided("startedTimeFilter", "completedTimeFilter");
        }
        if (started == null && completed == null) {
            throw invalid("No 'startedTimeFilter' or 'completedTimeFilter' parameter value was provided. "
                    + "At least one valid parameter is expected.");
        }
        if (commandArn != null) {
            String commandId = commandId(commandArn);
            if (findCommand(commandId, region).filter(command -> command.getCommandArn().equals(commandArn))
                    .isEmpty()) {
                throw notFound("Command " + commandId + " cannot be found.");
            }
        }
        List<IotCommandExecution> matching = executions(region).stream()
                .filter(execution -> namespace == null || namespace.equals(execution.namespace()))
                .filter(execution -> status == null || status.equals(status(execution)))
                .filter(execution -> targetArn == null || targetArn.equals(execution.targetArn()))
                .filter(execution -> commandArn == null || commandArn.equals(execution.commandArn()))
                .filter(execution -> started == null || started.contains(execution.createdAt()))
                // Only a device report completes an execution, and none arrives here.
                .filter(execution -> completed == null)
                .toList();
        return paginate(matching, execution -> IotSortKeys.byTime(execution.createdAt(), execution.executionId(), "ASCENDING".equals(sortOrder)),
                maxResults, nextToken);
    }

    /**
     * AWS deletes only an execution its device has ended: one still waiting, or timed out without a
     * report, is refused. No device reports here, so every stored execution is. A missing one succeeds.
     */
    public void deleteCommandExecution(String executionId, String targetArn, String region) {
        requireId(executionId, "executionId");
        if (targetArn == null) {
            throw invalid("targetArn is required");
        }
        synchronized (lock) {
            boolean stored = executionStore.get(executionKey(region, executionId))
                    .filter(execution -> execution.targetArn().equals(targetArn))
                    .isPresent();
            if (stored) {
                throw invalid("Failed to delete command execution as it hasn't become terminal.");
            }
        }
    }

    String status(IotCommandExecution execution) {
        return timedOutAt(execution).isPresent() ? TIMED_OUT : CREATED;
    }

    /** When the execution timed out, empty while it is still within its timeout. */
    Optional<Instant> timedOutAt(IotCommandExecution execution) {
        Instant deadline = execution.createdAt().plusSeconds(execution.executionTimeoutSeconds());
        return deadline.isAfter(clock.instant()) ? Optional.empty() : Optional.of(deadline);
    }

    private List<IotCommandExecution> executions(String region) {
        String prefix = executionKey(region, "");
        return executionStore.scan(key -> key.startsWith(prefix));
    }

    /** A command whose scheduled deletion is due is removed on the way. */
    private Optional<IotCommand> findCommand(String commandId, String region) {
        String key = commandKey(region, commandId);
        // Locked, so a command created again under this id cannot be taken for the expired one and removed.
        synchronized (lock) {
            Optional<IotCommand> command = commandStore.get(key);
            if (command.isPresent() && command.get().getDeletesAt() != null
                    && !command.get().getDeletesAt().isAfter(clock.instant())) {
                commandStore.delete(key);
                return Optional.empty();
            }
            return command;
        }
    }

    private IotCommand commandByArn(String commandArn, String region) {
        String commandId = commandId(commandArn);
        return findCommand(commandId, region)
                .filter(command -> command.getCommandArn().equals(commandArn))
                .orElseThrow(() -> invalid("The command " + commandId + " was not found."));
    }

    private static String commandId(String commandArn) {
        if (!AwsArnUtils.isArn(commandArn) || !AwsArnUtils.parse(commandArn).resource().startsWith("command/")) {
            throw invalid("Invalid commandArn: " + commandArn);
        }
        return AwsArnUtils.parse(commandArn).resource().substring("command/".length());
    }

    private static boolean isStatic(IotCommand command) {
        return command.getDefinition().has("payload") && !command.getDefinition().has("payloadTemplate");
    }

    /** A target is a registered thing, or any MQTT client id, of the caller's account and region. */
    private void requireTarget(String targetArn, String accountId, String region) {
        if (!AwsArnUtils.isArn(targetArn)) {
            throw unsupportedTarget(targetArn);
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(targetArn);
        if (!"iot".equals(arn.service()) || !region.equals(arn.region()) || !accountId.equals(arn.accountId())) {
            throw unsupportedTarget(targetArn);
        }
        if (arn.resource().startsWith("thing/")) {
            iotService.describeThing(arn.resource().substring("thing/".length()), region);
        } else if (!arn.resource().startsWith("client/") || arn.resource().length() == "client/".length()) {
            throw unsupportedTarget(targetArn);
        }
    }

    /** The request's parameters over the command's defaults; every declared parameter needs one of the two. */
    private static ObjectNode parameters(IotCommand command, JsonNode requested) {
        if (!requested.isMissingNode() && !requested.isNull() && !requested.isObject()) {
            throw serializationError("parameters", JsonNodeType.OBJECT);
        }
        ObjectNode parameters = JsonNodeFactory.instance.objectNode();
        for (JsonNode declared : command.getDefinition().path("mandatoryParameters")) {
            String name = declared.path("name").stringValue(null);
            if (declared.hasNonNull("defaultValue")) {
                parameters.set(name, declared.get("defaultValue"));
            } else if (declared.hasNonNull("value")) {
                parameters.set(name, declared.get("value"));
            } else if (!requested.hasNonNull(name)) {
                throw invalid("A value is required for parameter " + name);
            }
        }
        if (requested.isObject()) {
            requested.properties().forEach(entry -> parameters.set(entry.getKey(), entry.getValue()));
        }
        return parameters;
    }

    private static void validateDefinition(JsonNode request, String namespace) {
        JsonNode payload = request.path("payload");
        String content = text(payload.path("content"), "payload.content");
        if (content != null) {
            byte[] decoded;
            try {
                decoded = Base64.getDecoder().decode(content);
            } catch (IllegalArgumentException e) {
                throw invalid("payload.content must be base64");
            }
            if (decoded.length > MAX_PAYLOAD_SIZE) {
                throw invalid("payload.content cannot exceed 32 KB");
            }
        }
        String template = text(request.path("payloadTemplate"), "payloadTemplate");
        if (template != null && template.length() > MAX_PAYLOAD_SIZE) {
            throw invalid("payloadTemplate cannot exceed " + MAX_PAYLOAD_SIZE + " characters");
        }
        if (DEFAULT_NAMESPACE.equals(namespace)) {
            if (!payload.isObject() && template == null) {
                throw invalid("A payload or payloadTemplate is required in the " + DEFAULT_NAMESPACE + " namespace");
            }
            if (request.hasNonNull("roleArn")) {
                throw invalid("roleArn is not supported in the " + DEFAULT_NAMESPACE + " namespace");
            }
        }
        JsonNode declared = request.path("mandatoryParameters");
        if (!declared.isMissingNode() && !declared.isNull()) {
            if (!declared.isArray()) {
                throw serializationError("mandatoryParameters", JsonNodeType.ARRAY);
            }
            if (declared.isEmpty()) {
                throw violation("Value '[]' at 'mandatoryParameters' failed to satisfy constraint: "
                        + "Member must have length greater than or equal to 1");
            }
            for (JsonNode parameter : declared) {
                if (!parameter.path("name").isString()) {
                    throw invalid("Every mandatory parameter needs a name");
                }
            }
        }
    }

    private static boolean declaresParameter(IotCommand command, String name) {
        for (JsonNode parameter : command.getDefinition().path("mandatoryParameters")) {
            if (name.equals(parameter.path("name").stringValue(null))) {
                return true;
            }
        }
        return false;
    }

    private static long timeoutSeconds(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return DEFAULT_TIMEOUT_SECONDS;
        }
        if (!node.isIntegralNumber()) {
            throw serializationError("executionTimeoutSeconds", JsonNodeType.NUMBER);
        }
        long seconds = node.longValue(0);
        if (seconds < 1 || seconds > MAX_TIMEOUT.toSeconds()) {
            throw invalid("executionTimeoutSeconds must be between 1 and " + MAX_TIMEOUT.toSeconds());
        }
        return seconds;
    }

    private record TimeRange(Instant after, Instant before) {
        boolean contains(Instant instant) {
            return (after == null || !instant.isBefore(after)) && (before == null || instant.isBefore(before));
        }
    }

    private static TimeRange timeRange(JsonNode filter, String member) {
        if (filter.isMissingNode() || filter.isNull()) {
            return null;
        }
        if (!filter.isObject()) {
            throw serializationError(member, JsonNodeType.OBJECT);
        }
        return new TimeRange(time(filter.path("after"), member + ".after"),
                time(filter.path("before"), member + ".before"));
    }

    private static Instant time(JsonNode node, String member) {
        String value = text(node, member);
        if (value == null) {
            return null;
        }
        try {
            return LocalDateTime.parse(value, FILTER_TIME).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException e) {
            throw invalid(member + " must have the format yyyy-MM-dd'T'HH:mm");
        }
    }

    private static <T> PaginatedResult<T> paginate(List<T> items, Function<T, String> sortKey, Integer maxResults,
                                                   String nextToken) {
        if (maxResults != null && (maxResults < 1 || maxResults > MAX_PAGE)) {
            throw invalid("maxResults must be between 1 and " + MAX_PAGE);
        }
        return Pagination.paginate(items, sortKey, maxResults == null ? MAX_PAGE : maxResults, nextToken,
                "iot-commands", token -> invalid("Next token is invalid."));
    }

    private static String label(JsonNode request, String member, int max) {
        String value = text(request.path(member), member);
        if (value != null && (value.length() > max || !TEXT_PATTERN.matcher(value).matches())) {
            throw invalid(member + " can be at most " + max + " characters without control characters");
        }
        return value;
    }

    private static void requireId(String value, String member) {
        if (value.length() > 64) {
            throw violation(SmithyValidationErrors.lengthOutOfRange(member, value, 1, 64));
        }
        if (!ID_PATTERN.matcher(value).matches()) {
            throw violation(SmithyValidationErrors.pattern(member, value, ID_REGEX));
        }
    }

    private static String optionalOneOf(JsonNode request, String member, List<String> allowed) {
        String value = text(request.path(member), member);
        if (value != null) {
            oneOf(value, member, allowed);
        }
        return value;
    }

    private static void oneOf(String value, String member, List<String> allowed) {
        if (!allowed.contains(value)) {
            throw violation(SmithyValidationErrors.notInEnum(value, member, allowed));
        }
    }

    private static AwsException unsupportedTarget(String targetArn) {
        return invalid("Invalid target arn " + targetArn + " not supported as a target");
    }

    private static AwsException bothProvided(String first, String second) {
        return invalid("Both '" + first + "' and '" + second
                + "' parameter values were provided. Only one valid parameter value is accepted.");
    }

    private static AwsException violation(String violation) {
        return SmithyValidationErrors.exception("ValidationException", violation);
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private static AwsException notFound(String message) {
        return new AwsException("ResourceNotFoundException", message, 404);
    }

    private static AwsException conflict(String message) {
        return new AwsException("ConflictException", message, 409);
    }

    private static String commandKey(String region, String commandId) {
        return "command:" + region + ":" + commandId;
    }

    private static String executionKey(String region, String executionId) {
        return "command-execution:" + region + ":" + executionId;
    }
}
