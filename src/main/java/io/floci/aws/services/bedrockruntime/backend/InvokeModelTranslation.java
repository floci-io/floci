package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.AwsEventStreamDecoder;
import io.floci.aws.core.common.AwsException;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * One InvokeModel body translated to the Converse request the cli backend runs, its Converse calls, and the way back to
 * the body's own format, for a caller that runs those calls itself. See {@link InvokeModelFormat}.
 */
public final class InvokeModelTranslation {

    private static final Logger LOG = Logger.getLogger(InvokeModelTranslation.class);

    private final CliBackend backend;
    private final ObjectMapper mapper;
    private final String modelId;
    private final List<String> profileModelIds;
    private final InvokeModelFormat format;
    private final ObjectNode body;
    private final ObjectNode converseRequest;
    private final long startNanos = System.nanoTime();

    InvokeModelTranslation(CliBackend backend, ObjectMapper mapper, String modelId, List<String> profileModelIds,
            ObjectNode body, boolean stream) {
        this.backend = backend;
        this.mapper = mapper;
        this.modelId = modelId;
        this.profileModelIds = profileModelIds;
        this.format = InvokeModelFormat.select(modelId, profileModelIds);
        this.body = body;
        this.converseRequest = format.toConverseRequest(mapper, modelId, body, stream);
    }

    /** The Converse request the body translates to. */
    public ObjectNode converseRequest() {
        return converseRequest;
    }

    /** Runs {@code request} as the command's Converse call. */
    public ObjectNode converse(ObjectNode request) {
        return backend.converse(modelId, profileModelIds, request);
    }

    /** Runs {@code request} as the command's ConverseStream call; a later timeout is {@code modelTimeoutException}. */
    public Consumer<OutputStream> converseStream(ObjectNode request) {
        return backend.startStream(modelId, profileModelIds, request, (output, started) ->
                CliStreamWriter.eventStream(mapper, output, InvokeModelStreamSink.TIMEOUT_EXCEPTION));
    }

    /** The InvokeModel response body, in the body's format, for a Converse response. */
    public ObjectNode toBody(ObjectNode converseResponse) {
        return format.toInvokeModelResponse(mapper, modelId, converseResponse);
    }

    /** The InvokeModel answer: {@code responseBody}, with the metrics of {@code converseResponse}. */
    public InvokeModelResult result(ObjectNode responseBody, ObjectNode converseResponse) {
        try {
            return new InvokeModelResult(mapper.writeValueAsBytes(responseBody),
                    InvokeModelResult.Metrics.of(converseResponse));
        } catch (JacksonException e) {
            throw new AwsException("InternalServerException", "Failed to serialize the InvokeModel response.", 500);
        }
    }

    /**
     * The InvokeModelWithResponseStream body: each ConverseStream frame {@code converseFrames} writes becomes a chunk
     * as it arrives, the last with {@code lastChunkFields}; a non-null {@code responseId} marks an answer the caller
     * wrote itself. A failure after the 200, or a frame left unfinished, ends the stream with an exception frame.
     */
    public Consumer<OutputStream> stream(Consumer<OutputStream> converseFrames, Supplier<ObjectNode> lastChunkFields,
            String responseId) {
        return out -> {
            InvokeModelStreamSink sink = format.streamSink(mapper, modelId, body, out, startNanos);
            sink.lastChunkFields(lastChunkFields);
            if (responseId != null) {
                sink.answeredWithoutModel(responseId);
            }
            Replay replay = new Replay(new CliStreamWriter(mapper, sink, startNanos));
            try (OutputStream frames = AwsEventStreamDecoder.messages(replay)) {
                converseFrames.accept(frames);
            } catch (IOException | RuntimeException e) {
                LOG.debugv(e, "bedrock-runtime stream failed after the response started: modelId={0}", modelId);
                replay.fail(e.getMessage());
            }
        };
    }

    /** The command's own InvokeModelWithResponseStream, its events written straight as the format's chunks. */
    Consumer<OutputStream> stream() {
        return backend.startStream(modelId, profileModelIds, converseRequest,
                (output, started) -> format.streamSink(mapper, modelId, body, output, started));
    }

    /** Writes each ConverseStream frame through {@code writer} as it arrives, and nothing once it has finished. */
    private final class Replay implements Consumer<AwsEventStreamDecoder.Message> {

        private final CliStreamWriter writer;

        Replay(CliStreamWriter writer) {
            this.writer = writer;
        }

        @Override
        public void accept(AwsEventStreamDecoder.Message message) {
            if (writer.isFinished() || !(mapper.readTree(message.payload()) instanceof ObjectNode payload)) {
                return;
            }
            if (message.isException()) {
                writer.writeException(message.headers().get(":exception-type"),
                        payload.path("message").stringValue(""), payload.path("stderr").stringValue(""));
                return;
            }
            try {
                writer.write(new CliProtocol.Event(message.type(), payload), 0);
            } catch (CliProtocol.ProtocolException e) {
                fail(e.getMessage());
            }
        }

        /** Ends the stream with {@code modelStreamErrorException}, unless it has already finished. */
        void fail(String message) {
            if (!writer.isFinished()) {
                writer.writeException(CliStreamWriter.STREAM_ERROR, message == null ? "The stream failed." : message);
            }
        }
    }
}
