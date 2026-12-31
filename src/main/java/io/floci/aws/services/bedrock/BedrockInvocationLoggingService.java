package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CrossAccountPassRoles;
import io.floci.aws.core.common.JsonBooleanCoercion;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.SmithyValidationErrors.Violations;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The account and Region's model invocation logging configuration
 * ({@code PutModelInvocationLoggingConfiguration} and its Get and Delete).
 *
 * <p>Only the configuration is kept: no invocation is ever logged to the log group or bucket it
 * names, and neither those nor the role are looked up. A {@code PUT} replaces the whole
 * {@code loggingConfig}, which is stored as the caller sent it once it satisfies the AWS model,
 * with AWS's defaults for the delivery flags it leaves out.
 */
@ApplicationScoped
public class BedrockInvocationLoggingService {

    private static final Logger LOG = Logger.getLogger(BedrockInvocationLoggingService.class);

    static final String LOGGING_CONFIG = "loggingConfig";
    private static final String CLOUD_WATCH_CONFIG = "cloudWatchConfig";
    private static final String S3_CONFIG = "s3Config";
    private static final String LARGE_DATA_DELIVERY_S3_CONFIG = "largeDataDeliveryS3Config";
    private static final String LOG_GROUP_NAME = "logGroupName";
    private static final String ROLE_ARN = "roleArn";
    private static final String BUCKET_NAME = "bucketName";
    private static final String KEY_PREFIX = "keyPrefix";

    private static final String VALIDATION_EXCEPTION = "ValidationException";
    private static final String SERIALIZATION_EXCEPTION = "SerializationException";
    private static final String UNEXPECTED_TOKEN = "Unexpected token received from parser";
    private static final String INVALID_ROLE_ARN = "The provided role ARN is invalid.";
    private static final String NO_LOGGING_DESTINATION = "At least one logging config must be specified.";

    /** The {@code Boolean} members of {@code LoggingConfig} in the AWS model. */
    private static final List<String> DATA_DELIVERY_FLAGS = List.of("textDataDeliveryEnabled",
            "imageDataDeliveryEnabled", "embeddingDataDeliveryEnabled", "videoDataDeliveryEnabled",
            "audioDataDeliveryEnabled");

    /** The flags AWS stores as {@code true} when a put leaves them out; audio is not among them. */
    private static final List<String> DEFAULT_ENABLED_FLAGS = List.of("textDataDeliveryEnabled",
            "imageDataDeliveryEnabled", "embeddingDataDeliveryEnabled", "videoDataDeliveryEnabled");

    /** {@code LogGroupName} from the AWS model: min 1, max 512. */
    private static final int LOG_GROUP_NAME_MIN = 1;
    private static final int LOG_GROUP_NAME_MAX = 512;

    /** {@code RoleArn} from the AWS model: min 0, max 2048. */
    private static final int ROLE_ARN_MAX = 2048;

    /**
     * {@code RoleArn} from the AWS model, quoted verbatim; its partition group accepts every
     * partition. AWS refuses a mismatch with its own message rather than a constraint violation.
     */
    private static final Pattern ROLE_ARN_PATTERN =
            Pattern.compile("arn:aws(-[^:]+)?:iam::([0-9]{12})?:role/.+"); // partition-literal[arn-regex]: RoleArn in the AWS model

    /** {@code BucketName} from the AWS model: min 3, max 63. */
    private static final int BUCKET_NAME_MIN = 3;
    private static final int BUCKET_NAME_MAX = 63;

    /** {@code KeyPrefix} from the AWS model: min 0, max 1024. */
    private static final int KEY_PREFIX_MAX = 1024;

    /** Keyed by Region; the factory scopes every key to the calling account. */
    private final StorageBackend<String, ObjectNode> configurations;

    @Inject
    public BedrockInvocationLoggingService(StorageFactory storageFactory) {
        this(storageFactory.create("bedrock", "bedrock-model-invocation-logging.json",
                new TypeReference<Map<String, ObjectNode>>() {}));
    }

    BedrockInvocationLoggingService(StorageBackend<String, ObjectNode> configurations) {
        this.configurations = configurations;
    }

