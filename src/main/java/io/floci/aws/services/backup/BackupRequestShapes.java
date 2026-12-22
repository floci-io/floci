package io.floci.aws.services.backup;

import io.floci.aws.core.common.RequestShapeCheck;
import io.floci.aws.core.common.RequestShapeCheck.ByPosition;
import tools.jackson.databind.JsonNode;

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
 * goes. Only string members' scalars are checked; a structure, list or map of the wrong kind is refused too.
 */
final class BackupRequestShapes {

    static final String RESOURCE_NAME = "aws/backup-request-shapes.json";

    private static final RequestShapeCheck.Messages MESSAGES = new RequestShapeCheck.Messages(
            "SerializationException",
            "Start of structure or map found where not expected.",
            "Start of list found where not expected",
            ByPosition.same("Expected null"),
            ByPosition.same("Expected list or null"),
            ByPosition.same("Expected map or null"),
            "%s can not be converted to a %s",
            false,
            null,
            null,
            Set.of("string"));

    private static final RequestShapeCheck.Operations OPERATIONS =
            new RequestShapeCheck.Operations(RESOURCE_NAME, "Backup request shapes", MESSAGES);

    private BackupRequestShapes() {
    }

    /** Checks a Backup request body against the body shape of {@code operation}. */
    static void check(String operation, JsonNode request) {
        OPERATIONS.check(operation, request);
    }
}
