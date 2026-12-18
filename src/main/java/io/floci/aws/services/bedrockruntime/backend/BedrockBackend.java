package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.AwsException;
import tools.jackson.databind.node.ObjectNode;

import java.io.OutputStream;
import java.util.function.Consumer;

/**
 * Executes Bedrock Runtime Converse/InvokeModel requests against a concrete backend
 * (a hardcoded stub, a proxy to a real OpenAI-compatible model endpoint, or a local command).
 */
public interface BedrockBackend {

    ObjectNode converse(String modelId, ObjectNode bedrockRequest);

    InvokeModelResult invokeModel(String modelId, byte[] body);

    Consumer<OutputStream> converseStream(String modelId, ObjectNode bedrockRequest);

    /**
     * Answers InvokeModelWithResponseStream: the returned consumer writes the
     * {@code application/vnd.amazon.eventstream} response body. A failure found before it is returned
     * is thrown as an {@link AwsException}, so the caller gets a regular HTTP error.
     *
     * <p>Only the {@code cli} backend implements it. This default rejects the request with 501
     * {@code UnsupportedOperationException}, the answer every backend gave before.
     */
    default Consumer<OutputStream> invokeModelWithResponseStream(String modelId, byte[] body) {
        throw new AwsException("UnsupportedOperationException",
                "InvokeModelWithResponseStream is not supported by Floci yet. "
                        + "Use InvokeModel or Converse instead.", 501);
    }
}
