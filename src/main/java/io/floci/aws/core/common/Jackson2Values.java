package io.floci.aws.core.common;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import java.io.IOException;

/** Reads JSON as AWS services built on Jackson 2 read it, so a refusal can quote that parser's message. */
public final class Jackson2Values {

    private Jackson2Values() {
    }

    /**
     * Reads the first value from {@code parser} and leaves anything after it unread.
     *
     * @return {@code false} when the input holds no value
     */
    public static boolean readFirst(JsonParser parser) throws IOException {
        JsonToken token = parser.nextToken();
        if (token == null) {
            return false;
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
        return true;
    }
}
