package io.floci.aws.services.firehose;

import io.floci.aws.services.firehose.model.DeliveryStreamDescription.S3Destination;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds S3 object keys for Firehose deliveries the way AWS does (verified
 * against real AWS, see https://github.com/floci-io/floci/issues/1857): the key
 * is {@code <evaluated prefix><suffix>} where the prefix supports
 * {@code !{timestamp:<DateTimeFormatter pattern>}} and
 * {@code !{firehose:random-string}} expressions, {@code yyyy/MM/dd/HH/} is
 * appended by literal concatenation when the prefix holds no expression at all
 * (including the null/empty prefix), the suffix is
 * {@code <streamName>-<versionId>-<yyyy-MM-dd-HH-mm-ss>-<uuid>}, and the file
 * extension comes from the destination's {@code FileExtension} or, failing that,
 * from its {@code CompressionFormat} (see {@link FirehoseCompression}).
 *
 * {@code !{partitionKeyFromLambda:<key>}} resolves from the partition keys a
 * Lambda processor returned, when the stream has dynamic partitioning enabled.
 *
 * Known deviations from AWS: timestamps are evaluated at delivery time instead
 * of the oldest buffered record's arrival time, and expressions AWS would
 * reject at create time (unknown namespaces, {@code partitionKeyFromQuery} and
 * unresolved {@code partitionKeyFromLambda} keys, invalid patterns) are kept
 * literally in the key instead of failing.
 */
final class S3ObjectKeyResolver {

    private static final Logger LOG = Logger.getLogger(S3ObjectKeyResolver.class);
    private static final Pattern EXPRESSION = Pattern.compile("!\\{(?<namespace>[^:}]*)(?::(?<argument>[^}]*))?}");
    private static final DateTimeFormatter DEFAULT_TIME_PREFIX =
            DateTimeFormatter.ofPattern("yyyy/MM/dd/HH/", Locale.ROOT);
    private static final DateTimeFormatter SUFFIX_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd-HH-mm-ss", Locale.ROOT);
    private static final String RANDOM_STRING_ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final int RANDOM_STRING_LENGTH = 11;

    private S3ObjectKeyResolver() {}

    static String resolveKey(S3Destination s3, String streamName, String versionId,
                             Instant deliveryTime, FirehoseCompression compression) {
        return resolveKey(s3, streamName, versionId, deliveryTime, compression.extension(), Map.of());
    }

    /** Also resolves {@code !{partitionKeyFromLambda:<key>}} from the keys the batch's records share. */
    static String resolveKey(S3Destination s3, String streamName, String versionId,
                             Instant deliveryTime, FirehoseCompression compression,
                             Map<String, String> partitionKeys) {
        return resolveKey(s3, streamName, versionId, deliveryTime, compression.extension(), partitionKeys);
    }

    /**
     * Variant for format-converting deliveries, whose extension comes from the
     * output format (.parquet) rather than the compression format; an explicit
     * {@code FileExtension} still replaces it, like on plain deliveries.
     */
    static String resolveKey(S3Destination s3, String streamName, String versionId,
                             Instant deliveryTime, String defaultExtension) {
        return resolveKey(s3, streamName, versionId, deliveryTime, defaultExtension, Map.of());
    }

    private static String resolveKey(S3Destination s3, String streamName, String versionId,
                                     Instant deliveryTime, String defaultExtension,
                                     Map<String, String> partitionKeys) {
        ZonedDateTime time = ZonedDateTime.ofInstant(
                deliveryTime, resolveZone(s3 == null ? null : s3.getCustomTimeZone()));
        return evaluatePrefix(s3 == null ? null : s3.getPrefix(), time, partitionKeys)
                + objectNameSuffix(streamName, versionId, time)
                + fileExtension(s3, defaultExtension);
    }

    /**
     * Error-output object key: {@code <evaluated ErrorOutputPrefix><suffix>} with no
     * file extension (verified against real AWS for format-conversion failures). The
     * prefix supports the same expressions as {@code Prefix} plus
     * {@code !{firehose:error-output-type}}, and unlike the data prefix it gets no
     * default {@code yyyy/MM/dd/HH/} appended when absent or expressionless.
     */
    static String resolveErrorKey(S3Destination s3, String streamName, String versionId,
                                  Instant deliveryTime, String errorOutputType) {
        ZonedDateTime time = ZonedDateTime.ofInstant(
                deliveryTime, resolveZone(s3 == null ? null : s3.getCustomTimeZone()));
        String prefix = s3 == null ? null : s3.getErrorOutputPrefix();
        StringBuilder out = new StringBuilder();
        Matcher matcher = EXPRESSION.matcher(prefix == null ? "" : prefix);
        while (matcher.find()) {
            String replacement = "firehose".equals(matcher.group("namespace"))
                    && "error-output-type".equals(matcher.group("argument"))
                    ? errorOutputType
                    : evaluateExpression(matcher, time, Map.of());
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out + objectNameSuffix(streamName, versionId, time);
    }

    /**
     * An explicit {@code FileExtension} replaces the extension the compression
     * format would contribute instead of being appended to it, and the empty string
     * means "not specified" (both verified against real AWS). It changes only the
     * key, never how the body is compressed.
     */
    private static String fileExtension(S3Destination s3, String defaultExtension) {
        String fileExtension = s3 == null ? null : s3.getFileExtension();
        return fileExtension == null || fileExtension.isEmpty() ? defaultExtension : fileExtension;
    }

    static String evaluatePrefix(String prefix, ZonedDateTime time) {
        return evaluatePrefix(prefix, time, Map.of());
    }

    static String evaluatePrefix(String prefix, ZonedDateTime time, Map<String, String> partitionKeys) {
        StringBuilder out = new StringBuilder();
        boolean expressionSeen = false;
        Matcher matcher = EXPRESSION.matcher(prefix == null ? "" : prefix);
        while (matcher.find()) {
            expressionSeen = true;
            matcher.appendReplacement(out,
                    Matcher.quoteReplacement(evaluateExpression(matcher, time, partitionKeys)));
        }
        matcher.appendTail(out);
        if (!expressionSeen) {
            out.append(DEFAULT_TIME_PREFIX.format(time));
        }
        return out.toString();
    }

    /**
     * The prefix with only its {@code !{partitionKeyFromLambda:<key>}} expressions resolved, which names the
     * partition a record belongs to: records whose keys differ only in members the prefix does not use share one.
     */
    static String partitionOf(String prefix, Map<String, String> partitionKeys) {
        StringBuilder out = new StringBuilder();
        Matcher matcher = EXPRESSION.matcher(prefix == null ? "" : prefix);
        while (matcher.find()) {
            String argument = matcher.group("argument");
            String replacement = "partitionKeyFromLambda".equals(matcher.group("namespace"))
                    && argument != null && partitionKeys.containsKey(argument)
                    ? partitionKeys.get(argument)
                    : matcher.group();
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    static String objectNameSuffix(String streamName, String versionId, ZonedDateTime time) {
        return streamName + "-" + versionId + "-" + SUFFIX_TIMESTAMP.format(time) + "-" + UUID.randomUUID();
    }

    static ZoneId resolveZone(String customTimeZone) {
        if (customTimeZone == null || customTimeZone.isBlank()) {
            return ZoneOffset.UTC;
        }
        try {
            return ZoneId.of(customTimeZone);
        } catch (Exception e) {
            LOG.warnv("Invalid CustomTimeZone {0}, evaluating S3 prefixes in UTC", customTimeZone);
            return ZoneOffset.UTC;
        }
    }

    private static String evaluateExpression(Matcher matcher, ZonedDateTime time,
                                             Map<String, String> partitionKeys) {
        String namespace = matcher.group("namespace");
        String argument = matcher.group("argument");
        if ("partitionKeyFromLambda".equals(namespace) && argument != null && partitionKeys.containsKey(argument)) {
            return partitionKeys.get(argument);
        }
        if ("timestamp".equals(namespace) && argument != null) {
            return formatTimestamp(argument, matcher.group(), time);
        }
        if ("firehose".equals(namespace) && "random-string".equals(argument)) {
            return randomString();
        }
        LOG.warnv("Unsupported Firehose prefix expression {0}, keeping it literally", matcher.group());
        return matcher.group();
    }

    private static String formatTimestamp(String pattern, String expression, ZonedDateTime time) {
        try {
            return DateTimeFormatter.ofPattern(pattern, Locale.ROOT).format(time);
        } catch (Exception e) {
            LOG.warnv("Invalid pattern in Firehose prefix expression {0}, keeping it literally: {1}",
                    expression, e.getMessage());
            return expression;
        }
    }

    private static String randomString() {
        StringBuilder random = new StringBuilder(RANDOM_STRING_LENGTH);
        for (int i = 0; i < RANDOM_STRING_LENGTH; i++) {
            random.append(RANDOM_STRING_ALPHABET.charAt(
                    ThreadLocalRandom.current().nextInt(RANDOM_STRING_ALPHABET.length())));
        }
        return random.toString();
    }
}
