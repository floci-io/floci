package io.floci.aws.services.s3;

import io.floci.aws.core.common.XmlParser;

import java.util.Optional;

/**
 * Where a bucket's server access logs go, as its {@code PutBucketLogging} configuration names it: the target bucket,
 * the prefix of the log objects' keys, and the format of the rest of their keys.
 */
public record S3AccessLogTarget(String bucket, String prefix, KeyFormat keyFormat) {

    /** The {@code TargetObjectKeyFormat} the configuration chose. */
    public enum KeyFormat {
        /** {@code SimplePrefix}, the default: the prefix, then the delivery time and a unique string. */
        SIMPLE,
        /** {@code PartitionedPrefix} by {@code EventTime}, its default: one object per day the requests were made. */
        EVENT_TIME,
        /** {@code PartitionedPrefix} by {@code DeliveryTime}: partitioned by the time the object is delivered. */
        DELIVERY_TIME
    }

    /** The target a stored {@code BucketLoggingStatus} names; empty when it enables no logging. */
    static Optional<S3AccessLogTarget> parse(String loggingConfigurationXml) {
        if (loggingConfigurationXml == null || loggingConfigurationXml.isBlank()) {
            return Optional.empty();
        }
        String bucket = XmlParser.extractFirst(loggingConfigurationXml, "TargetBucket", null);
        if (bucket == null || bucket.isBlank()) {
            return Optional.empty();
        }
        String prefix = XmlParser.extractFirst(loggingConfigurationXml, "TargetPrefix", "");
        return Optional.of(new S3AccessLogTarget(bucket.trim(), prefix, keyFormat(loggingConfigurationXml)));
    }

    private static KeyFormat keyFormat(String xml) {
        String dateSource = XmlParser.extractFirst(xml, "PartitionDateSource", null);
        if (dateSource != null) {
            return "DeliveryTime".equals(dateSource.trim()) ? KeyFormat.DELIVERY_TIME : KeyFormat.EVENT_TIME;
        }
        // An empty PartitionedPrefix still partitions, by EventTime, which the API reference names its default.
        return XmlParser.extractAll(xml, "PartitionedPrefix").isEmpty() ? KeyFormat.SIMPLE : KeyFormat.EVENT_TIME;
    }
}
