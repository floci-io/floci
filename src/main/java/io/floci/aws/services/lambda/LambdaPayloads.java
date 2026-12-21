package io.floci.aws.services.lambda;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.floci.aws.core.common.AwsException;

import java.io.IOException;

/**
 * Refuses an Invoke payload that is not JSON. AWS reads it with Jackson 2 and returns that parser's message, so this
 * reads it with Jackson 2 too, under the name length AWS allows.
 */
final class LambdaPayloads {

    private static final ObjectMapper JACKSON2 = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNameLength(131_072).build())
            .build());

    private LambdaPayloads() {
    }

    static void requireJson(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return;
        }
        String problem;
        try {
            problem = JACKSON2.readTree(payload).isMissingNode() ? "No payload content found" : null;
        } catch (IOException e) {
            problem = e.getMessage();
        }
        if (problem != null) {
            throw new AwsException("InvalidRequestContentException",
                    "Could not parse request body into json: Could not parse payload into json: " + problem, 400);
        }
    }
}
