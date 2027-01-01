package io.floci.aws.services.organizations;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestShapeCheck;
import io.floci.aws.core.common.RequestShapeCheck.ByPosition;
import io.floci.aws.core.common.RequestShapeModel;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Rejects an Organizations request member of the wrong JSON type before the operation reads it. The
 * input shapes come from the vendored {@code aws/organizations-request-shapes.json}, generated from
 * botocore's Organizations model by {@code tools/aws/regen_organizations_shapes.py}, and are walked by
 * {@link RequestShapeCheck}.
 *
 * <p>Organizations' own answers have not been measured. The SerializationException and its wording are
 * those DynamoDB's deserializer gives, and the JSON 1.1 dispatcher already answers a body that is not a
 * JSON object with a SerializationException. Only strings and integers are checked, the only scalars in
 * the requests of the operations Floci serves.
 *
 * <p>The same file holds, under {@code enums}, the values of every enum among those shapes as botocore orders them,
 * which {@link #enumValues} reads.
 */
final class OrganizationsRequestShapes {

    private static final String UNKNOWN_ERROR = "UnknownError";
    private static final ByPosition SCALAR_FOR_CONTAINER = new ByPosition("Unexpected field type", UNKNOWN_ERROR);

    private static final RequestShapeCheck.Messages MESSAGES = new RequestShapeCheck.Messages(
            "SerializationException",
            "Start of structure or map found where not expected",
            UNKNOWN_ERROR,
            new ByPosition("Unexpected field type", "Unexpected value type in payload"),
            SCALAR_FOR_CONTAINER,
            SCALAR_FOR_CONTAINER,
            "%s cannot be converted to %s",
            true,
            null,
            null,
            Set.of("string", "integer"));

    private static final String RESOURCE = "aws/organizations-request-shapes.json";

    private static final class Holder {
        static final RequestShapeModel MODEL = RequestShapeModel.load(RESOURCE, "Organizations request shapes");
    }

    private static final class Enums {
        static final Map<String, List<String>> VALUES = VendoredResources.read(RESOURCE,
                "Organizations enums", in -> read(JacksonConfig.jsonMapper().readTree(in)));

        private static Map<String, List<String>> read(JsonNode root) {
            Map<String, List<String>> values = new HashMap<>();
            for (Map.Entry<String, JsonNode> shape : root.path("enums").properties()) {
                List<String> listed = new ArrayList<>();
                shape.getValue().forEach(value -> listed.add(JsonNodes.asText(value)));
                values.put(shape.getKey(), List.copyOf(listed));
            }
            return Map.copyOf(values);
        }
    }

    private OrganizationsRequestShapes() {
    }

    /** The values botocore's enum {@code shape} admits, in the order it lists them. */
    static List<String> enumValues(String shape) {
        List<String> values = Enums.VALUES.get(shape);
        if (values == null || values.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " has no enum " + shape);
        }
        return values;
    }

    /** Checks a request body against the input shape of {@code operation}, if the operation takes input. */
    static void check(String operation, JsonNode request) {
        String input = Holder.MODEL.operations().get(operation);
        if (input != null) {
            RequestShapeCheck.check(Holder.MODEL, input, request, MESSAGES);
        }
    }
}
