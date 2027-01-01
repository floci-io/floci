package io.floci.aws.core.common;

import io.floci.core.xml.XmlBuilder;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;

/**
 * Reads a Query request into the JSON the same request has in the other protocols, and writes the XML of a JSON value.
 * {@code List.member.1.Name=a} is the member {@code Name} of the first element of {@code List}.
 */
public final class QueryJson {

    private static final String LIST_MARKER = "member";
    // Far deeper than any request shape, and shallow enough to read by recursion.
    private static final int DEEPEST_NAME = 32;

    /** The members or, by their number, the elements below a name, and the text of a name with none. */
    private static final class Branch {
        private final Map<String, Branch> children = new TreeMap<>();
        private String text;
    }

    private QueryJson() {
    }

    /**
     * {@code typeOf} tells the type of the member with a name; one that is no integer or boolean is read as a text.
     * A name nested deeper than any request shape is that of no member, and is left out as an unknown one.
     */
    public static ObjectNode read(MultivaluedMap<String, String> params, ObjectMapper mapper,
                                  UnaryOperator<String> typeOf) {
        Branch root = new Branch();
        params.forEach((name, values) -> {
            if (name.chars().filter(character -> character == '.').count() >= DEEPEST_NAME) {
                return;
            }
            Branch branch = root;
            for (String part : name.split("\\.")) {
                branch = branch.children.computeIfAbsent(part, ignored -> new Branch());
            }
            branch.text = values.getFirst();
        });
        ObjectNode request = mapper.createObjectNode();
        root.children.forEach((name, branch) -> request.set(name, toJson(name, branch, mapper, typeOf)));
        return request;
    }

    private static JsonNode toJson(String name, Branch branch, ObjectMapper mapper,
                                   UnaryOperator<String> typeOf) {
        Branch elements = branch.children.get(LIST_MARKER);
        if (elements != null) {
            Map<BigInteger, Branch> inOrder = new TreeMap<>();
            elements.children.forEach((index, element) -> {
                if (QueryConstraintCheck.isInteger(index)) {
                    inOrder.put(new BigInteger(index), element);
                }
            });
            return mapper.createArrayNode()
                    .addAll(inOrder.values().stream().map(element -> toJson(name, element, mapper, typeOf)).toList());
        }
        if (!branch.children.isEmpty()) {
            ObjectNode structure = mapper.createObjectNode();
            branch.children.forEach((member, child) -> structure.set(member, toJson(member, child, mapper, typeOf)));
            return structure;
        }
        return scalar(typeOf.apply(name), branch.text, mapper);
    }

    /** A text that is no value of its type stays a text, for the check of the request to refuse. */
    private static JsonNode scalar(String type, String text, ObjectMapper mapper) {
        if ("integer".equals(type) && QueryConstraintCheck.isInteger(text)) {
            BigInteger number = new BigInteger(text.trim());
            return number.bitLength() < Integer.SIZE ? mapper.getNodeFactory().numberNode(number.intValue())
                    : mapper.getNodeFactory().numberNode(number);
        }
        if ("boolean".equals(type) && ("true".equals(text) || "false".equals(text))) {
            return mapper.getNodeFactory().booleanNode("true".equals(text));
        }
        return mapper.getNodeFactory().stringNode(text);
    }

    /**
     * Writes {@code value} in {@code element}, each scalar as its own text, with U+FFFD for a character XML cannot
     * carry.
     */
    public static void write(XmlBuilder xml, String element, JsonNode value) {
        write(xml, element, element, value, (member, scalar) -> scalar.asString());
    }

    /** As the other {@code write}, with the text {@code textOf} gives a member's name and scalar. */
    public static void write(XmlBuilder xml, String element, JsonNode value,
                             BiFunction<String, JsonNode, String> textOf) {
        write(xml, element, element, value, textOf);
    }

    /** {@code member} is the name the type of the value is known by, that of the list for an element. */
    private static void write(XmlBuilder xml, String element, String member, JsonNode value,
                              BiFunction<String, JsonNode, String> textOf) {
        if (value.isObject()) {
            xml.start(element);
            value.properties().forEach(child -> write(xml, child.getKey(), child.getKey(), child.getValue(), textOf));
            xml.end(element);
        } else if (value.isArray()) {
            xml.start(element);
            value.forEach(item -> write(xml, LIST_MARKER, member, item, textOf));
            xml.end(element);
        } else {
            xml.elem(element, XmlBuilder.cleaned(textOf.apply(member, value)));
        }
    }
}
