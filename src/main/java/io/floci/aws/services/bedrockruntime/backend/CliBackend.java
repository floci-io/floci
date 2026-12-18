package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.bedrock.BedrockService;
import io.floci.aws.services.bedrock.model.ApplicationInferenceProfile;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static io.floci.aws.services.bedrockruntime.backend.BedrockValidationErrors.invalid;

/**
 * Answers Converse, ConverseStream and InvokeModel by running a developer-configured local command
 * once per request (see {@link CliProtocol} for the stdin/stdout contract). Floci knows nothing about what
 * the command does: it might call a local model, a script, or a CLI that is already signed in.
 * Floci never reads, stores or forwards that command's credentials. At most
 * {@code max-concurrency} commands run at once; further requests wait in order (see {@link CliSlots}).
 * InvokeModel reaches the command as a Converse call (see {@link #invokeModel}), and
 * InvokeModelWithResponseStream as a ConverseStream call (see {@link #invokeModelWithResponseStream}).
 * When the model ID is an application inference profile ARN, every operation looks the profile up
 * in the request's account and Region first and sends the command the ids of the models it copies from
 * (see {@link #profileModelIds}).
 */
@ApplicationScoped
public class CliBackend implements BedrockBackend {

    private static final Logger LOG = Logger.getLogger(CliBackend.class);

    private static final String BEDROCK = "bedrock";
    private static final String APPLICATION_INFERENCE_PROFILE = "application-inference-profile";

    private final ObjectMapper objectMapper;
    private final List<String> command;
    private final Duration requestTimeout;
    private final Supplier<BooleanSupplier> cancellation;
    private final CliSlots slots;
    private final LongSupplier nanoTime;
    private final Set<CliProcess> active = ConcurrentHashMap.newKeySet();
    private final Function<String, Optional<List<String>>> applicationProfileModels;

    /**
     * The profile is looked up in the request's Region, the Region IAM expands it in
     * ({@code BedrockStoredResourceArns}), so the command never receives models IAM did not check.
     */
    @Inject
    public CliBackend(ObjectMapper objectMapper, EmulatorConfig config, CurrentVertxRequest currentRequest,
            BedrockService bedrockService, RegionResolver regionResolver) {
        this(objectMapper, commandLine(config.services().bedrockRuntime().cli()),
                Duration.ofSeconds(config.services().bedrockRuntime().cli().requestTimeoutSeconds()),
                () -> callerDisconnected(currentRequest), config.services().bedrockRuntime().cli().maxConcurrency(),
                System::nanoTime, profileArn -> bedrockService.findApplicationInferenceProfile(profileArn,
                        regionResolver.getRegion()).map(ApplicationInferenceProfile::getModels));
    }

    /**
     * {@code nanoTime} is the clock request deadlines are read against. {@code applicationProfileModels}
     * returns the model ARNs an application inference profile copies from, or empty when the request
     * names no profile Floci holds.
     */
    CliBackend(ObjectMapper objectMapper, List<String> command, Duration requestTimeout,
            Supplier<BooleanSupplier> cancellation, int maxConcurrency, LongSupplier nanoTime,
            Function<String, Optional<List<String>>> applicationProfileModels) {
        this.objectMapper = objectMapper;
        this.command = List.copyOf(command);
        this.requestTimeout = requestTimeout;
        this.cancellation = cancellation;
        this.nanoTime = nanoTime;
        this.slots = new CliSlots(maxConcurrency, nanoTime);
        this.applicationProfileModels = applicationProfileModels;
    }

    static List<String> commandLine(EmulatorConfig.BedrockCliConfig cli) {
        return commandLine(cli, System.getenv("PATH"));
    }

