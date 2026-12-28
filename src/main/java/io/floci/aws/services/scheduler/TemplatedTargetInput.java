package io.floci.aws.services.scheduler;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Jackson2Values;
import io.floci.aws.services.ecs.container.EcsRequestShapes;

import java.io.IOException;

/**
 * What CreateSchedule and UpdateSchedule check of the {@code Input} of a templated target that takes JSON. AWS reads
 * the whole text with Jackson 2, any number of values, and quotes that parser's location. After the target's parameters
 * it converts the Input of an ECS target to the RunTask {@code overrides}.
 */
final class TemplatedTargetInput {

    private static final JsonFactory JACKSON2 = new JsonFactory();
    private static final String NOT_JSON = "Input for the target is not a valid JSON text.";

    private TemplatedTargetInput() {
    }

    static void requireJson(String targetArn, String input) {
        if (input == null || !takesJson(targetArn)) {
            return;
        }
        String problem = problem(input);
        if (problem != null) {
            throw new AwsException("ValidationException", problem, 400);
        }
    }

    private static boolean isEcs(String targetArn) {
        return AwsArnUtils.isArnFor(targetArn, "ecs");
    }

    private static boolean takesJson(String targetArn) {
        return AwsArnUtils.isArnFor(targetArn, "lambda")
                || AwsArnUtils.isArnFor(targetArn, "states")
                || AwsArnUtils.isArnFor(targetArn, "events")
                || isEcs(targetArn);
    }

    private static String problem(String input) {
        // AWS refuses exactly this text. " null " and "null {}" pass.
        if ("null".equals(input)) {
            return NOT_JSON;
        }
        try (JsonParser parser = JACKSON2.createParser(input)) {
            Jackson2Values.readAll(parser);
            return null;
        } catch (StreamConstraintsException e) {
            return NOT_JSON;
        } catch (JsonProcessingException e) {
            return "JSON syntax error in input for the target: " + e.getLocation();
        } catch (IOException e) {
            return NOT_JSON;
        }
    }

    /** AWS converts the first value only. */
    static void requireTaskOverride(String targetArn, String input) {
        if (input == null || !isEcs(targetArn)) {
            return;
        }
        try (JsonParser parser = JACKSON2.createParser(input)) {
            if (parser.nextToken() == JsonToken.VALUE_NULL) {
                throw new AwsException("InternalServerException",
                        "Unexpected error occurred while processing the request. Please try again.", 500);
            }
            ShapeConversion.convert(EcsRequestShapes.model(), "TaskOverride", parser);
        } catch (JsonProcessingException e) {
            throw new AwsException("ValidationException",
                    "Unable to convert target input to TaskOverride, JSON syntax error in input: " + e.getLocation(),
                    400);
        } catch (IOException e) {
            throw new AwsException("ValidationException", NOT_JSON, 400);
        }
    }
}
