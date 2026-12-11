package io.floci.aws.services.firehose;

import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.S3Destination;
import io.floci.aws.services.firehose.model.HttpEndpointDestination;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static io.floci.aws.services.firehose.RedshiftDestinationValidator.checkLength;
import static io.floci.aws.services.firehose.RedshiftDestinationValidator.checkPattern;
import static io.floci.aws.services.firehose.RedshiftDestinationValidator.require;
import static io.floci.aws.services.firehose.RedshiftDestinationValidator.violation;

/** Validates the members of an HTTP endpoint destination against the Firehose API model. */
final class HttpEndpointDestinationValidator {

    private static final String URL_REGEX = "https://.*";
    private static final Pattern URL = Pattern.compile(URL_REGEX);
    private static final String SINGLE_LINE_REGEX = ".*";
    private static final Pattern SINGLE_LINE = Pattern.compile(SINGLE_LINE_REGEX);
    private static final String BUCKET_ARN_REGEX = "arn:.*:s3:::[\\w\\.\\-]{1,255}";
    private static final Pattern BUCKET_ARN = Pattern.compile(BUCKET_ARN_REGEX);
    private static final Set<String> BACKUP_MODES = Set.of("FailedDataOnly", "AllData");
    private static final Set<String> CONTENT_ENCODINGS = Set.of("NONE", "GZIP");

    private HttpEndpointDestinationValidator() {}

    static void validateConfiguration(HttpEndpointDestination config, String shapeName) {
        List<String> violations = new ArrayList<>();
        if (config.getEndpointConfiguration() == null) {
            violations.add(violation(shapeName, "endpointConfiguration", "Member must not be null"));
        }
        if (config.getS3() == null) {
            violations.add(violation(shapeName, "s3Configuration", "Member must not be null"));
        } else {
            require(config.getS3().getBucketArn(), shapeName, "s3Configuration.bucketARN", violations);
            require(config.getS3().getRoleArn(), shapeName, "s3Configuration.roleARN", violations);
        }
        collectMemberViolations(config, shapeName, "s3Configuration", violations);
        RedshiftDestinationValidator.throwIfAny(violations);
        S3DestinationValidator.validateWireShape(config.getS3(), shapeName + ".s3Configuration");
    }

    static void validateUpdate(HttpEndpointDestination update, String shapeName) {
        List<String> violations = new ArrayList<>();
        collectMemberViolations(update, shapeName, "s3Update", violations);
        RedshiftDestinationValidator.throwIfAny(violations);
        S3DestinationValidator.validateWireShape(update.getS3(), shapeName + ".s3Update");
    }

