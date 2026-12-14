package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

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
 * {@code loggingConfig}, which is stored as the caller sent it once it satisfies the AWS model.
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

    /** The {@code Boolean} members of {@code LoggingConfig} in the AWS model. */
    private static final List<String> DATA_DELIVERY_FLAGS = List.of("textDataDeliveryEnabled",
            "imageDataDeliveryEnabled", "embeddingDataDeliveryEnabled", "videoDataDeliveryEnabled",
            "audioDataDeliveryEnabled");

    /** {@code LogGroupName} from the AWS model: min 1, max 512. */
    private static final int LOG_GROUP_NAME_MIN = 1;
    private static final int LOG_GROUP_NAME_MAX = 512;

    /** {@code RoleArn} from the AWS model: min 0, max 2048. */
    private static final int ROLE_ARN_MAX = 2048;

    /** {@code RoleArn} from the AWS model, quoted verbatim; its partition group accepts every partition. */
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

    /** Validates the whole request before storing anything, then replaces the Region's configuration. */
    public synchronized void putConfiguration(JsonNode request, String region) {
        JsonNode loggingConfig = request.get(LOGGING_CONFIG);
        if (isAbsent(loggingConfig)) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull(LOGGING_CONFIG));
        }
        if (!(loggingConfig instanceof ObjectNode config)) {
            throw notAnObject(LOGGING_CONFIG);
        }
        List<String> violations = new ArrayList<>();
        validateLoggingConfig(config, violations);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        configurations.put(region, config.deepCopy());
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

    private static void validateLoggingConfig(JsonNode loggingConfig, List<String> violations) {
        String cloudWatchPath = LOGGING_CONFIG + "." + CLOUD_WATCH_CONFIG;
        JsonNode cloudWatch = loggingConfig.get(CLOUD_WATCH_CONFIG);
        if (!isAbsent(cloudWatch)) {
            requireObject(cloudWatch, cloudWatchPath);
            validateString(cloudWatch, cloudWatchPath, LOG_GROUP_NAME, true, LOG_GROUP_NAME_MIN, LOG_GROUP_NAME_MAX,
                    null, violations);
            validateString(cloudWatch, cloudWatchPath, ROLE_ARN, true, 0, ROLE_ARN_MAX, ROLE_ARN_PATTERN, violations);
            validateS3Config(cloudWatch.get(LARGE_DATA_DELIVERY_S3_CONFIG),
                    cloudWatchPath + "." + LARGE_DATA_DELIVERY_S3_CONFIG, violations);
        }
        validateS3Config(loggingConfig.get(S3_CONFIG), LOGGING_CONFIG + "." + S3_CONFIG, violations);
        for (String flag : DATA_DELIVERY_FLAGS) {
            JsonNode value = loggingConfig.get(flag);
            if (!isAbsent(value) && !value.isBoolean()) {
                throw new AwsException("ValidationException", LOGGING_CONFIG + "." + flag + " must be a boolean.", 400);
            }
        }
    }

    private static void validateS3Config(JsonNode s3Config, String path, List<String> violations) {
        if (isAbsent(s3Config)) {
            return;
        }
        requireObject(s3Config, path);
        validateString(s3Config, path, BUCKET_NAME, true, BUCKET_NAME_MIN, BUCKET_NAME_MAX, null, violations);
        validateString(s3Config, path, KEY_PREFIX, false, 0, KEY_PREFIX_MAX, null, violations);
    }

    private static void validateString(JsonNode parent, String parentPath, String member, boolean required,
                                       int min, int max, Pattern pattern, List<String> violations) {
        String path = parentPath + "." + member;
        JsonNode value = parent.get(member);
        if (isAbsent(value)) {
            if (required) {
                violations.add(SmithyValidationErrors.notNull(path));
            }
            return;
        }
        if (!value.isString()) {
            throw new AwsException("ValidationException", path + " must be a string.", 400);
        }
        String text = value.asString();
        String length = SmithyValidationErrors.lengthOutOfRange(path, text, min, max);
        if (length != null) {
            violations.add(length);
        }
        if (pattern != null && !pattern.matcher(text).matches()) {
            violations.add(SmithyValidationErrors.pattern(path, text, pattern.pattern()));
        }
    }

    private static void requireObject(JsonNode value, String path) {
        if (!value.isObject()) {
            throw notAnObject(path);
        }
    }

    private static AwsException notAnObject(String path) {
        return new AwsException("ValidationException", path + " must be an object.", 400);
    }

    private static boolean isAbsent(JsonNode value) {
        return value == null || value.isNull();
    }
}
