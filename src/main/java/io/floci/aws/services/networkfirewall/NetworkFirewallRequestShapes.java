package io.floci.aws.services.networkfirewall;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestConstraintCheck;
import io.floci.aws.core.common.SmithyValidationErrors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * The modeled paging constraints of {@code ListTagsForResource}, and every constraint of the operations
 * {@link #check} reads, vendored by
 * {@code tools/aws/regen_network_firewall_shapes.py} and read through the shared
 * {@link RequestConstraintCheck}: {@code MaxResults} between 0 and 100, {@code NextToken} between 1
 * and 4096 characters.
 *
 * <p>AWS answers a value the model rules out from its validation layer, before the operation runs, so
 * an out-of-range page size on an ARN that names nothing is a validation error rather than the
 * {@code ResourceNotFoundException} the listing would raise. Network Firewall words it the way the
 * Smithy layer does everywhere: {@code com.amazon.coral.validate#ValidationException} carrying
 * {@code 1 validation error detected: Value at 'maxResults' failed to satisfy constraint: Member must
 * have value less than or equal to 100}, naming the member without echoing its value.
 *
 * <p>{@code ResourceArn} is not checked here, and neither is a member's JSON type: this service words a
 * missing or untaggable ARN and an unparseable number as {@code InvalidRequestException}, which is what
 * its captures record for those, and no capture of this action says what the validation layer answers
 * for a value of the wrong type. The model's {@code PaginationToken} pattern stays out of the vendored
 * file for the reason {@code tools/aws/regen_network_firewall_shapes.py} records: the cursors this
 * listing mints are base64url, and a tag key as ordinary as {@code ab~} makes one of them fall outside it.
 */
final class NetworkFirewallRequestShapes {

    private static final String VALIDATION_CODE = "com.amazon.coral.validate#ValidationException";
    private static final String OPERATION = "ListTagsForResource";

    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.load(
            "aws/network-firewall-request-shapes.json", "Network Firewall request shapes", messages());

    private NetworkFirewallRequestShapes() {
    }

    /** Refuses a request of {@code operation}, one of those vendored whole, that breaks its model. */
    static void check(String operation, JsonNode request) {
        List<String> violations = CHECK.violations(operation, request);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.exception(VALIDATION_CODE, violations);
        }
    }

    /** Refuses a {@code MaxResults} or {@code NextToken} outside the modeled bounds. */
    static void checkListTagsForResource(JsonNode request) {
        if (request == null) {
            return;
        }
        ObjectNode modeled = JsonNodeFactory.instance.objectNode();
        JsonNode maxResults = request.get("MaxResults");
        if (maxResults != null && maxResults.isIntegralNumber() && JsonNodes.canConvertToInt(maxResults)) {
            modeled.set("MaxResults", maxResults);
        }
        JsonNode nextToken = request.get("NextToken");
        if (nextToken != null && nextToken.isString()) {
            modeled.set("NextToken", nextToken);
        }
        if (!modeled.isEmpty()) {
            CHECK.check(OPERATION, modeled);
        }
    }

    private static RequestConstraintCheck.Messages messages() {
        return new RequestConstraintCheck.Messages() {
            @Override
            public AwsException type(String path, String type) {
                return refuse(path, "Member must be an " + type);
            }

            @Override
            public AwsException bounds(String path, String type, Long min, Long max, Number size) {
                boolean measured = "integer".equals(type) || "long".equals(type);
                boolean below = min != null && size.longValue() < min;
                return refuse(path, "Member must have " + (measured ? "value" : "length")
                        + (below ? " greater than or equal to " + min : " less than or equal to " + max));
            }

            @Override
            public AwsException pattern(String path, String pattern) {
                return refuse(path, "Member must satisfy regular expression pattern: " + pattern);
            }

            @Override
            public AwsException enumValue(String path, List<String> values) {
                return refuse(path, "Member must satisfy enum value set: " + values);
            }

            @Override
            public AwsException required(String path) {
                return refuse(path, "Member must not be null");
            }
        };
    }

    /** The violated {@code rule} in the envelope AWS answers, at the member's own path. */
    private static AwsException refuse(String path, String rule) {
        return SmithyValidationErrors.exception(VALIDATION_CODE,
                SmithyValidationErrors.Violations.WITHOUT_VALUES.constraint(member(path), null, rule));
    }

    /** {@code ListTagsForResource.MaxResults} as AWS names it: {@code maxResults}. */
    private static String member(String path) {
        int dot = path.indexOf('.');
        String name = dot < 0 ? path : path.substring(dot + 1);
        return name.isEmpty() ? name : Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }
}