    /**
     * The command runs in a per-request temporary directory, so it is launched by the absolute path
     * the startup check found, resolved against Floci's own working directory and {@code PATH}.
     */
    static List<String> commandLine(EmulatorConfig.BedrockCliConfig cli, String path) {
        List<String> line = new ArrayList<>();
        cli.command().filter(value -> !value.isBlank())
                .map(value -> CliCommands.resolve(value, path).map(Path::toString)
                        .orElseGet(() -> CliCommands.isPath(value) ? Path.of(value).toAbsolutePath().toString() : value))
                .ifPresent(line::add);
        if (!line.isEmpty()) {
            cli.args().ifPresent(line::addAll);
        }
        return line;
    }

    private static BooleanSupplier callerDisconnected(CurrentVertxRequest currentRequest) {
        RoutingContext context = currentRequest.getCurrent();
        if (context == null) {
            return () -> false;
        }
        return context.response()::closed;
    }

    /**
     * An unknown application inference profile fails with 400 before any command starts, as for
     * {@link #invokeModel}.
     */
    @Override
    public ObjectNode converse(String modelId, ObjectNode bedrockRequest) {
        return converse(modelId, profileModelIds(modelId), bedrockRequest);
    }

    private ObjectNode converse(String modelId, List<String> profileModelIds, ObjectNode bedrockRequest) {
        Run run = start(false, modelId, profileModelIds, bedrockRequest);
        try (CliProcess process = run.process()) {
            CliConverseAssembler assembler = new CliConverseAssembler(objectMapper);
            boolean complete = false;
            String line;
            while ((line = nextLine(run)) != null) {
                CliProtocol.Event event = CliProtocol.parse(objectMapper, line, process.lineNumber());
                if (CliProtocol.ERROR.equals(event.name())) {
                    throw CliProtocol.toAwsException(event.body());
                }
                assembler.accept(event, process.lineNumber());
                if (CliProtocol.METADATA.equals(event.name()) && assembler.sawMessageStop()) {
                    complete = true;
                    break;
                }
            }
            if (!complete) {
                requireCleanEnd(run, assembler.sawMessageStop(), assembler.sawContent());
            }
            return assembler.build(elapsedMillis(run));
        } catch (CliProtocol.ProtocolException e) {
            LOG.warnv("bedrock-runtime cli command broke the protocol: modelId={0}", modelId);
            throw new AwsException("ModelErrorException", e.getMessage(), 424);
        } catch (CliProcess.CallerGoneException e) {
            LOG.debugv("bedrock-runtime cli caller disconnected; stopped the command");
            throw new AwsException("ModelErrorException", e.getMessage(), 424);
        }
    }

    /**
     * Answers InvokeModel through {@link #converse}: the body is translated to a Converse request
     * (see {@link InvokeModelFormat}), so the command receives an ordinary {@code Converse} call and
     * the concurrency limit, timeout, cancellation and error mapping are those of Converse. The
     * command receives the model ID from the request path, also for an application inference
     * profile, together with the profile's model ids. The token counts and latency of the Converse
     * answer come back as the result's metrics. A body that cannot be translated, a model of
     * another family, or an unknown application inference profile fails with 400 before any command
     * starts.
     */
    @Override
    public InvokeModelResult invokeModel(String modelId, byte[] body) {
        ObjectNode request = InvokeModelFormat.readBody(objectMapper, body);
        List<String> profileModelIds = profileModelIds(modelId);
        InvokeModelFormat format = InvokeModelFormat.select(modelId, profileModelIds);
        ObjectNode response = converse(modelId, profileModelIds,
                format.toConverseRequest(objectMapper, modelId, request, false));
        try {
            return new InvokeModelResult(
                    objectMapper.writeValueAsBytes(format.toInvokeModelResponse(objectMapper, modelId, response)),
                    InvokeModelResult.Metrics.of(response));
        } catch (JacksonException e) {
            throw new AwsException("InternalServerException", "Failed to serialize the InvokeModel response.", 500);
        }
    }

    /**
     * An unknown application inference profile fails with 400 before any command starts, as for
     * {@link #invokeModelWithResponseStream}.
     */
    @Override
    public Consumer<OutputStream> converseStream(String modelId, ObjectNode bedrockRequest) {
        return startStream(modelId, profileModelIds(modelId), bedrockRequest,
                (output, startNanos) -> CliStreamWriter.eventStream(objectMapper, output));
    }

