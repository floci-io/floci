package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.QueryConstraintCheck;
import io.floci.aws.core.common.XmlBuilder;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;

/**
 * Reads a Query request into the JSON the same request has in the other protocols, and writes the XML of a JSON answer.
 * {@code List.member.1.Name=a} is the member {@code Name} of the first element of {@code List}. The generated types of
 * {@link CloudWatchRequestShapes} tell which texts are numbers, booleans and times.
 */
final class CloudWatchQueryJson {

    private static final String LIST_MARKER = "member";

    /** The members or, by their number, the elements below a name, and the text of a name with none. */
    private static final class Branch {
        private final Map<String, Branch> children = new TreeMap<>();
        private String text;
    }

    private CloudWatchQueryJson() {
    }

    static ObjectNode read(MultivaluedMap<String, String> params, ObjectMapper mapper) {
        Branch root = new Branch();
        params.forEach((name, values) -> {
            Branch branch = root;
            for (String part : name.split("\\.")) {
                branch = branch.children.computeIfAbsent(part, ignored -> new Branch());
            }
            branch.text = values.getFirst();
        });
        ObjectNode request = mapper.createObjectNode();
        root.children.forEach((name, branch) -> request.set(name, toJson(name, branch, mapper)));
        return request;
    }

    private static JsonNode toJson(String name, Branch branch, ObjectMapper mapper) {
        Branch elements = branch.children.get(LIST_MARKER);
        if (elements != null) {
            Map<BigInteger, Branch> inOrder = new TreeMap<>();
            elements.children.forEach((index, element) -> {
                if (QueryConstraintCheck.isInteger(index)) {
                    inOrder.put(new BigInteger(index), element);
                }
            });
            return mapper.createArrayNode()
                    .addAll(inOrder.values().stream().map(element -> toJson(name, element, mapper)).toList());
        }
        if (!branch.children.isEmpty()) {
            ObjectNode structure = mapper.createObjectNode();
            branch.children.forEach((member, child) -> structure.set(member, toJson(member, child, mapper)));
            return structure;
        }
        return scalar(CloudWatchRequestShapes.memberType(name), branch.text, mapper);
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

    static String toXml(ObjectNode answer) {
        XmlBuilder xml = new XmlBuilder();
        answer.properties().forEach(member -> write(xml, member.getKey(), member.getKey(), member.getValue()));
        return xml.build();
    }

    /** Writes {@code value} in {@code element}, where {@code member} is the name its type is known by. */
    private static void write(XmlBuilder xml, String element, String member, JsonNode value) {
        if (value.isObject()) {
            xml.start(element);
            value.properties().forEach(child -> write(xml, child.getKey(), child.getKey(), child.getValue()));
            xml.end(element);
        } else if (value.isArray()) {
            xml.start(element);
            value.forEach(item -> write(xml, LIST_MARKER, member, item));
            xml.end(element);
        } else if ("timestamp".equals(CloudWatchRequestShapes.memberType(member))) {
            Instant time = CloudWatchMetricsJsonHandler.parseInstantNode(value);
            xml.elem(element, String.valueOf(time));
        } else {
            xml.elem(element, value.asString());
        }
    }
}
