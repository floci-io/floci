package io.floci.aws.services.scheduler;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;

import java.io.IOException;

/**
 * What CreateSchedule and UpdateSchedule check of the {@code Input} of a templated target that takes JSON. AWS reads
 * the whole text with Jackson 2, any number of values, and quotes that parser's location.
 */
final class TemplatedTargetInput {

    private static final JsonFactory JACKSON2 = new JsonFactory();
    private static final String NOT_JSON = "Input for the target is not a valid JSON text.";

    private TemplatedTargetInput() {
    }

    static void requireValid(String targetArn, String input) {
        if (input == null || !takesJson(targetArn)) {
            return;
        }
        String problem = problem(input);
        if (problem != null) {
            throw new AwsException("ValidationException", problem, 400);
        }
    }

    private static boolean takesJson(String targetArn) {
        return AwsArnUtils.isArnFor(targetArn, "lambda")
                || AwsArnUtils.isArnFor(targetArn, "states")
                || AwsArnUtils.isArnFor(targetArn, "events")
                || AwsArnUtils.isArnFor(targetArn, "ecs");
    }

    private static String problem(String input) {
        // AWS refuses exactly this text. " null " and "null {}" pass.
        if ("null".equals(input)) {
            return NOT_JSON;
        }
        try (JsonParser parser = JACKSON2.createParser(input)) {
            for (JsonToken token = parser.nextToken(); token != null; token = parser.nextToken()) {
                if (token == JsonToken.VALUE_STRING) {
                    // The parser decodes a string only when asked, and a malformed one must still fail.
                    parser.getText();
                }
            }
            return null;
        } catch (StreamConstraintsException e) {
            return NOT_JSON;
        } catch (JsonProcessingException e) {
            return "JSON syntax error in input for the target: " + e.getLocation();
        } catch (IOException e) {
            return NOT_JSON;
        }
    }
}