    /**
     * Answers InvokeModelWithResponseStream through the ConverseStream path: the body is translated to
     * a Converse request (see {@link InvokeModelFormat}), so the command receives an ordinary
     * {@code ConverseStream} call, and each event of its answer is written as the model format's own
     * stream event in a {@code chunk} frame. The concurrency limit, timeout, cancellation, the read up
     * to the first content event and the error mapping are those of ConverseStream. The format is
     * chosen as for {@link #invokeModel}, including application inference profiles, and the command
     * receives the model ID from the request path. A body that cannot be translated, a model of
     * another family, or an unknown application inference profile fails with 400 before any command
     * starts.
     */
    @Override
    public Consumer<OutputStream> invokeModelWithResponseStream(String modelId, byte[] body) {
        ObjectNode request = InvokeModelFormat.readBody(objectMapper, body);
        List<String> profileModelIds = profileModelIds(modelId);
        InvokeModelFormat format = InvokeModelFormat.select(modelId, profileModelIds);
        ObjectNode converseRequest = format.toConverseRequest(objectMapper, modelId, request, true);
        return startStream(modelId, profileModelIds, converseRequest,
                (output, startNanos) -> format.streamSink(objectMapper, modelId, request, output, startNanos));
    }

    /**
     * Starts a ConverseStream call and returns the consumer that writes its response through the sink
     * {@code sinks} opens on the response stream and the request's start time.
     */
    private Consumer<OutputStream> startStream(String modelId, List<String> profileModelIds,
            ObjectNode bedrockRequest, BiFunction<OutputStream, Long, CliStreamWriter.Sink> sinks) {
        Run run = start(true, modelId, profileModelIds, bedrockRequest);
        CliProcess process = run.process();
        // Read up to the first content event before returning: once the Consumer runs, JAX-RS has
        // committed a 200, so only failures found here can still become a regular HTTP error that
        // SDK retries understand. A messageStop with no content before it does not end this: the
        // command may still report an error or exit non-zero. Only the first of each non-content
        // event is kept, so the buffer stays small whatever the command prints.
        List<CliProtocol.Event> buffered = new ArrayList<>();
        boolean ended = false;
        boolean stopped = false;
        try {
            while (true) {
                String line = nextLine(run);
                if (line == null) {
                    ended = true;
                    break;
                }
                CliProtocol.Event event = CliProtocol.parse(objectMapper, line, process.lineNumber());
                if (CliProtocol.ERROR.equals(event.name())) {
                    throw CliProtocol.toAwsException(event.body());
                }
                if (event.isContent()) {
                    if (stopped) {
                        throw CliProtocol.contentAfterStop(process.lineNumber());
                    }
                    buffered.add(event);
                    break;
                }
                if (CliProtocol.METADATA.equals(event.name())) {
                    if (!stopped) {
                        throw CliProtocol.metadataBeforeStop(process.lineNumber());
                    }
                    buffered.add(event);
                    break;
                }
                boolean seen = buffered.stream().anyMatch(kept -> kept.name().equals(event.name()));
                if (!seen && !CliProtocol.CONTENT_BLOCK_STOP.equals(event.name())) {
                    buffered.add(event);
                }
                stopped |= CliProtocol.MESSAGE_STOP.equals(event.name());
            }
            if (ended) {
                requireCleanEnd(run, stopped, false);
            }
        } catch (CliProtocol.ProtocolException e) {
            process.close();
            LOG.warnv("bedrock-runtime cli command broke the protocol: modelId={0}", modelId);
            throw new AwsException("ModelErrorException", e.getMessage(), 424);
        } catch (RuntimeException e) {
            process.close();
            throw e;
        }
        boolean endedBeforeStreaming = ended;
        return output -> stream(run, buffered, endedBeforeStreaming,
                new CliStreamWriter(objectMapper, sinks.apply(output, run.startNanos()), run.startNanos()));
    }

