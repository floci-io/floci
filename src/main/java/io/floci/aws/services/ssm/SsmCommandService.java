package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ssm.model.Command;
import io.floci.aws.services.ssm.model.CommandInvocation;
import io.floci.aws.services.ssm.model.InstanceInformation;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Handles SSM agent registration and command execution lifecycle:
 * - UpdateInstanceInformation (agent side, via AmazonSSM target)
 * - SendCommand / GetCommandInvocation / ListCommands / ListCommandInvocations / CancelCommand (public API)
 * - GetMessages / AcknowledgeMessage / SendReply / FailMessage / DeleteMessage (ec2messages, agent side)
 */
@ApplicationScoped
public class SsmCommandService implements Resettable {

    private static final Logger LOG = Logger.getLogger(SsmCommandService.class);
    private static final int MIN_TIMEOUT_SECONDS = 30;
    private static final int MAX_TIMEOUT_SECONDS = 2_592_000;
    private static final int MAX_INSTANCE_IDS = 50;
    private static final int DEFAULT_SHELL_EXECUTION_TIMEOUT_SECONDS = 3600;
    private static final int MAX_SHELL_EXECUTION_TIMEOUT_SECONDS = 172800;
    static final int MAX_STDOUT_CHARS = 24000;
    static final int MAX_STDERR_CHARS = 8000;

    private final StorageBackend<String, InstanceInformation> instanceStore;
    private final StorageBackend<String, Command> commandStore;
    private final StorageBackend<String, CommandInvocation> invocationStore;
    private final ObjectMapper objectMapper;
    private final RegionResolver regionResolver;
    private final SsmDirectCommandExecutor directCommandExecutor;
    private final ExecutorService directExecutionExecutor;

    // In-memory queues are owned by the issuing account, region and instance. Lost on restart.
    private final ConcurrentHashMap<MessageOwner, Queue<PendingMessage>> messageQueues = new ConcurrentHashMap<>();
    // Message correlations retain the same owner through every agent operation.
    private final ConcurrentHashMap<String, MessageCorrelation> messageIndex = new ConcurrentHashMap<>();

