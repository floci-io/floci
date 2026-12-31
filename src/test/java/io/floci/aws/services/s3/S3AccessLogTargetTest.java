package io.floci.aws.services.s3;

import io.floci.aws.services.s3.S3AccessLogTarget.KeyFormat;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class S3AccessLogTargetTest {

    @Test
    void aTargetBucketAndPrefixLogUnderTheSimplePrefixByDefault() {
        assertEquals(Optional.of(new S3AccessLogTarget("logs", "s3-access/", KeyFormat.SIMPLE)),
                S3AccessLogTarget.parse(status("<TargetBucket>logs</TargetBucket>"
                        + "<TargetPrefix>s3-access/</TargetPrefix>")));
        assertEquals(Optional.of(new S3AccessLogTarget("logs", "", KeyFormat.SIMPLE)),
                S3AccessLogTarget.parse(status("<TargetBucket>logs</TargetBucket>"
                        + "<TargetObjectKeyFormat><SimplePrefix/></TargetObjectKeyFormat>")));
    }

    @Test
    void aPartitionedPrefixPartitionsByItsDateSourceAndByEventTimeWithoutOne() {
        assertEquals(KeyFormat.EVENT_TIME, format("<PartitionedPrefix><PartitionDateSource>EventTime"
                + "</PartitionDateSource></PartitionedPrefix>"));
        assertEquals(KeyFormat.DELIVERY_TIME, format("<PartitionedPrefix><PartitionDateSource>DeliveryTime"
                + "</PartitionDateSource></PartitionedPrefix>"));
        assertEquals(KeyFormat.EVENT_TIME, format("<PartitionedPrefix/>"));
    }

    @Test
    void aStatusThatEnablesNoLoggingHasNoTarget() {
        assertEquals(Optional.empty(), S3AccessLogTarget.parse(null));
        assertEquals(Optional.empty(), S3AccessLogTarget.parse(
                "<BucketLoggingStatus xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"/>"));
        assertEquals(Optional.empty(), S3AccessLogTarget.parse(status("<TargetPrefix>p/</TargetPrefix>")));
    }

    private static KeyFormat format(String keyFormat) {
        return S3AccessLogTarget.parse(status("<TargetBucket>logs</TargetBucket><TargetPrefix>p/</TargetPrefix>"
                + "<TargetObjectKeyFormat>" + keyFormat + "</TargetObjectKeyFormat>")).orElseThrow().keyFormat();
    }

    private static String status(String loggingEnabled) {
        return "<BucketLoggingStatus xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><LoggingEnabled>"
                + loggingEnabled + "</LoggingEnabled></BucketLoggingStatus>";
    }
}
