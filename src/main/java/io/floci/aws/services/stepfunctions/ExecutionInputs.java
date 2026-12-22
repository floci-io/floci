package io.floci.aws.services.stepfunctions;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import io.floci.aws.core.common.Jackson2Values;

import java.io.IOException;

/**
 * Reads a start request's input as AWS does: Jackson 2 with its default limits, up to the end of the first value.
 * AWS quotes that parser's message without its location, and words an empty input or a broken limit by itself.
 */
final class ExecutionInputs {

    private static final JsonFactory JACKSON2 = new JsonFactory();
    private static final String UNREADABLE = "Invalid execution input.";

    private ExecutionInputs() {
    }

    /** Why AWS refuses {@code input}, or {@code null} when it reads it. */
    static String problem(String input) {
        if (input == null) {
            return null;
        }
        try (JsonParser parser = JACKSON2.createParser(input)) {
            return Jackson2Values.readFirst(parser) ? null : UNREADABLE;
        } catch (StreamConstraintsException e) {
            return UNREADABLE;
        } catch (JsonProcessingException e) {
            return e.getOriginalMessage();
        } catch (IOException e) {
            return e.getMessage();
        }
    }
}
