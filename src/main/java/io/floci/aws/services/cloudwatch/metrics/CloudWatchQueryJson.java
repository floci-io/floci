package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.QueryJson;
import io.floci.aws.core.common.XmlBuilder;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@link QueryJson} with the generated types of {@link CloudWatchRequestShapes}, which tell which texts are numbers,
 * booleans and times.
 */
final class CloudWatchQueryJson {

    private CloudWatchQueryJson() {
    }

    static ObjectNode read(MultivaluedMap<String, String> params, ObjectMapper mapper) {
        return QueryJson.read(params, mapper, CloudWatchRequestShapes::memberType);
    }

    static String toXml(ObjectNode answer) {
        XmlBuilder xml = new XmlBuilder();
        answer.properties().forEach(member ->
                QueryJson.write(xml, member.getKey(), member.getValue(), CloudWatchQueryJson::text));
        return xml.build();
    }

    private static String text(String member, JsonNode value) {
        return "timestamp".equals(CloudWatchRequestShapes.memberType(member))
                ? String.valueOf(CloudWatchMetricsJsonHandler.parseInstantNode(value)) : value.asString();
    }
}
