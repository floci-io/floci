package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.AwsEventStreamWriter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.OutputStream;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Writes a cli command's events to a streaming response, filling in what a minimal command
 * leaves out: {@code messageStart}, a {@code contentBlockStop} for every open block, a
 * {@code messageStop} ({@code tool_use} after a tool-use block, otherwise {@code end_turn}) and a
 * {@code metadata} event with zero usage. Other fields the command puts in {@code messageStop} and
 * {@code metadata}, such as {@code additionalModelResponseFields} or {@code trace}, are forwarded;
 * Floci only fills in usage and measures {@code metrics.latencyMs} itself. Text and reasoning blocks get no
 * {@code contentBlockStart}, as in Bedrock, where only tool use has a start event.
 *
 * <p>The completed ConverseStream events go to a {@link Sink}: {@link #eventStream} frames them as a
 * ConverseStream response, and the InvokeModelWithResponseStream formats translate them into their
 * model's own stream events.
 */
final class CliStreamWriter {

    /** ConverseStream's stream exception for a model failure, a timeout included. */
    static final String STREAM_ERROR = "modelStreamErrorException";

    /**
     * Receives the ConverseStream events of one response, in order, each as soon as it is known.
     * After {@code messageStop} only {@code metadata} or an exception follows, and an exception is
     * always the last call.
     */
    interface Sink {

        /** One ConverseStream event: its name and the body the Bedrock API defines for it. */
        void event(String eventType, ObjectNode payload);

        /** A stream exception, by its member name in the operation's event stream. */
        void exception(String exceptionType, ObjectNode payload);

        /**
         * The stream exception for a timeout after the stream started. {@code ConverseStreamOutput} has
         * no timeout member, so ConverseStream reports one as {@code modelStreamErrorException}.
         */
        default String timeoutExceptionType() {
            return STREAM_ERROR;
        }
    }

    private final ObjectMapper mapper;
    private final Sink sink;
    private final long startNanos;
    private final SortedSet<Integer> openBlocks = new TreeSet<>();
    private boolean started;
    private boolean sawToolUse;
    private boolean stopped;
    private boolean finished;

    /** {@code startNanos} is when the request started on {@link System#nanoTime}, for the reported latency. */
    CliStreamWriter(ObjectMapper mapper, Sink sink, long startNanos) {
        this.mapper = mapper;
        this.sink = sink;
        this.startNanos = startNanos;
    }

    /** A sink that writes each event and exception to {@code out} as a ConverseStream event stream frame. */
    static Sink eventStream(ObjectMapper mapper, OutputStream out) {
        return eventStream(mapper, out, STREAM_ERROR);
    }

    /** {@link #eventStream(ObjectMapper, OutputStream)}, reporting a timeout as {@code timeoutExceptionType}. */
    static Sink eventStream(ObjectMapper mapper, OutputStream out, String timeoutExceptionType) {
        return new Sink() {
            @Override
            public void event(String eventType, ObjectNode payload) {
                AwsEventStreamWriter.writeEvent(mapper, out, eventType, payload);
            }

            @Override
            public void exception(String exceptionType, ObjectNode payload) {
                AwsEventStreamWriter.writeException(mapper, out, exceptionType, payload);
            }

            @Override
            public String timeoutExceptionType() {
                return timeoutExceptionType;
            }
        };
    }

    /** Writes one event. Returns true once the response is complete and later events are ignored. */
    boolean write(CliProtocol.Event event, int lineNumber) {
        if (finished) {
            return true;
        }
        ObjectNode body = event.body();
        switch (event.name()) {
            case CliProtocol.MESSAGE_START -> ensureStarted();
            case CliProtocol.CONTENT_BLOCK_START, CliProtocol.CONTENT_BLOCK_DELTA -> {
                if (stopped) {
                    throw CliProtocol.contentAfterStop(lineNumber);
                }
                sawToolUse |= CliProtocol.CONTENT_BLOCK_START.equals(event.name());
                ensureStarted();
                int index = CliProtocol.blockIndex(body, lineNumber);
                ObjectNode payload = body.deepCopy();
                payload.put("contentBlockIndex", index);
                openBlocks.add(index);
                sink.event(event.name(), payload);
            }
            case CliProtocol.CONTENT_BLOCK_STOP -> {
                int index = CliProtocol.blockIndex(body, lineNumber);
                if (openBlocks.remove(index)) {
                    writeBlockStop(index);
                }
            }
            case CliProtocol.MESSAGE_STOP -> writeMessageStop(body);
            case CliProtocol.METADATA -> {
                if (!stopped) {
                    throw CliProtocol.metadataBeforeStop(lineNumber);
                }
                writeMetadata(body);
            }
            default -> {
                // error events are handled by the caller before they reach the writer.
            }
        }
        return finished;
    }

    /** Completes a response whose command ended without the closing events. */
    void finish() {
        if (finished) {
            return;
        }
        writeMessageStop(null);
        writeMetadata(null);
    }

    boolean isFinished() {
        return finished;
    }

    /** True once a messageStop was written, so the answer itself is complete. */
    boolean isStopped() {
        return stopped;
    }

    void writeException(String exceptionType, String message) {
        writeException(exceptionType, message, "");
    }

    /** Writes a timeout after the stream started, as the stream exception the sink's operation has for it. */
    void writeTimeout(String message) {
        writeException(sink.timeoutExceptionType(), message);
    }

    /** Writes an exception frame; a non-empty {@code stderr} goes in its own field, outside the message. */
    void writeException(String exceptionType, String message, String stderr) {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("message", message);
        if (!stderr.isEmpty()) {
            payload.put("stderr", stderr);
        }
        sink.exception(exceptionType, payload);
        finished = true;
    }

    private void ensureStarted() {
        if (started) {
            return;
        }
        started = true;
        ObjectNode payload = mapper.createObjectNode();
        payload.put("role", "assistant");
        sink.event(CliProtocol.MESSAGE_START, payload);
    }

    private void writeBlockStop(int index) {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("contentBlockIndex", index);
        sink.event(CliProtocol.CONTENT_BLOCK_STOP, payload);
    }

    /** Writes the command's messageStop, or a filled-in one when {@code supplied} is null. */
    private void writeMessageStop(ObjectNode supplied) {
        if (stopped) {
            return;
        }
        ensureStarted();
        for (Integer index : openBlocks) {
            writeBlockStop(index);
        }
        openBlocks.clear();
        stopped = true;
        ObjectNode payload = supplied == null ? mapper.createObjectNode() : supplied.deepCopy();
        if (!payload.path("stopReason").isString()) {
            payload.put("stopReason", sawToolUse ? "tool_use" : "end_turn");
        }
        sink.event(CliProtocol.MESSAGE_STOP, payload);
    }

    /** Writes the command's metadata with usage filled in and Floci's own latency, or a filled-in one. */
    private void writeMetadata(ObjectNode supplied) {
        ObjectNode payload = supplied == null ? mapper.createObjectNode() : supplied.deepCopy();
        payload.set("usage", normalizeUsage(mapper, payload.get("usage")));
        ObjectNode metrics = payload.get("metrics") instanceof ObjectNode reported ? reported : payload.putObject("metrics");
        metrics.put("latencyMs", (System.nanoTime() - startNanos) / 1_000_000);
        sink.event(CliProtocol.METADATA, payload);
        finished = true;
    }

    /** Usage with the three required counters (zero when absent) and the cache counters when given. */
    static ObjectNode normalizeUsage(ObjectMapper mapper, JsonNode usage) {
        ObjectNode normalized = mapper.createObjectNode();
        long input = counter(usage, "inputTokens");
        long output = counter(usage, "outputTokens");
        normalized.put("inputTokens", input);
        normalized.put("outputTokens", output);
        JsonNode total = usage == null ? null : usage.get("totalTokens");
        normalized.put("totalTokens", total != null && total.canConvertToLong() ? total.longValue() : input + output);
        for (String cacheField : new String[] {"cacheReadInputTokens", "cacheWriteInputTokens"}) {
            JsonNode value = usage == null ? null : usage.get(cacheField);
            if (value != null && value.isIntegralNumber() && value.canConvertToLong()) {
                normalized.put(cacheField, value.longValue());
            }
        }
        return normalized;
    }

    private static long counter(JsonNode usage, String field) {
        JsonNode value = usage == null ? null : usage.get(field);
        return value != null && value.isIntegralNumber() && value.canConvertToLong() ? value.longValue() : 0L;
    }
}
