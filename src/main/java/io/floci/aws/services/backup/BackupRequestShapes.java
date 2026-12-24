package io.floci.aws.services.backup;

import io.floci.aws.core.common.RequestShapeCheck;
import io.floci.aws.core.common.RequestShapeCheck.ByPosition;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Set;

/**
 * Rejects an AWS Backup request body member of the wrong JSON type before the operation reads it, as AWS's REST JSON
 * deserializer does, so a number or a boolean is never stored as a framework's name and a scalar {@code Formats} is
 * never read as no formats and defaulted to CSV. The body shapes come from the vendored
 * {@code aws/backup-request-shapes.json}, generated from botocore's Backup model by
 * {@code tools/aws/regen_backup_shapes.py}, and are walked by {@link RequestShapeCheck}.
 *
 * <p>The wording was probed on the framework and report plan operations: a {@code SerializationException} naming the
 * JSON token it could not convert to a String, "Expected list or null" for a scalar where a list goes, "Start of
 * structure or map found where not expected." for an object there, and "Expected null" for a scalar where a structure
 * goes. {@link #check} looks at string members' scalars only; a structure, list or map of the wrong kind is refused too.
 */
final class BackupRequestShapes {

    static final String RESOURCE_NAME = "aws/backup-request-shapes.json";

    /** The same wording, with an integer and a boolean member checked too, which AWS words "to an Integer". */
    private static final RequestShapeCheck.Messages EVERY_SCALAR = messages("STRING_VALUE can not be converted to an "
            + "Boolean", Set.of("string", "integer", "boolean"), Map.of("integer", "%s can not be converted to an %s",
            "boolean", "%s can not be converted to an %s"));

    private static final RequestShapeCheck.Operations OPERATIONS = operations(messages(null, Set.of("string"),
            Map.of()));
    private static final RequestShapeCheck.Operations EVERY_SCALAR_OPERATIONS = operations(EVERY_SCALAR);

    private static RequestShapeCheck.Messages messages(String invalidBoolean, Set<String> scalarTypes,
                                                       Map<String, String> conversionByType) {
        return new RequestShapeCheck.Messages(
                "SerializationException",
                "Start of structure or map found where not expected.",
                "Start of list found where not expected",
                ByPosition.same("Expected null"),
                ByPosition.same("Expected list or null"),
                ByPosition.same("Expected map or null"),
                "%s can not be converted to a %s",
                false,
                invalidBoolean,
                null,
                scalarTypes,
                Map.of(),
                conversionByType,
                false);
    }

    private static RequestShapeCheck.Operations operations(RequestShapeCheck.Messages messages) {
        return new RequestShapeCheck.Operations(RESOURCE_NAME, "Backup request shapes", messages);
    }

    private BackupRequestShapes() {
    }

    /** Checks a Backup request body against the body shape of {@code operation}. */
    static void check(String operation, JsonNode request) {
        OPERATIONS.check(operation, request);
    }

    /**
     * The same check, with integer and boolean members included: the restore testing and Region settings operations,
     * where AWS was probed to refuse text in either.
     */
    static void checkEveryScalar(String operation, JsonNode request) {
        EVERY_SCALAR_OPERATIONS.check(operation, request);
    }
}
