package io.floci.aws.services.kms;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestShapeModel;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What KMS's requests take, from the vendored {@code aws/kms-request-shapes.json}, generated from botocore's KMS
 * model by {@code tools/aws/regen_kms_shapes.py}: each operation's input members and the ones it requires, and its
 * {@code keyIdentifiers}, the shape of a KMS key identifier and the members KMS refuses an alias in, each documented
 * as naming the key by its "key ID or key ARN" alone, of an operation the model gives {@code InvalidArnException}.
 */
final class KmsRequestShapes {

    private static final String RESOURCE = "aws/kms-request-shapes.json";
    private static final String DESCRIPTION = "KMS request shapes";

    private record KeyIdentifiers(String shape, Map<String, List<String>> aliasRefused) {
    }

    private static final class Holder {
        static final RequestShapeModel MODEL = RequestShapeModel.load(RESOURCE, DESCRIPTION);
        static final KeyIdentifiers KEYS = VendoredResources.read(RESOURCE, DESCRIPTION,
                in -> keyIdentifiers(JacksonConfig.jsonMapper().readTree(in)));
    }

    private KmsRequestShapes() {
    }

    /** Whether the input of {@code operation} has the member {@code member}. */
    static boolean takes(String operation, String member) {
        RequestShapeModel.Shape input = input(operation);
        return input != null && input.members().containsKey(member);
    }

    /** The key identifier members the input of {@code operation} requires, in the order the model requires them. */
    static List<String> requiredKeyMembers(String operation) {
        RequestShapeModel.Shape input = input(operation);
        if (input == null || input.required() == null) {
            return List.of();
        }
        List<String> members = new ArrayList<>();
        for (String member : input.required()) {
            if (Holder.KEYS.shape().equals(input.members().get(member))) {
                members.add(member);
            }
        }
        return members;
    }

    /** The members of {@code operation}'s input KMS refuses an alias in. */
    static List<String> aliasRefused(String operation) {
        return Holder.KEYS.aliasRefused().getOrDefault(operation, List.of());
    }

    private static RequestShapeModel.Shape input(String operation) {
        String input = Holder.MODEL.operations().get(operation);
        return input == null ? null : Holder.MODEL.shapes().get(input);
    }

    private static KeyIdentifiers keyIdentifiers(JsonNode root) {
        JsonNode section = root.path("keyIdentifiers");
        String shape = JsonNodes.asText(section.path("shape"), "");
        if (shape.isEmpty() || !section.path("aliasRefused").isObject()) {
            throw new IllegalStateException(RESOURCE + " has malformed key identifiers");
        }
        Map<String, List<String>> refused = new HashMap<>();
        section.path("aliasRefused").properties().forEach(operation -> {
            List<String> members = new ArrayList<>();
            operation.getValue().forEach(member -> members.add(JsonNodes.asText(member)));
            refused.put(operation.getKey(), List.copyOf(members));
        });
        return new KeyIdentifiers(shape, Map.copyOf(refused));
    }
}