    @Inject
    public SsmCommandService(
            StorageFactory storageFactory,
            ObjectMapper objectMapper,
            RegionResolver regionResolver,
            SsmDirectCommandExecutor directCommandExecutor) {
        this.instanceStore = storageFactory.create("ssm", "ssm-instances.json", new TypeReference<>() {});
        this.commandStore = storageFactory.create("ssm", "ssm-commands.json", new TypeReference<>() {});
        this.invocationStore = storageFactory.create("ssm", "ssm-invocations.json", new TypeReference<>() {});
        this.objectMapper = objectMapper;
        this.regionResolver = regionResolver;
        this.directCommandExecutor = directCommandExecutor;
        // Each direct execution blocks for the whole container exec, up to its execution budget, so every
        // target gets its own virtual thread instead of a platform thread.
        this.directExecutionExecutor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("floci-ssm-direct-execution").factory());
    }

    @PreDestroy
    void stop() {
        directExecutionExecutor.shutdownNow();
    }

    public void clear() {
        messageQueues.clear();
        messageIndex.clear();
    }

    // ── Agent registration ──────────────────────────────────────────────────

    public void updateInstanceInformation(JsonNode request, String region) {
        String instanceId = JsonNodes.asText(request.path("InstanceId"), "");
        if (instanceId.isEmpty()) {
            // Some older agent versions don't send InstanceId; fall back to a generated key
            instanceId = "mi-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
        }

        InstanceInformation info = instanceStore.get(instanceKey(region, instanceId))
                .orElse(new InstanceInformation());

        info.setInstanceId(instanceId);
        info.setAgentName(JsonNodes.asText(request.path("AgentName"), "amazon-ssm-agent"));
        info.setAgentVersion(JsonNodes.asText(request.path("AgentVersion"), "3.0.0.0"));
        info.setPingStatus("Online");
        info.setLastPingDateTime(Instant.now());
        info.setPlatformType(JsonNodes.asText(request.path("PlatformType"), "Linux"));
        info.setPlatformName(JsonNodes.asText(request.path("PlatformName"), ""));
        info.setPlatformVersion(JsonNodes.asText(request.path("PlatformVersion"), ""));
        info.setIpAddress(JsonNodes.asText(request.path("IPAddress"), ""));
        info.setComputerName(JsonNodes.asText(request.path("Hostname"), instanceId));
        info.setRegion(region);

        boolean firstRegistration = info.getRegistrationDate() == null;
        if (firstRegistration) {
            info.setRegistrationDate(Instant.now());
        }

        instanceStore.put(instanceKey(region, instanceId), info);
        LOG.infov("SSM agent registered: instanceId={0} platform={1}/{2}", instanceId, info.getPlatformType(), info.getPlatformName());

        // Registering with SSM does not create an EC2 instance record. Make it obvious when the
        // agent lives in a container Floci did not launch through RunInstances: SendCommand falls
        // back to agent polling and IMDS (169.254.169.254) has nothing to serve for that container.
        if (firstRegistration && !directCommandExecutor.isContainerBacked(instanceId)) {
            LOG.warnv("SSM managed instance {0} is not backed by a running Floci EC2 container. "
                    + "SendCommand will use the agent polling flow and IMDS will not answer for it. "
                    + "To get both, launch the container with EC2 RunInstances before registering its SSM agent.",
                    instanceId);
        }
    }

    public List<InstanceInformation> describeInstanceInformation(String region) {
        String prefix = region + "::";
        return instanceStore.scan(k -> k.startsWith(prefix));
    }

    // ── Public SendCommand API ──────────────────────────────────────────────

    public Command sendCommand(JsonNode request, String region) {
        String documentName = JsonNodes.asText(request.path("DocumentName"));
        if (documentName.isEmpty()) {
            throw new AwsException("InvalidDocument", "DocumentName is required.", 400);
        }

        List<String> instanceIds = new ArrayList<>();
        request.path("InstanceIds").forEach(n -> instanceIds.add(JsonNodes.asText(n)));
        if (instanceIds.isEmpty()) {
            throw new AwsException("InvalidInstanceId", "At least one InstanceId is required.", 400);
        }
        if (instanceIds.size() > MAX_INSTANCE_IDS) {
            throw SmithyValidationErrors.validationException(
                    "Value at 'instanceIds' failed to satisfy constraint: Member must have length less than or equal to " + MAX_INSTANCE_IDS);
        }

        boolean publicShell = "AWS-RunShellScript".equals(documentName);
        Map<String, List<String>> parameters = publicShell
                ? parseShellParameters(request.path("Parameters")) : parseParameters(request.path("Parameters"));
        String comment = JsonNodes.asText(request.path("Comment"), "");
        int timeoutSeconds = SsmJsonDeserialization.optionalInteger(request.path("TimeoutSeconds"), 3600);
        validateTimeoutSeconds(timeoutSeconds);
        int executionTimeoutSeconds = publicShell ? shellExecutionTimeout(parameters) : timeoutSeconds;
        int documentTimeoutDefault = publicShell ? DEFAULT_SHELL_EXECUTION_TIMEOUT_SECONDS : timeoutSeconds;
        String documentVersion = JsonNodes.asText(request.path("DocumentVersion"), "$DEFAULT");
        String outputS3Bucket = JsonNodes.asText(request.path("OutputS3BucketName"), "");
        String outputS3Prefix = JsonNodes.asText(request.path("OutputS3KeyPrefix"), "");

        String commandId = UUID.randomUUID().toString();
        Instant now = Instant.now();
        List<DirectExecutionRequest> directExecutionRequests = new ArrayList<>();

        Command command = new Command();
        command.setCommandId(commandId);
        command.setDocumentName(documentName);
        command.setDocumentVersion(documentVersion);
        command.setComment(comment);
        command.setParameters(parameters);
        command.setInstanceIds(new ArrayList<>(instanceIds));
        command.setRequestedDateTime(now);
        command.setStatus("Pending");
        command.setStatusDetails(statusDetails("Pending"));
        command.setTimeoutSeconds(timeoutSeconds);
        command.setTargetCount(instanceIds.size());
        command.setOutputS3BucketName(outputS3Bucket.isEmpty() ? null : outputS3Bucket);
        command.setOutputS3KeyPrefix(outputS3Prefix.isEmpty() ? null : outputS3Prefix);
        command.setOutputS3Region(region);
        command.setRegion(region);
        command.setExpiresAfter(now.plusSeconds((long) timeoutSeconds
                + (publicShell ? executionTimeoutSeconds : 0)));

        command.setStatus("InProgress");
        command.setStatusDetails(statusDetails("InProgress"));
        commandStore.put(commandKey(region, commandId), command);

        // Create invocations and queue messages or directly execute against Floci EC2 containers.
        for (String instanceId : instanceIds) {
            CommandInvocation inv = new CommandInvocation();
            inv.setCommandId(commandId);
            inv.setInstanceId(instanceId);
            inv.setComment(comment);
            inv.setDocumentName(documentName);
            inv.setDocumentVersion(documentVersion);
            inv.setRequestedDateTime(now);
            inv.setStatus("Pending");
            inv.setStatusDetails(statusDetails("Pending"));
            inv.setRegion(region);

            String callerAccountId = regionResolver != null ? regionResolver.getAccountId() : null;
            if (directCommandExecutor.supports(callerAccountId, instanceId, documentName)) {
                inv.setStatus("InProgress");
                inv.setStatusDetails(statusDetails("InProgress"));
                invocationStore.put(invocationKey(region, commandId, instanceId), inv);
                directExecutionRequests.add(new DirectExecutionRequest(callerAccountId, instanceId, documentName, parameters));
            }
            else {
                invocationStore.put(invocationKey(region, commandId, instanceId), inv);
                queueMessage(commandId, instanceId, documentName, parameters, documentTimeoutDefault, region);
            }
        }

        LOG.infov("SendCommand: commandId={0} document={1} targets={2}", commandId, documentName, instanceIds);
        Command response = copyCommand(command);
        for (DirectExecutionRequest directExecutionRequest : directExecutionRequests) {
            runDirectCommandAsync(
                    directExecutionRequest.accountId(),
                    commandId,
                    directExecutionRequest.instanceId(),
                    directExecutionRequest.documentName(),
                    directExecutionRequest.parameters(),
                    executionTimeoutSeconds,
                    documentTimeoutDefault,
                    region);
        }
        return response;
    }

    private static int shellExecutionTimeout(Map<String, List<String>> parameters) {
        if (!parameters.containsKey("executionTimeout")) {
            return DEFAULT_SHELL_EXECUTION_TIMEOUT_SECONDS;
        }
        List<String> values = parameters.get("executionTimeout");
        if (values.size() != 1 || !values.getFirst().matches("[1-9][0-9]{0,5}")) {
            throw invalidShellParameters();
        }
        int seconds = Integer.parseInt(values.getFirst());
        if (seconds > MAX_SHELL_EXECUTION_TIMEOUT_SECONDS) {
            throw invalidShellParameters();
        }
        return seconds;
    }

    private static Map<String, List<String>> parseShellParameters(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            throw invalidShellParameters();
        }
        if (!node.isObject()) {
            throw invalidShellParameters();
        }
        Map<String, List<String>> parameters = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            if (!field.getValue().isArray()) {
                throw invalidShellParameters();
            }
            List<String> values = new ArrayList<>();
            for (JsonNode value : field.getValue()) {
                if (!value.isString()) {
                    throw invalidShellParameters();
                }
                values.add(value.stringValue(null));
            }
            parameters.put(field.getKey(), values);
        }
        List<String> commands = parameters.get("commands");
        if (commands == null || commands.isEmpty()) {
            throw invalidShellParameters();
        }
        return parameters;
    }

    private static AwsException invalidShellParameters() {
        return new AwsException("InvalidParameters",
                "AWS-RunShellScript requires at least one command and string-list parameters; "
                        + "executionTimeout must contain one integer from 1 to 172800.", 400);
    }

    private static void validateTimeoutSeconds(int timeoutSeconds) {
        if (timeoutSeconds < MIN_TIMEOUT_SECONDS) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + timeoutSeconds + "' at 'timeoutSeconds' failed to satisfy constraint: Member must have value greater than or equal to 30");
        }
        if (timeoutSeconds > MAX_TIMEOUT_SECONDS) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + timeoutSeconds + "' at 'timeoutSeconds' failed to satisfy constraint: Member must have value less than or equal to 2592000");
        }
    }

    public CommandInvocation getCommandInvocation(String commandId, String instanceId, String region) {
        return invocationStore.get(invocationKey(region, commandId, instanceId))
                .orElseThrow(() -> new AwsException("InvocationDoesNotExist",
                        "Command " + commandId + " on instance " + instanceId + " does not exist.", 400));
    }

    public List<Command> listCommands(String commandId, String instanceId, String region) {
        String prefix = region + "::";
        return commandStore.scan(k -> {
            if (!k.startsWith(prefix)) return false;
            if (commandId != null && !k.equals(commandKey(region, commandId))) return false;
            if (instanceId != null) {
                Command cmd = commandStore.get(k).orElse(null);
                return cmd != null && cmd.getInstanceIds() != null && cmd.getInstanceIds().contains(instanceId);
            }
            return true;
        });
    }

    List<Command> listCommands(String commandId, String instanceId, List<SsmCommandFilters.Filter> filters,
                               String region) {
        List<Command> commands = listCommands(commandId, instanceId, region);
        if (filters.isEmpty()) {
            return commands;
        }
        return commands.stream().filter(command -> {
            synchronized (command) {
                return SsmCommandFilters.matches(filters, command.getStatus(), command.getStatusDetails(),
                        command.getDocumentName(), command.getRequestedDateTime());
            }
        }).toList();
    }

    List<CommandInvocation> listCommandInvocations(String commandId, String instanceId,
                                                   List<SsmCommandFilters.Filter> filters, String region) {
        List<CommandInvocation> invocations = listCommandInvocations(commandId, instanceId, region);
        if (filters.isEmpty()) {
            return invocations;
        }
        return invocations.stream().filter(invocation -> {
            synchronized (invocation) {
                return SsmCommandFilters.matches(filters, invocation.getStatus(), invocation.getStatusDetails(),
                        invocation.getDocumentName(), invocation.getRequestedDateTime());
            }
        }).toList();
    }

    public List<CommandInvocation> listCommandInvocations(String commandId, String instanceId, String region) {
        String prefix = region + "::";
        return invocationStore.scan(k -> {
            if (!k.startsWith(prefix)) return false;
            if (commandId != null && !k.contains("::" + commandId + "::")) return false;
            if (instanceId != null && !k.endsWith("::" + instanceId)) return false;
            return true;
        });
    }

    public void cancelCommand(String commandId, List<String> targetInstanceIds, String region) {
        Command command = commandStore.get(commandKey(region, commandId))
                .orElseThrow(() -> new AwsException("InvalidCommandId",
                        "Command " + commandId + " does not exist.", 400));

        List<String> targets = (targetInstanceIds != null && !targetInstanceIds.isEmpty())
                ? targetInstanceIds
                : command.getInstanceIds();

        for (String instanceId : targets) {
            String invKey = invocationKey(region, commandId, instanceId);
            invocationStore.get(invKey).ifPresent(inv -> {
                // Same lock discipline as the command-level fields: invocationStore returns the same
                // shared CommandInvocation object on every get(), and multiple methods here (direct
                // completion, agent SendReply/FailMessage, timeout sweeps) can race this cancellation
                // on the same instance's invocation.
                synchronized (inv) {
                    if ("Pending".equals(inv.getStatus()) || "InProgress".equals(inv.getStatus())) {
                        inv.setStatus("Cancelled");
                        inv.setStatusDetails("Cancelled");
                        invocationStore.put(invKey, inv);
                    }
                }
                // Remove any queued (not-yet-polled) messages for this instance
                Queue<PendingMessage> q = messageQueues.get(messageOwner(region, instanceId));
                if (q != null) {
                    q.removeIf(m -> m.commandId().equals(commandId));
                }
            });
        }

        // Same lock updateCommandStatus takes on this exact object, so a rollup completing this
        // command concurrently can't have its own status+statusDetails write interleave with this one.
        synchronized (command) {
            command.setStatus("Cancelled");
            command.setStatusDetails("Cancelled");
            commandStore.put(commandKey(region, commandId), command);
        }
        LOG.infov("CancelCommand: commandId={0}", commandId);
    }

    public int failActiveInvocationsForInstance(String region, String instanceId, String statusDetails) {
        return failActiveInvocationsForInstances(region, Set.of(instanceId), statusDetails);
    }

    public int failActiveInvocationsForInstances(String region, Set<String> instanceIds, String statusDetails) {
        if (instanceIds == null || instanceIds.isEmpty()) {
            return 0;
        }
        String prefix = region + "::";
        Instant now = Instant.now();
        Set<String> commandIds = new LinkedHashSet<>();
        int failed = 0;

        for (CommandInvocation invocation : invocationStore.scan(key -> key.startsWith(prefix))) {
            if (!instanceIds.contains(invocation.getInstanceId())) {
                continue;
            }
            if (!isActiveInvocation(invocation.getStatus())) {
                continue;
            }
            synchronized (invocation) {
                invocation.setStatus("Failed");
                invocation.setStatusDetails(statusDetails);
                invocation.setResponseCode(-1);
                invocation.setExecutionEndDateTime(now);
                invocationStore.put(invocationKey(region, invocation.getCommandId(), invocation.getInstanceId()), invocation);
            }
            commandIds.add(invocation.getCommandId());
            failed++;
        }

        for (String instanceId : instanceIds) {
            Queue<PendingMessage> queue = messageQueues.remove(messageOwner(region, instanceId));
            if (queue != null) {
                queue.clear();
            }
        }
        messageIndex.entrySet().removeIf(entry -> {
            MessageOwner owner = entry.getValue().owner();
            return instanceIds.contains(owner.instanceId())
                    && owner.equals(messageOwner(region, owner.instanceId()));
        });
        commandIds.forEach(commandId -> updateCommandStatus(commandId, region));
        return failed;
    }

    // ── ec2messages agent protocol ──────────────────────────────────────────

    public List<Map<String, Object>> getMessages(String instanceId, String messagesRequestId, int visibilityTimeout) {
        MessageOwner owner = messageOwner(regionResolver.getRegion(), instanceId);
        Queue<PendingMessage> queue = messageQueues.get(owner);
        List<Map<String, Object>> result = new ArrayList<>();
        if (queue == null || queue.isEmpty()) {
            return result;
        }

        PendingMessage msg = queue.poll();
        if (msg == null) {
            return result;
        }

        // Track for AcknowledgeMessage / SendReply correlation
        messageIndex.put(msg.messageId(), new MessageCorrelation(owner, msg.commandId()));

        result.add(Map.of(
                "MessageId", msg.messageId(),
                "Destination", instanceId,
                "CreatedDate", msg.createdDate().toString(),
                "Topic", "aws.ssm.sendCommand." + msg.region(),
                "Payload", msg.payload()
        ));

        LOG.infov("GetMessages: instanceId={0} returned messageId={1}", instanceId, msg.messageId());
        return result;
    }

    public void acknowledgeMessage(String messageId) {
        // Message was already removed from queue on GetMessages. Just update invocation to InProgress.
        MessageCorrelation meta = ownedCorrelation(messageId, false);
        if (meta == null) {
            return;
        }
        String commandId = meta.commandId();
        String instanceId = meta.owner().instanceId();
        String region = meta.owner().region();

        String invKey = invocationKey(region, commandId, instanceId);
        invocationStore.get(invKey).ifPresent(inv -> {
            synchronized (inv) {
                if ("Pending".equals(inv.getStatus())) {
                    inv.setStatus("InProgress");
                    inv.setStatusDetails(statusDetails("InProgress"));
                    inv.setExecutionStartDateTime(Instant.now());
                    invocationStore.put(invKey, inv);
                }
            }
        });
        LOG.debugv("AcknowledgeMessage: messageId={0} commandId={1}", messageId, commandId);
    }

    public void sendReply(String messageId, String content) {
        MessageCorrelation meta = ownedCorrelation(messageId, true);
        if (meta == null) {
            LOG.warnv("SendReply: unknown messageId={0}", messageId);
            return;
        }
        String commandId = meta.commandId();
        String instanceId = meta.owner().instanceId();
        String region = meta.owner().region();

        try {
            JsonNode payload = objectMapper.readTree(content);

            String status = "Success";
            int returnCode = 0;
            String stdout = "";
            String stderr = "";
            Instant endTime = Instant.now();

            // Parse runtimeStatus or pluginResults — take the first plugin entry found
            JsonNode statusNode = payload.has("runtimeStatus") ? payload.get("runtimeStatus")
                    : payload.get("pluginResults");
            if (statusNode != null && statusNode.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> it = statusNode.properties().iterator();
                if (it.hasNext()) {
                    JsonNode plugin = it.next().getValue();
                    status = JsonNodes.asText(plugin.path("status"), "Success");
                    returnCode = JsonNodes.asInt(plugin.path("returnCode"), JsonNodes.asInt(plugin.path("code"), 0));
                    stdout = JsonNodes.asText(plugin.path("standardOutput"), JsonNodes.asText(plugin.path("output"), ""));
                    stderr = JsonNodes.asText(plugin.path("standardError"), "");
                }
            }

            // Trim output to AWS limits
            if (stdout.length() > MAX_STDOUT_CHARS) {
                stdout = truncateOutput(stdout, MAX_STDOUT_CHARS);
            }
            if (stderr.length() > MAX_STDERR_CHARS) {
                stderr = truncateOutput(stderr, MAX_STDERR_CHARS);
            }

            String invKey = invocationKey(region, commandId, instanceId);
            CommandInvocation inv = invocationStore.get(invKey).orElse(null);
            if (inv != null) {
                synchronized (inv) {
                    inv.setStatus(toInvocationStatus(status));
                    inv.setStatusDetails(statusDetails(toInvocationStatus(status)));
                    inv.setStandardOutputContent(stdout);
                    inv.setStandardErrorContent(stderr);
                    inv.setResponseCode(returnCode);
                    inv.setExecutionEndDateTime(endTime);
                    invocationStore.put(invKey, inv);
                }
            }

            // Recalculate command status
            updateCommandStatus(commandId, region);
            LOG.infov("SendReply: commandId={0} instanceId={1} status={2} rc={3}", commandId, instanceId, status, returnCode);
        } catch (Exception e) {
            LOG.warnv(e, "Failed to parse SendReply payload for messageId={0}", messageId);
        }
    }

    public void failMessage(String messageId, String failureType) {
        MessageCorrelation meta = ownedCorrelation(messageId, true);
        if (meta == null) {
            return;
        }
        String commandId = meta.commandId();
        String instanceId = meta.owner().instanceId();
        String region = meta.owner().region();

        String invKey = invocationKey(region, commandId, instanceId);
        invocationStore.get(invKey).ifPresent(inv -> {
            synchronized (inv) {
                inv.setStatus("Failed");
                inv.setStatusDetails("Failed: " + failureType);
                inv.setExecutionEndDateTime(Instant.now());
                invocationStore.put(invKey, inv);
            }
        });
        updateCommandStatus(commandId, region);
        LOG.warnv("FailMessage: commandId={0} instanceId={1} failureType={2}", commandId, instanceId, failureType);
    }

    public void deleteMessage(String messageId) {
        ownedCorrelation(messageId, true);
    }

    private MessageOwner messageOwner(String region, String instanceId) {
        return new MessageOwner(regionResolver.getAccountId(), region, instanceId);
    }

    private MessageCorrelation ownedCorrelation(String messageId, boolean remove) {
        MessageCorrelation correlation = messageIndex.get(messageId);
        if (correlation == null || !correlation.owner().equals(
                messageOwner(regionResolver.getRegion(), correlation.owner().instanceId()))) {
            return null;
        }
        return !remove || messageIndex.remove(messageId, correlation) ? correlation : null;
    }

    // ── CodeDeploy integration helpers ─────────────────────────────────────

    public boolean isInstanceRegistered(String instanceId, String region) {
        return instanceStore.get(instanceKey(region, instanceId)).isPresent();
    }

    public String sendCommandToInstance(String instanceId, String documentName,
                                        Map<String, List<String>> parameters,
                                        int timeoutSeconds, String region) {
        String commandId = UUID.randomUUID().toString();
        Instant now = Instant.now();

        Command command = new Command();
        command.setCommandId(commandId);
        command.setDocumentName(documentName);
        command.setDocumentVersion("$DEFAULT");
        command.setParameters(parameters);
        command.setInstanceIds(List.of(instanceId));
        command.setRequestedDateTime(now);
        command.setStatus("InProgress");
        command.setStatusDetails(statusDetails("InProgress"));
        command.setTimeoutSeconds(timeoutSeconds);
        command.setTargetCount(1);
        command.setRegion(region);
        command.setExpiresAfter(now.plusSeconds(timeoutSeconds));
        commandStore.put(commandKey(region, commandId), command);

        CommandInvocation inv = new CommandInvocation();
        inv.setCommandId(commandId);
        inv.setInstanceId(instanceId);
        inv.setDocumentName(documentName);
        inv.setDocumentVersion("$DEFAULT");
        inv.setRequestedDateTime(now);
        inv.setStatus("Pending");
        inv.setStatusDetails(statusDetails("Pending"));
        inv.setRegion(region);
        invocationStore.put(invocationKey(region, commandId, instanceId), inv);

        queueMessage(commandId, instanceId, documentName, parameters, timeoutSeconds, region);
        return commandId;
    }

    public String getCommandInvocationStatus(String commandId, String instanceId, String region) {
        return invocationStore.get(invocationKey(region, commandId, instanceId))
                .map(CommandInvocation::getStatus)
                .orElse("Failed");
    }

    // ── Internal helpers ────────────────────────────────────────────────────

    private void runDirectCommandAsync(
            String accountId,
            String commandId,
            String instanceId,
            String documentName,
            Map<String, List<String>> parameters,
            int timeoutSeconds,
            int documentTimeoutDefault,
            String region) {
        CompletableFuture.runAsync(() -> RequestScopes.runAs(accountId, region, () -> {
            String invKey = invocationKey(region, commandId, instanceId);
            CommandInvocation invocation = invocationStore.get(invKey).orElse(null);
            if (invocation == null || "Cancelled".equals(invocation.getStatus())) {
                return;
            }

            SsmDirectCommandExecutor.ExecutionResult result = directCommandExecutor
                    .executeIfSupported(accountId, instanceId, documentName, parameters, timeoutSeconds)
                    .orElse(null);
            if (result == null) {
                synchronized (invocation) {
                    if (!"InProgress".equals(invocation.getStatus())) {
                        return;
                    }
                    invocation.setStatus("Pending");
                    invocation.setStatusDetails(statusDetails("Pending"));
                    invocationStore.put(invKey, invocation);
                }
                queueMessage(commandId, instanceId, documentName, parameters, documentTimeoutDefault, region);
                updateCommandStatus(commandId, region);
                return;
            }
            synchronized (invocation) {
                if (!"InProgress".equals(invocation.getStatus())) {
                    return;
                }
                applyDirectResult(invocation, result);
                invocationStore.put(invKey, invocation);
            }
            updateCommandStatus(commandId, region);
        }), directExecutionExecutor);
    }

    private void applyDirectResult(CommandInvocation invocation, SsmDirectCommandExecutor.ExecutionResult result) {
        invocation.setStatus(result.status());
        invocation.setStatusDetails(statusDetails(result.status()));
        invocation.setStandardOutputContent(truncateOutput(result.standardOutput(), MAX_STDOUT_CHARS));
        invocation.setStandardErrorContent(truncateOutput(result.standardError(), MAX_STDERR_CHARS));
        invocation.setResponseCode(result.responseCode());
        invocation.setExecutionStartDateTime(result.executionStartDateTime());
        invocation.setExecutionEndDateTime(result.executionEndDateTime());
    }

    private static String truncateOutput(String output, int maxChars) {
        if (output == null) {
            return "";
        }
        if (output.length() <= maxChars) {
            return output;
        }
        return output.substring(0, maxChars);
    }

    private void queueMessage(String commandId, String instanceId, String documentName,
                              Map<String, List<String>> parameters, int timeoutSeconds, String region) {
        String messageId = UUID.randomUUID().toString();
        String payload = buildCommandPayload(commandId, documentName, documentVersion(parameters), parameters, timeoutSeconds, region);
        PendingMessage msg = new PendingMessage(messageId, commandId, region, Instant.now(), payload);
        messageQueues.computeIfAbsent(messageOwner(region, instanceId), k -> new ConcurrentLinkedQueue<>()).add(msg);
    }

    private String buildCommandPayload(String commandId, String documentName, String docVersion,
                                       Map<String, List<String>> parameters, int timeoutSeconds, String region) {
        try {
            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("DocumentName", documentName);
            payload.put("DocumentVersion", docVersion);
            payload.put("CommandId", commandId);
            payload.put("OutputS3BucketName", "");
            payload.put("OutputS3KeyPrefix", "");
            payload.put("OutputS3Region", region);
            payload.put("CloudWatchLogGroupName", "");
            payload.put("CloudWatchLogStreamName", "");

            ObjectNode params = objectMapper.createObjectNode();
            if (parameters != null) {
                for (Map.Entry<String, List<String>> e : parameters.entrySet()) {
                    ArrayNode arr = objectMapper.createArrayNode();
                    e.getValue().forEach(arr::add);
                    params.set(e.getKey(), arr);
                }
            }
            payload.set("Parameters", params);
            payload.set("DocumentContent", buildDocumentContent(documentName, parameters, timeoutSeconds));

            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new RuntimeException("Failed to build command payload", e);
        }
    }

    private JsonNode buildDocumentContent(String documentName, Map<String, List<String>> parameters, int timeoutSeconds) {
        ObjectNode doc = objectMapper.createObjectNode();
        doc.put("schemaVersion", "2.2");
        doc.put("description", documentName);

        ObjectNode docParams = objectMapper.createObjectNode();
        ObjectNode commandsParam = objectMapper.createObjectNode();
        commandsParam.put("type", "StringList");
        commandsParam.put("description", "Commands to run.");
        docParams.set("commands", commandsParam);

        ObjectNode wdParam = objectMapper.createObjectNode();
        wdParam.put("type", "String");
        wdParam.put("default", "");
        wdParam.put("description", "Working directory.");
        docParams.set("workingDirectory", wdParam);

        ObjectNode toParam = objectMapper.createObjectNode();
        toParam.put("type", "String");
        toParam.put("default", String.valueOf(timeoutSeconds));
        toParam.put("description", "Execution timeout in seconds.");
        docParams.set("executionTimeout", toParam);
        doc.set("parameters", docParams);

        ArrayNode mainSteps = objectMapper.createArrayNode();
        ObjectNode step = objectMapper.createObjectNode();
        step.put("action", resolveAction(documentName));
        step.put("name", "runShellScript");
        ObjectNode inputs = objectMapper.createObjectNode();
        inputs.put("runCommand", "{{ commands }}");
        inputs.put("workingDirectory", "{{ workingDirectory }}");
        inputs.put("timeoutSeconds", "{{ executionTimeout }}");
        step.set("inputs", inputs);
        mainSteps.add(step);
        doc.set("mainSteps", mainSteps);

        return doc;
    }

    private String resolveAction(String documentName) {
        return switch (documentName) {
            case "AWS-RunPowerShellScript" -> "aws:runPowerShellScript";
            default -> "aws:runShellScript";
        };
    }

    private String documentVersion(Map<String, List<String>> parameters) {
        return "$DEFAULT";
    }

    private void updateCommandStatus(String commandId, String region) {
        Command command = commandStore.get(commandKey(region, commandId)).orElse(null);
        if (command == null) {
            return;
        }

        List<String> instanceIds = command.getInstanceIds();
        int completed = 0;
        int errors = 0;
        int timedOut = 0;
        boolean anyInProgress = false;

        for (String iid : instanceIds) {
            CommandInvocation inv = invocationStore.get(invocationKey(region, commandId, iid)).orElse(null);
            if (inv == null) continue;
            String s = inv.getStatus();
            if ("Success".equals(s)) {
                completed++;
            } else if ("Failed".equals(s) || "TimedOut".equals(s) || "Cancelled".equals(s)) {
                completed++;
                errors++;
                if ("TimedOut".equals(s)) {
                    timedOut++;
                }
            } else if ("InProgress".equals(s) || "Pending".equals(s)) {
                anyInProgress = true;
            }
        }

        // Synchronized on the shared Command object itself (commandStore's get() always returns the
        // same instance for a given key, not a defensive copy) so this status+statusDetails write
        // can't interleave with cancelCommand's own status+statusDetails write on the same object -
        // without this, cancelCommand's whole pair could land inside the gap between this method's
        // two field writes, leaving status=Cancelled but statusDetails reflecting this call's stale
        // completion status (or the reverse), even though each method's own two fields individually
        // agree with each other when read right after being written.
        synchronized (command) {
            command.setCompletedCount(completed);
            command.setErrorCount(errors);

            if (!anyInProgress && completed == instanceIds.size()) {
                // Use the local status, not a re-read of command.getStatus(): re-reading it here left
                // a second, narrower window where a concurrent updateCommandStatus call for the same
                // command (e.g. another instance's async completion racing this one) could mutate the
                // shared object in between, so this call's own statusDetails ended up reflecting a
                // DIFFERENT call's status than the one it had just written to status itself.
                String status = commandStatus(errors, timedOut, instanceIds.size());
                command.setStatus(status);
                command.setStatusDetails(statusDetails(status));
            }

            commandStore.put(commandKey(region, commandId), command);
        }
    }

    private static String commandStatus(int errors, int timedOut, int targetCount) {
        if (errors == 0) {
            return "Success";
        }
        if (timedOut == targetCount) {
            return "TimedOut";
        }
        if (errors == targetCount) {
            return "Failed";
        }
        return "Success";
    }

    private static String toInvocationStatus(String agentStatus) {
        return switch (agentStatus) {
            case "Success" -> "Success";
            case "Failed" -> "Failed";
            case "TimedOut" -> "TimedOut";
            case "Cancelled", "Canceled" -> "Cancelled";
            default -> "Failed";
        };
    }

    private static boolean isActiveInvocation(String status) {
        return "Pending".equals(status) || "InProgress".equals(status);
    }

    private static String statusDetails(String status) {
        return switch (status) {
            case "InProgress" -> "In Progress";
            case "TimedOut" -> "Execution Timed Out";
            default -> status;
        };
    }

    private static Command copyCommand(Command source) {
        Command copy = new Command();
        copy.setCommandId(source.getCommandId());
        copy.setDocumentName(source.getDocumentName());
        copy.setDocumentVersion(source.getDocumentVersion());
        copy.setComment(source.getComment());
        copy.setExpiresAfter(source.getExpiresAfter());
        copy.setParameters(source.getParameters());
        copy.setInstanceIds(source.getInstanceIds() == null ? null : new ArrayList<>(source.getInstanceIds()));
        copy.setRequestedDateTime(source.getRequestedDateTime());
        copy.setStatus(source.getStatus());
        copy.setStatusDetails(source.getStatusDetails());
        copy.setTimeoutSeconds(source.getTimeoutSeconds());
        copy.setTargetCount(source.getTargetCount());
        copy.setCompletedCount(source.getCompletedCount());
        copy.setErrorCount(source.getErrorCount());
        copy.setOutputS3BucketName(source.getOutputS3BucketName());
        copy.setOutputS3KeyPrefix(source.getOutputS3KeyPrefix());
        copy.setOutputS3Region(source.getOutputS3Region());
        copy.setRegion(source.getRegion());
        return copy;
    }

    private record DirectExecutionRequest(
            String accountId,
            String instanceId,
            String documentName,
            Map<String, List<String>> parameters) {}

    @SuppressWarnings("unchecked")
    private Map<String, List<String>> parseParameters(JsonNode parametersNode) {
        if (parametersNode == null || parametersNode.isNull() || !parametersNode.isObject()) {
            return Map.of();
        }
        try {
            return objectMapper.convertValue(parametersNode,
                    new TypeReference<Map<String, List<String>>>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String instanceKey(String region, String instanceId) {
        return region + "::" + instanceId;
    }

    private static String commandKey(String region, String commandId) {
        return region + "::" + commandId;
    }

    private static String invocationKey(String region, String commandId, String instanceId) {
        return region + "::" + commandId + "::" + instanceId;
    }

    private record MessageOwner(String accountId, String region, String instanceId) {}
    private record MessageCorrelation(MessageOwner owner, String commandId) {}

    record PendingMessage(String messageId, String commandId, String region, Instant createdDate, String payload) {}
}