    private void stream(Run run, List<CliProtocol.Event> buffered, boolean ended, CliStreamWriter writer) {
        CliProcess process = run.process();
        try (process) {
            for (CliProtocol.Event event : buffered) {
                writer.write(event, 0);
            }
            boolean stdoutClosed = ended;
            while (!stdoutClosed && !writer.isFinished()) {
                String line = nextLine(run);
                if (line == null) {
                    stdoutClosed = true;
                    break;
                }
                CliProtocol.Event event = CliProtocol.parse(objectMapper, line, process.lineNumber());
                if (CliProtocol.ERROR.equals(event.name())) {
                    CliProtocol.ErrorMapping mapping = CliProtocol.errorMapping(event.body().path("kind").isString()
                            ? event.body().path("kind").stringValue() : null);
                    String message = CliProtocol.errorMessage(event.body());
                    if (CliProtocol.TIMEOUT_ERROR_CODE.equals(mapping.errorCode())) {
                        writer.writeTimeout(message);
                    } else {
                        writer.writeException(mapping.streamExceptionType(), message);
                    }
                    return;
                }
                writer.write(event, process.lineNumber());
            }
            if (stdoutClosed && !writer.isFinished()) {
                Integer exitCode = process.exitCodeAfterEof();
                boolean failed = exitCode != null && exitCode != 0;
                if (!failed && (writer.isStopped() || exitCode != null)) {
                    writer.finish();
                } else {
                    String stderr = process.stderrTail();
                    writer.writeException("modelStreamErrorException", failureMessage(exitCode, !stderr.isEmpty()),
                            stderr);
                }
            }
        } catch (CliProtocol.ProtocolException e) {
            writer.writeException("modelStreamErrorException", e.getMessage());
        } catch (AwsException e) {
            // Only the request timeout reaches here once the stream has started.
            writer.writeTimeout(e.getMessage());
        } catch (CliProcess.CallerGoneException e) {
            LOG.debugv("bedrock-runtime cli caller disconnected; stopped the command");
        } catch (UncheckedIOException e) {
            process.destroyTree();
            throw e;
        }
    }

    /**
     * The ids of the foundation models the application inference profile {@code modelId} copies from,
     * one per model ARN the profile stores and in its order, or {@code null} when {@code modelId} is not an
     * application inference profile ARN. A system inference profile ID or ARN is not looked up: its
     * ID already names the model.
     *
     * @throws AwsException 400 {@code ValidationException} for a profile Floci does not hold in the
     *         request's account and Region, as AWS answers one
     */
    private List<String> profileModelIds(String modelId) {
        if (!AwsArnUtils.isArnFor(modelId, BEDROCK, APPLICATION_INFERENCE_PROFILE)) {
            return null;
        }
        List<String> modelArns = applicationProfileModels.apply(modelId)
                .orElseThrow(BedrockService::invalidModelIdentifier);
        return modelArns.stream()
                .map(modelArn -> AwsArnUtils.parse(modelArn).resourceId())
                .toList();
    }