    /**
     * Checks the whole request before storing anything, in the order AWS answers: a member of the
     * wrong JSON type first, then a role ARN outside the caller's account, then the model's
     * constraints, then a role ARN that is not one, then the rule that a destination is named. The
     * stored copy holds each delivery flag given as a string as the boolean it names, and gains AWS's
     * default for each flag left out; the request itself is left as sent.
     */
    public synchronized void putConfiguration(JsonNode request, String region, String accountId) {
        JsonNode loggingConfig = request.get(LOGGING_CONFIG);
        if (isAbsent(loggingConfig)) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull(LOGGING_CONFIG));
        }
        if (!(loggingConfig instanceof ObjectNode config)) {
            throw serializationException(notAStructure(loggingConfig));
        }
        ObjectNode stored = config.deepCopy();
        List<String> violations = new ArrayList<>();
        validateLoggingConfig(stored, violations);
        JsonNode roleArn = stored.path(CLOUD_WATCH_CONFIG).path(ROLE_ARN);
        boolean isRoleArn = roleArn.isString() && ROLE_ARN_PATTERN.matcher(roleArn.asString()).matches();
        if (isRoleArn) {
            // A role of another account is refused before the model's constraints; any other ARN is refused later.
            CrossAccountPassRoles.ordered(CrossAccountPassRoles.Passed.ROLE, "bedrock",
                    "PutModelInvocationLoggingConfiguration", roleArn.asString(), accountId).ifPresent(refusal -> {
                        throw refusal.exception();
                    });
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        if (roleArn.isString() && !isRoleArn) {
            throw new AwsException(VALIDATION_EXCEPTION, INVALID_ROLE_ARN, 400);
        }
        if (isAbsent(stored.get(CLOUD_WATCH_CONFIG)) && isAbsent(stored.get(S3_CONFIG))) {
            throw new AwsException(VALIDATION_EXCEPTION, NO_LOGGING_DESTINATION, 400);
        }
        for (String flag : DEFAULT_ENABLED_FLAGS) {
            if (isAbsent(stored.get(flag))) {
                stored.put(flag, true);
            }
        }
        configurations.put(region, stored);
        LOG.infov("Stored Bedrock model invocation logging configuration for {0}", region);
    }

    public Optional<ObjectNode> getConfiguration(String region) {
        return configurations.get(region).map(ObjectNode::deepCopy);
    }

    /** Idempotent, as the AWS model marks it: a Region holding no configuration succeeds too. */
    public synchronized void deleteConfiguration(String region) {
        configurations.delete(region);
        LOG.infov("Deleted Bedrock model invocation logging configuration for {0}", region);
    }

    /** Checks {@code loggingConfig}, the copy to store, replacing each flag given as a string with its boolean. */
    private static void validateLoggingConfig(ObjectNode loggingConfig, List<String> violations) {
        String cloudWatchPath = LOGGING_CONFIG + "." + CLOUD_WATCH_CONFIG;
        JsonNode cloudWatch = loggingConfig.get(CLOUD_WATCH_CONFIG);
        if (!isAbsent(cloudWatch)) {
            requireStructure(cloudWatch);
            validateString(cloudWatch, cloudWatchPath, LOG_GROUP_NAME, true, LOG_GROUP_NAME_MIN, LOG_GROUP_NAME_MAX,
                    violations);
            validateString(cloudWatch, cloudWatchPath, ROLE_ARN, true, 0, ROLE_ARN_MAX, violations);
            validateS3Config(cloudWatch.get(LARGE_DATA_DELIVERY_S3_CONFIG),
                    cloudWatchPath + "." + LARGE_DATA_DELIVERY_S3_CONFIG, violations);
        }
        validateS3Config(loggingConfig.get(S3_CONFIG), LOGGING_CONFIG + "." + S3_CONFIG, violations);
        for (String flag : DATA_DELIVERY_FLAGS) {
            JsonNode value = loggingConfig.get(flag);
            if (value instanceof StringNode string) {
                loggingConfig.put(flag, readFlag(string));
            } else if (!isAbsent(value) && !value.isBoolean()) {
                throw serializationException(notABoolean(value));
            }
        }
    }

    /**
     * The boolean a flag given as a string names, as {@link JsonBooleanCoercion#named} reads it (AWS
     * measured: {@code "yes"} is stored as true, {@code "no"} and {@code "false"} as false). Any other
     * string is refused with the parser's message.
     */
    private static boolean readFlag(StringNode value) {
        Boolean named = JsonBooleanCoercion.named(value.stringValue());
        if (named == null) {
            throw serializationException(UNEXPECTED_TOKEN);
        }
        return named;
    }

    private static void validateS3Config(JsonNode s3Config, String path, List<String> violations) {
        if (isAbsent(s3Config)) {
            return;
        }
        requireStructure(s3Config);
        validateString(s3Config, path, BUCKET_NAME, true, BUCKET_NAME_MIN, BUCKET_NAME_MAX, violations);
        validateString(s3Config, path, KEY_PREFIX, false, 0, KEY_PREFIX_MAX, violations);
    }

    /** A length outside the bounds names the member without quoting its value, as AWS answers here. */
    private static void validateString(JsonNode parent, String parentPath, String member, boolean required,
                                       int min, int max, List<String> violations) {
        String path = parentPath + "." + member;
        JsonNode value = parent.get(member);
        if (isAbsent(value)) {
            if (required) {
                violations.add(SmithyValidationErrors.notNull(path));
            }
            return;
        }
        if (!value.isString()) {
            throw serializationException(notAString(value));
        }
        String length = Violations.WITHOUT_VALUES.lengthOutOfRange(path, value.asString(), min, max);
        if (length != null) {
            violations.add(length);
        }
    }

    private static void requireStructure(JsonNode value) {
        if (!value.isObject()) {
            throw serializationException(notAStructure(value));
        }
    }

    private static AwsException serializationException(String message) {
        return new AwsException(SERIALIZATION_EXCEPTION, message, 400);
    }

    /** AWS's message for a JSON value other than a string given where a {@code Boolean} member belongs (measured). */
    private static String notABoolean(JsonNode value) {
        return switch (value.getNodeType()) {
            case NUMBER -> "NUMBER_VALUE cannot be converted to Boolean";
            case ARRAY -> null;
            default -> UNEXPECTED_TOKEN;
        };
    }

    /** AWS's message for a JSON value given where a string member belongs; an array gets none. */
    private static String notAString(JsonNode value) {
        return switch (value.getNodeType()) {
            case OBJECT -> "Start of structure or map found where not expected";
            case NUMBER -> "NUMBER_VALUE cannot be converted to String";
            case BOOLEAN -> (value.booleanValue() ? "TRUE_VALUE" : "FALSE_VALUE") + " cannot be converted to String";
            case ARRAY -> null;
            default -> UNEXPECTED_TOKEN;
        };
    }

    /** The message for a JSON value given where a structure belongs; an array gets none, as elsewhere. */
    private static String notAStructure(JsonNode value) {
        return value.isArray() ? null : UNEXPECTED_TOKEN;
    }

    private static boolean isAbsent(JsonNode value) {
        return value == null || value.isNull();
    }
}
