package io.floci.aws.services.scheduler;

import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.io.NumberInput;
import io.floci.aws.core.common.RequestShapeModel;

import java.io.IOException;

/**
 * Converts JSON to an SDK request shape as Jackson 2's data binding does, for the place of the first value it refuses.
 * A value of the wrong type is refused where it starts, an unknown member or an integer out of range where the parser
 * stands after it.
 */
final class ShapeConversion {

    private final RequestShapeModel model;
    private final JsonParser parser;

    private ShapeConversion(RequestShapeModel model, JsonParser parser) {
        this.model = model;
        this.parser = parser;
    }

    /** Converts the value {@code parser} is at, or fails with the location of the problem. */
    static void convert(RequestShapeModel model, String shapeName, JsonParser parser) throws IOException {
        new ShapeConversion(model, parser).convert(shapeName);
    }

    private void convert(String shapeName) throws IOException {
        JsonToken token = parser.currentToken();
        if (token == JsonToken.VALUE_NULL) {
            return;
        }
        RequestShapeModel.Shape shape = model.shapes().get(shapeName);
        switch (shape.type()) {
            case "structure" -> convertStructure(shape);
            case "list" -> convertList(shape);
            case "integer" -> convertInteger();
            case "string" -> require(token != null && token.isScalarValue());
            default -> throw new IllegalStateException("No conversion for the " + shape.type() + " " + shapeName);
        }
    }

    private void convertStructure(RequestShapeModel.Shape shape) throws IOException {
        require(parser.currentToken() == JsonToken.START_OBJECT);
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String member = shape.members().get(parser.currentName());
            parser.nextToken();
            if (member == null) {
                throw refusal(parser.currentLocation());
            }
            convert(member);
        }
    }

    private void convertList(RequestShapeModel.Shape shape) throws IOException {
        require(parser.currentToken() == JsonToken.START_ARRAY);
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            convert(shape.element());
        }
    }

    private void convertInteger() throws IOException {
        JsonToken token = parser.currentToken();
        if (token.isNumeric()) {
            parser.getIntValue();
        } else {
            require(token == JsonToken.VALUE_STRING && isInteger(parser.getText().trim()));
        }
    }

    private static boolean isInteger(String text) {
        if (text.isEmpty() || "null".equals(text)) {
            return true;
        }
        try {
            long value = NumberInput.parseLong(text);
            return value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private void require(boolean converts) throws JsonParseException {
        if (!converts) {
            throw refusal(parser.currentTokenLocation());
        }
    }

    private JsonParseException refusal(JsonLocation location) {
        return new JsonParseException(parser, "Not convertible", location);
    }
}