    private Run start(boolean stream, String modelId, List<String> profileModelIds, ObjectNode bedrockRequest) {
        if (command.isEmpty()) {
            throw invalid("floci.services.bedrock-runtime.cli.command is required when backend=cli.");
        }
        String requestId = UUID.randomUUID().toString();
        byte[] stdin = CliProtocol.buildRequest(objectMapper, stream, requestId, modelId, profileModelIds,
                bedrockRequest);
        // The request timeout covers the wait for a free slot as well as the command itself.
        // The latency reported back is measured on the wall clock; the deadline on the backend's clock.
        long startNanos = System.nanoTime();
        long deadlineNanos = nanoTime.getAsLong() + requestTimeout.toNanos();
        BooleanSupplier cancelled = cancellation.get();
        LOG.debugv("bedrock-runtime cli request: requestId={0}, modelId={1}, stream={2}", requestId, modelId, stream);
        try {
            slots.acquire(deadlineNanos, cancelled);
        } catch (CliProcess.CallerGoneException e) {
            LOG.debugv("bedrock-runtime cli caller disconnected while waiting for a free slot");
            throw new AwsException("ModelErrorException", e.getMessage(), 424);
        }
        CliProcess[] started = new CliProcess[1];
        CliProcess process;
        try {
            process = CliProcess.start(command, stdin, deadlineNanos, nanoTime, cancelled, () -> {
                if (started[0] != null) {
                    active.remove(started[0]);
                }
                slots.release();
            });
        } catch (RuntimeException e) {
            slots.release();
            throw e;
        }
        started[0] = process;
        active.add(process);
        if (process.isFinished()) {
            active.remove(process);
        }
        return new Run(process, startNanos, cancelled);
    }

    /**
     * Stops every command still running when Floci shuts down. Their watchdogs are virtual threads,
     * which do not keep the JVM alive, so without this a command could outlive Floci.
     */
    @PreDestroy
    void stopRunningCommands() {
        List<Thread> stopping = new ArrayList<>();
        for (CliProcess process : List.copyOf(active)) {
            stopping.add(Thread.ofVirtual().name("bedrock-cli-shutdown").start(process::destroyTree));
        }
        for (Thread thread : stopping) {
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** The number of commands running now, including stopped ones that have not exited yet. */
    int runningCommands() {
        return slots.running();
    }

    /** How many descendants the running commands' watchdogs have recorded, for tests. */
    int recordedDescendants() {
        return active.stream().mapToInt(CliProcess::recordedDescendants).sum();
    }

    /** The number of requests waiting for a free slot. */
    int queuedRequests() {
        return slots.waiting();
    }

    /** Reads the next line, stopping the process tree first when the request times out or the caller leaves. */
    private static String nextLine(Run run) {
        try {
            return run.process().nextLine(run.cancelled());
        } catch (AwsException | CliProcess.CallerGoneException e) {
            run.process().destroyTree();
            throw e;
        }
    }

    /**
     * Called when stdout closed before {@code metadata}. A non-zero exit code is a model error even
     * after {@code messageStop}. Otherwise the answer is complete once it has a {@code messageStop},
     * or content and a zero exit code; Floci fills in the rest.
     */
    private static void requireCleanEnd(Run run, boolean sawMessageStop, boolean sawContent) {
        Integer exitCode = run.process().exitCodeAfterEof();
        boolean failed = exitCode != null && exitCode != 0;
        if (!failed && (sawMessageStop || (exitCode != null && sawContent))) {
            return;
        }
        if (!failed && exitCode != null) {
            throw new AwsException("ModelErrorException", "The cli command exited without printing any event.", 424);
        }
        throw commandFailed(exitCode, run.process());
    }

    /**
     * The command's stderr goes in a separate {@code stderr} field, never in the message:
     * {@code AwsExceptionMapper} logs messages at debug level, and a CLI's stderr may carry account details.
     */
    private static AwsException commandFailed(Integer exitCode, CliProcess process) {
        String stderr = process.stderrTail();
        Map<String, Object> details = stderr.isEmpty() ? null : Map.of("stderr", stderr);
        return new AwsException("ModelErrorException", failureMessage(exitCode, !stderr.isEmpty()), 424, details);
    }

    private static String failureMessage(Integer exitCode, boolean hasStderr) {
        String message = exitCode == null
                ? "The cli command closed its output without finishing the response."
                : "The cli command exited with code " + exitCode + ".";
        return hasStderr ? message + " The end of its stderr is in the stderr field." : message;
    }

    private static long elapsedMillis(Run run) {
        return (System.nanoTime() - run.startNanos()) / 1_000_000;
    }

    private record Run(CliProcess process, long startNanos, BooleanSupplier cancelled) {
    }
}