    private static void collectMemberViolations(HttpEndpointDestination dest, String shape, String s3Member,
                                                List<String> violations) {
        HttpEndpointDestination.EndpointConfiguration endpoint = dest.getEndpointConfiguration();
        if (endpoint != null) {
            require(endpoint.getUrl(), shape, "endpointConfiguration.url", violations);
            if (endpoint.getUrl() != null) {
                checkLength(endpoint.getUrl(), 1, 1000, shape, "endpointConfiguration.url", violations);
                checkPattern(endpoint.getUrl(), URL, URL_REGEX, shape, "endpointConfiguration.url", violations);
            }
            if (endpoint.getName() != null) {
                checkLength(endpoint.getName(), 1, 256, shape, "endpointConfiguration.name", violations);
                checkPattern(endpoint.getName(), S3DestinationValidator.NOT_BLANK,
                        S3DestinationValidator.NOT_BLANK_PATTERN, shape, "endpointConfiguration.name", violations);
            }
            if (endpoint.getAccessKey() != null) {
                checkLength(endpoint.getAccessKey(), 0, 4096, shape, "endpointConfiguration.accessKey", violations);
                checkPattern(endpoint.getAccessKey(), SINGLE_LINE, SINGLE_LINE_REGEX, shape,
                        "endpointConfiguration.accessKey", violations);
            }
        }
        if (dest.getBufferingHints() != null) {
            checkRange(dest.getBufferingHints().getSizeInMBs(), 1, 64, shape, "bufferingHints.sizeInMBs", violations);
            checkRange(dest.getBufferingHints().getIntervalInSeconds(), 0, 900, shape,
                    "bufferingHints.intervalInSeconds", violations);
        }
        if (dest.getRetryOptions() != null) {
            checkRange(dest.getRetryOptions().getDurationInSeconds(), 0, 7200, shape,
                    "retryOptions.durationInSeconds", violations);
        }
        collectRequestViolations(dest.getRequestConfiguration(), shape, violations);
        if (dest.getS3BackupMode() != null && !BACKUP_MODES.contains(dest.getS3BackupMode())) {
            violations.add(violation(shape, "s3BackupMode",
                    "Member must satisfy enum value set: [FailedDataOnly, AllData]"));
        }
        RedshiftDestinationValidator.collectRoleViolations(dest.getRoleArn(), shape, "roleARN", violations);
        if (dest.getS3() != null) {
            RedshiftDestinationValidator.collectRoleViolations(dest.getS3().getRoleArn(), shape,
                    s3Member + ".roleARN", violations);
            String bucketArn = dest.getS3().getBucketArn();
            if (bucketArn != null) {
                checkLength(bucketArn, 1, 2048, shape, s3Member + ".bucketARN", violations);
                checkPattern(bucketArn, BUCKET_ARN, BUCKET_ARN_REGEX, shape, s3Member + ".bucketARN", violations);
            }
        }
        S3Destination logging = new S3Destination();
        logging.setCloudWatchLoggingOptions(dest.getCloudWatchLoggingOptions());
        S3DestinationValidator.collectLoggingViolations(logging, shape, violations);
        RedshiftDestinationValidator.collectSecretsViolations(dest.getSecretsManagerConfiguration(), shape, violations);
        S3DestinationValidator.collectProcessingViolations(dest.getProcessingConfiguration(), shape, violations);
    }

    private static void collectRequestViolations(HttpEndpointDestination.RequestConfiguration request, String shape,
                                                 List<String> violations) {
        if (request == null) {
            return;
        }
        if (request.getContentEncoding() != null && !CONTENT_ENCODINGS.contains(request.getContentEncoding())) {
            violations.add(violation(shape, "requestConfiguration.contentEncoding",
                    "Member must satisfy enum value set: [NONE, GZIP]"));
        }
        List<HttpEndpointDestination.CommonAttribute> attributes = request.getCommonAttributes();
        if (attributes == null) {
            return;
        }
        if (attributes.size() > 50) {
            violations.add(violation(shape, "requestConfiguration.commonAttributes",
                    "Member must have length less than or equal to 50"));
        }
        for (int i = 0; i < attributes.size(); i++) {
            String path = "requestConfiguration.commonAttributes." + (i + 1) + ".member";
            HttpEndpointDestination.CommonAttribute attribute = attributes.get(i);
            if (attribute == null) {
                violations.add(violation(shape, path, "Member must not be null"));
                continue;
            }
            String name = attribute.getAttributeName();
            require(name, shape, path + ".attributeName", violations);
            if (name != null) {
                checkLength(name, 1, 256, shape, path + ".attributeName", violations);
                checkPattern(name, S3DestinationValidator.NOT_BLANK, S3DestinationValidator.NOT_BLANK_PATTERN, shape,
                        path + ".attributeName", violations);
            }
            String value = attribute.getAttributeValue();
            require(value, shape, path + ".attributeValue", violations);
            if (value != null) {
                checkLength(value, 0, 1024, shape, path + ".attributeValue", violations);
                checkPattern(value, SINGLE_LINE, SINGLE_LINE_REGEX, shape, path + ".attributeValue", violations);
            }
        }
    }

    private static void checkRange(Integer value, int min, int max, String shape, String member,
                                   List<String> violations) {
        if (value == null) {
            return;
        }
        String violation = SmithyValidationErrors.Violations.WITHOUT_VALUES.outOfRange(
                shape + "." + member, value, min, max);
        if (violation != null) {
            violations.add(violation);
        }
    }
}
