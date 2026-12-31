package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsEventStreamDecoder;
import io.floci.aws.core.common.AwsEventStreamWriter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ConverseResponseFieldsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SUPPLIED = """
            {"stop_sequence": "###", "usage": {"output_tokens": 5, "input_tokens": 3}, "unrequested": true}
            """;

    @Test
    void converse_keepsOnlyTheRequestedFieldsTheAnswerHas() {
        ObjectNode response = fields("[\"/usage/output_tokens\", \"/stop_sequence\"]").converse(answer(SUPPLIED));

        assertEquals(json("{\"usage\": {\"output_tokens\": 5}, \"stop_sequence\": \"###\"}"),
                response.get("additionalModelResponseFields"));
        assertEquals("stop_sequence", response.path("stopReason").stringValue());
    }

    @Test
    void converse_answersARequestedStopSequenceTheAnswerLacksAsNull() {
        ObjectNode response = fields("[\"/stop_sequence\"]").converse(answer(null));

        assertEquals(json("{\"stop_sequence\": null}"), response.get("additionalModelResponseFields"));
    }

    @Test
    void converse_dropsTheFieldsWhenNoneAreRequested() {
        assertFalse(fields(null).converse(answer(SUPPLIED)).has("additionalModelResponseFields"));
        assertFalse(fields("[]").converse(answer(SUPPLIED)).has("additionalModelResponseFields"));
    }

    @Test
    void converse_dropsTheFieldsWhenNoRequestedPointerIsInTheAnswer() {
        assertFalse(fields("[\"/stop_reason\"]").converse(answer(SUPPLIED)).has("additionalModelResponseFields"));
        assertFalse(fields("[\"/nope\"]").converse(answer(SUPPLIED)).has("additionalModelResponseFields"));
    }

    @Test
    void converse_keepsTheWholeAncestorOfOverlappingPathsInEitherOrder() {
        JsonNode wholeUsage = json("{\"usage\": {\"output_tokens\": 5, \"input_tokens\": 3}}");

        assertEquals(wholeUsage, fields("[\"/usage/output_tokens\", \"/usage\"]").converse(answer(SUPPLIED))
                .get("additionalModelResponseFields"));
        assertEquals(wholeUsage, fields("[\"/usage\", \"/usage/output_tokens\"]").converse(answer(SUPPLIED))
                .get("additionalModelResponseFields"));
    }

    @Test
    void converse_keepsAWholeArrayAncestorOfOverlappingPathsInEitherOrder() {
        String supplied = "{\"choices\": [{\"text\": \"a\"}]}";
        JsonNode wholeChoices = json(supplied);

        assertEquals(wholeChoices, fields("[\"/choices\", \"/choices/0/text\"]").converse(answer(supplied))
                .get("additionalModelResponseFields"));
        assertEquals(wholeChoices, fields("[\"/choices/0/text\", \"/choices\"]").converse(answer(supplied))
                .get("additionalModelResponseFields"));
    }

    @Test
    void converse_rebuildsAnArrayIndexAsAnObjectKey() {
        ObjectNode response = fields("[\"/choices/0/text\"]")
                .converse(answer("{\"choices\": [{\"text\": \"a\", \"extra\": 1}]}"));

        assertEquals(json("{\"choices\": {\"0\": {\"text\": \"a\"}}}"), response.get("additionalModelResponseFields"));
    }

    @Test
    void stream_passesOnBytesThatNeverFormAFrame() {
        byte[] corrupt = {0, 0, 0, 1, 9, 9};
        ByteArrayOutputStream written = new ByteArrayOutputStream();

        fields("[\"/stop_sequence\"]").stream(out -> {
            try {
                out.write(corrupt, 0, 3);
                out.write(corrupt, 3, 3);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, MAPPER).accept(written);

        assertArrayEquals(corrupt, written.toByteArray());
    }

    @Test
    void of_rejectsAPathThatIsNotAJsonPointerByItsIndex() {
        AwsException error = assertThrows(AwsException.class,
                () -> fields("[\"/no_such_field\", \"no_such_field\"]"));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals("The additionalModelResponseFieldPaths field contains an invalid JSON pointer at index 1. "
                + "Correct the JSON pointer at index 1 and try again.", error.getMessage());
    }

    @Test
    void of_rejectsAnEmptyPointer() {
        AwsException error = assertThrows(AwsException.class, () -> fields("[\"\"]"));

        assertEquals(400, error.getHttpStatus());
        assertEquals("The additionalModelResponseFieldPaths field contains an invalid JSON pointer at index 0. "
                + "Correct the JSON pointer at index 0 and try again.", error.getMessage());
    }

    @Test
    void of_acceptsATildeThatIsNotAnEscapeAsBedrockDoes() {
        assertFalse(fields("[\"/name~2\", \"/name~\", \"/x~3y\", \"/~\"]").converse(answer(SUPPLIED))
                .has("additionalModelResponseFields"));
    }

    @Test
    void stream_keepsTheRequestedFieldsButNeverTheStopSequence() {
        List<AwsEventStreamDecoder.Message> messages = stream(
                fields("[\"/usage/output_tokens\", \"/stop_sequence\"]"), SUPPLIED, false);

        assertEquals(json("{\"stopReason\": \"stop_sequence\", "
                + "\"additionalModelResponseFields\": {\"usage\": {\"output_tokens\": 5}}}"), stop(messages));
        assertFalse(stop(stream(fields("[\"/stop_sequence\"]"), SUPPLIED, false))
                .has("additionalModelResponseFields"));
        assertFalse(stop(stream(fields(null), SUPPLIED, false)).has("additionalModelResponseFields"));
    }

    @Test
    void stream_passesTheOtherEventsThroughUnchangedEvenWhenWrittenByteByByte() {
        ConverseResponseFields fields = fields("[\"/stop_sequence\"]");
        ByteArrayOutputStream original = new ByteArrayOutputStream();
        events(SUPPLIED).accept(original);

        List<AwsEventStreamDecoder.Message> filtered = stream(fields, SUPPLIED, true);

        List<AwsEventStreamDecoder.Message> expected = AwsEventStreamDecoder.decode(original.toByteArray());
        assertEquals(expected.size(), filtered.size());
        for (int i = 0; i < expected.size(); i++) {
            if (!"messageStop".equals(expected.get(i).type())) {
                assertArrayEquals(expected.get(i).encode(), filtered.get(i).encode());
            }
        }
        assertEquals(json("{\"stopReason\": \"stop_sequence\"}"), stop(filtered));
    }

    private static ConverseResponseFields fields(String paths) {
        ObjectNode request = MAPPER.createObjectNode();
        if (paths != null) {
            request.set("additionalModelResponseFieldPaths", json(paths));
        }
        return ConverseResponseFields.of(request);
    }

    private static ObjectNode answer(String additional) {
        ObjectNode response = (ObjectNode) json("""
                {"output": {"message": {"role": "assistant", "content": [{"text": "1 2 3"}]}},
                 "stopReason": "stop_sequence", "usage": {"inputTokens": 3, "outputTokens": 5, "totalTokens": 8}}
                """);
        if (additional != null) {
            response.set("additionalModelResponseFields", json(additional));
        }
        return response;
    }

    private static Consumer<OutputStream> events(String additional) {
        return out -> {
            AwsEventStreamWriter.writeEvent(MAPPER, out, "messageStart", MAPPER.createObjectNode().put("role",
                    "assistant"));
            ObjectNode delta = MAPPER.createObjectNode().put("contentBlockIndex", 0);
            delta.putObject("delta").put("text", "1 2 3");
            AwsEventStreamWriter.writeEvent(MAPPER, out, "contentBlockDelta", delta);
            ObjectNode stop = MAPPER.createObjectNode().put("stopReason", "stop_sequence");
            stop.set("additionalModelResponseFields", json(additional));
            AwsEventStreamWriter.writeEvent(MAPPER, out, "messageStop", stop);
            AwsEventStreamWriter.writeEvent(MAPPER, out, "metadata", MAPPER.createObjectNode());
        };
    }

    private static List<AwsEventStreamDecoder.Message> stream(ConverseResponseFields fields, String additional,
            boolean byteByByte) {
        ByteArrayOutputStream written = new ByteArrayOutputStream();
        OutputStream target = byteByByte ? new OutputStream() {
            @Override
            public void write(int b) {
                written.write(b);
            }
        } : written;
        Consumer<OutputStream> source = byteByByte ? out -> {
            ByteArrayOutputStream whole = new ByteArrayOutputStream();
            events(additional).accept(whole);
            try {
                for (byte b : whole.toByteArray()) {
                    out.write(b);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        } : events(additional);
        fields.stream(source, MAPPER).accept(target);
        return AwsEventStreamDecoder.decode(written.toByteArray());
    }

    private static JsonNode stop(List<AwsEventStreamDecoder.Message> messages) {
        return messages.stream().filter(message -> "messageStop".equals(message.type()))
                .map(message -> MAPPER.readTree(message.payload())).findFirst().orElseThrow();
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}
