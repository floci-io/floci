package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.regex.Pattern;

/**
 * The {@code RedshiftSettings} and {@code ExtraConnectionAttributes} members a PostgreSQL-to-Redshift full load
 * reads from the target endpoint.
 */
public record RedshiftEndpointOptions(
        String bucketName,
        String bucketFolder,
        long maxFileSizeBytes,
        boolean compressCsvFiles,
        String serviceAccessRoleArn,
        boolean emptyAsNull,
        boolean truncateColumns,
        boolean trimBlanks,
        boolean acceptAnyDate,
        String dateFormat,
        String timeFormat,
        RedshiftTargetTypes.Options typeOptions) {

    /** Default {@code MaxFileSize} in kilobytes (32 MiB). */
    public static final long DEFAULT_MAX_FILE_SIZE_KB = 32_768L;
    private static final long BYTES_PER_KB = 1024L;
    private static final Pattern SAFE_BUCKET = Pattern.compile("[^/'\"\\s]+");
    private static final Pattern SAFE_FOLDER = Pattern.compile("[^'\"\\s]*");

    public static RedshiftEndpointOptions from(ObjectNode targetEndpoint) {
        String endpointArn = JsonNodes.asText(targetEndpoint.path("EndpointArn"), null);
        JsonNode settings = targetEndpoint.path("RedshiftSettings");
        String bucketName = trimToNull(JsonNodes.asText(settings.path("BucketName"), null));
        if (bucketName == null) {
            throw new DmsEndpointResolver.EndpointException("The target endpoint " + endpointArn
                    + " has no RedshiftSettings.BucketName.");
        }
        if (!SAFE_BUCKET.matcher(bucketName).matches()) {
            throw new DmsEndpointResolver.EndpointException("The target endpoint " + endpointArn
                    + " has an invalid RedshiftSettings.BucketName.");
        }
        String bucketFolder = trimFolder(JsonNodes.asText(settings.path("BucketFolder"), null));
        if (bucketFolder != null && !SAFE_FOLDER.matcher(bucketFolder).matches()) {
            throw new DmsEndpointResolver.EndpointException("The target endpoint " + endpointArn
                    + " has an invalid RedshiftSettings.BucketFolder.");
        }
        long maxFileSizeKb = settings.path("MaxFileSize").asLong(0L);
        long effectiveKb = maxFileSizeKb > 0L ? maxFileSizeKb : DEFAULT_MAX_FILE_SIZE_KB;
        if (effectiveKb > Long.MAX_VALUE / BYTES_PER_KB) {
            throw new DmsEndpointResolver.EndpointException("The target endpoint " + endpointArn
                    + " has an out-of-range RedshiftSettings.MaxFileSize.");
        }
        long maxFileSizeBytes = effectiveKb * BYTES_PER_KB;

        boolean compressCsvFiles = parseCompressCsvFiles(settings,
                JsonNodes.asText(targetEndpoint.path("ExtraConnectionAttributes"), null));

        String roleArn = trimToNull(JsonNodes.asText(settings.path("ServiceAccessRoleArn"), null));
        if (roleArn == null) {
            roleArn = trimToNull(JsonNodes.asText(targetEndpoint.path("ServiceAccessRoleArn"), null));
        }

        boolean emptyAsNull = settings.path("EmptyAsNull").asBoolean(false);
        boolean truncateColumns = settings.path("TruncateColumns").asBoolean(false);
        boolean trimBlanks = settings.path("TrimBlanks").asBoolean(false);
        boolean acceptAnyDate = settings.path("AcceptAnyDate").asBoolean(false);
        String dateFormat = trimToNull(JsonNodes.asText(settings.path("DateFormat"), null));
        String timeFormat = trimToNull(JsonNodes.asText(settings.path("TimeFormat"), null));
        RedshiftTargetTypes.Options typeOptions = RedshiftTargetTypes.Options.from(settings);

        return new RedshiftEndpointOptions(bucketName, bucketFolder, maxFileSizeBytes, compressCsvFiles, roleArn,
                emptyAsNull, truncateColumns, trimBlanks, acceptAnyDate, dateFormat, timeFormat, typeOptions);
    }

    private static boolean parseCompressCsvFiles(JsonNode settings, String extraConnectionAttributes) {
        JsonNode explicit = settings.path("CompressCsvFiles");
        if (explicit.isBoolean()) {
            return explicit.asBoolean();
        }
        if (extraConnectionAttributes == null || extraConnectionAttributes.isBlank()) {
            return true;
        }
        String[] pairs = extraConnectionAttributes.split(";");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = pair.substring(0, eq).trim();
            if ("compressCsvFiles".equalsIgnoreCase(key)) {
                String value = pair.substring(eq + 1).trim();
                return !"false".equalsIgnoreCase(value);
            }
        }
        return true;
    }

    private static String trimFolder(String folder) {
        String trimmed = trimToNull(folder);
        if (trimmed == null) {
            return null;
        }
        int start = 0;
        int end = trimmed.length();
        while (start < end && trimmed.charAt(start) == '/') {
            start++;
        }
        while (end > start && trimmed.charAt(end - 1) == '/') {
            end--;
        }
        return start == end ? null : trimmed.substring(start, end);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
