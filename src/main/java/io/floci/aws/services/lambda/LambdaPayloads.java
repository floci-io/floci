package io.floci.aws.services.lambda;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import io.floci.aws.core.common.AwsException;

import java.io.IOException;

/**
 * Refuses an Invoke payload that is not JSON. AWS reads it with Jackson 2 and returns that parser's message, so this
 * reads it with Jackson 2 too, under the name length AWS allows.
 */
public final class LambdaPayloads {

    private static final JsonFactory JACKSON2 = JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNameLength(131_072).build())
            .build();

    private LambdaPayloads() {
    }

    public static void requireJson(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return;
        }
        String problem;
        try {
            problem = firstValueProblem(payload);
        } catch (IOException e) {
            problem = e.getMessage();
        }
        if (problem != null) {
            throw new AwsException("InvalidRequestContentException",
                    "Could not parse request body into json: Could not parse payload into json: " + problem, 400);
        }
    }

    private static String firstValueProblem(byte[] payload) throws IOException {
        try (JsonParser parser = JACKSON2.createParser(payload)) {
            JsonToken token = parser.nextToken();
            if (token == null) {
                return "No payload content found";
            }
            int depth = 0;
            do {
                if (token == JsonToken.VALUE_STRING) {
                    // The parser decodes a string only when asked, and a malformed one must still fail.
                    parser.getText();
                } else if (token.isStructStart()) {
                    depth++;
                } else if (token.isStructEnd()) {
                    depth--;
                }
                token = depth > 0 ? parser.nextToken() : null;
            } while (token != null);
            return null;
        }
    }
}
