package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.SmithyValidationErrors.Violations;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

import static io.floci.aws.services.dynamodb.DynamoDbService.invalidParameter;

/** The limits of a read request that DynamoDB checks before it looks up the table. */
final class DynamoDbReadMembers {

    private static final int MAX_TOTAL_SEGMENTS = 1_000_000;
    private static final int MAX_ATTRIBUTE_NAME_BYTES = 65_535;

    private record Limits(int min, int max) {}

    private static final Map<String, Limits> LENGTHS = Map.of(
            "AttributesToGet", new Limits(DynamoDbConditionKeyMembers.attributesToGetMinimum(), Integer.MAX_VALUE),
            "IndexName", new Limits(DynamoDbTableNames.MIN_NAME_LENGTH, DynamoDbTableNames.MAX_NAME_LENGTH),
            "TableName", new Limits(1, 1024));
    private static final Map<String, Limits> RANGES = Map.of(
            "Limit", new Limits(1, Integer.MAX_VALUE),
            "Segment", new Limits(0, MAX_TOTAL_SEGMENTS - 1),
            "TotalSegments", new Limits(1, MAX_TOTAL_SEGMENTS));

    private DynamoDbReadMembers() {}

    static void requireWithinLimits(JsonNode request, String... members) {
        List<String> violations = Stream.of(members)
                .map(member -> violation(request, member, member, Violations.WITHOUT_VALUES))
                .filter(Objects::nonNull).toList();
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    /** The violation of one member as the older validator words it, or {@code null}. */
    static String olderViolation(JsonNode request, String member) {
        return violation(request, member, NativeDynamoDbJsonHandler.decapitalize(member), Violations.QUOTED);
    }

    private static String violation(JsonNode request, String member, String path, Violations wording) {
        if (!request.hasNonNull(member)) {
            return null;
        }
        JsonNode value = request.get(member);
        Limits range = RANGES.get(member);
        if (range != null) {
            return wording.outOfRange(path, JsonNodes.asInt(value, 0), range.min(), range.max());
        }
        Limits length = LENGTHS.get(member);
        return value.isArray()
                ? wording.sizeOutOfRange(path, "[]", value.size(), length.min(), length.max())
                : wording.lengthOutOfRange(path, JsonNodes.asText(value), length.min(), length.max());
    }

    static void requireAttributeNames(JsonNode attributesToGet) {
        Set<String> names = new HashSet<>();
        for (JsonNode attribute : attributesToGet) {
            String name = attribute.isNull() ? "" : JsonNodes.asText(attribute);
            DynamoDbAttributeValueValidator.requireName(name);
            if (MAX_ATTRIBUTE_NAME_BYTES < name.getBytes(StandardCharsets.UTF_8).length) {
                throw new AwsException("ValidationException",
                        "Attribute name is too large, must be less than 65536 bytes", 400);
            }
            if (!names.add(name)) {
                throw invalidParameter("Duplicate value in attribute name: " + name);
            }
        }
    }
}
