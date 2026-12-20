package io.floci.aws.services.firehose;

import io.floci.aws.services.firehose.model.DeliveryStreamDescription.S3Destination;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Map;

import static io.floci.aws.testing.TestPatterns.UUID_PATTERN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class S3ObjectKeyResolverTest {

    private static final Instant INSTANT = Instant.parse("2026-07-13T10:42:07Z");
    private static final ZonedDateTime TIME = ZonedDateTime.ofInstant(INSTANT, ZoneOffset.UTC);

    @Test
    void nullPrefixEvaluatesToDefaultTimePrefix() {
        assertEquals("2026/07/13/10/", S3ObjectKeyResolver.evaluatePrefix(null, TIME));
    }

    @Test
    void emptyPrefixEvaluatesToDefaultTimePrefix() {
        assertEquals("2026/07/13/10/", S3ObjectKeyResolver.evaluatePrefix("", TIME));
    }

    @Test
    void staticPrefixGetsDefaultTimePrefixAppended() {
        assertEquals("events/data/2026/07/13/10/", S3ObjectKeyResolver.evaluatePrefix("events/data/", TIME));
    }

    @Test
    void staticPrefixWithoutTrailingSlashIsConcatenatedLiterally() {
        assertEquals("legacy2026/07/13/10/", S3ObjectKeyResolver.evaluatePrefix("legacy", TIME));
    }

    @Test
    void timestampExpressionIsEvaluatedWithoutAppendingDefault() {
        assertEquals("data/2026/07/13/", S3ObjectKeyResolver.evaluatePrefix("data/!{timestamp:yyyy/MM/dd}/", TIME));
    }

    @Test
    void multipleTimestampExpressionsShareTheSameInstant() {
        assertEquals("year=2026/hour=10/",
                S3ObjectKeyResolver.evaluatePrefix("year=!{timestamp:yyyy}/hour=!{timestamp:HH}/", TIME));
    }

    @Test
    void singleQuotedTextInTimestampPatternIsLiteral() {
        assertEquals("year=2026/", S3ObjectKeyResolver.evaluatePrefix("!{timestamp:'year='yyyy}/", TIME));
    }

    @Test
    void randomStringExpressionYieldsFreshElevenCharAlphanumerics() {
        String evaluated = S3ObjectKeyResolver.evaluatePrefix(
                "rand/!{firehose:random-string}/!{firehose:random-string}/", TIME);
        assertTrue(evaluated.matches("rand/[A-Za-z0-9]{11}/[A-Za-z0-9]{11}/"), evaluated);
        String[] parts = evaluated.split("/");
        assertNotEquals(parts[1], parts[2]);
    }

    // Observed on real AWS but not documented: the docs' semantic rules say the
    // default time prefix is appended whenever there is no *timestamp* expression,
    // yet a prefix whose only expression is !{firehose:random-string} gets nothing
    // appended (https://github.com/floci-io/floci/issues/1857).
    @Test
    void randomStringExpressionSuppressesDefaultTimePrefix() {
        String evaluated = S3ObjectKeyResolver.evaluatePrefix("rand/!{firehose:random-string}/", TIME);
        assertTrue(evaluated.matches("rand/[A-Za-z0-9]{11}/"), evaluated);
    }

    @Test
    void dynamicPartitioningExpressionIsKeptLiterally() {
        assertEquals("data/!{partitionKeyFromQuery:customerId}/",
                S3ObjectKeyResolver.evaluatePrefix("data/!{partitionKeyFromQuery:customerId}/", TIME));
    }

    @Test
    void unknownNamespaceIsKeptLiterally() {
        assertEquals("data/!{bogus}/", S3ObjectKeyResolver.evaluatePrefix("data/!{bogus}/", TIME));
    }

    @Test
    void invalidTimestampPatternIsKeptLiterally() {
        assertEquals("data/!{timestamp:bbbb}/", S3ObjectKeyResolver.evaluatePrefix("data/!{timestamp:bbbb}/", TIME));
    }

    @Test
    void unclosedExpressionIsLiteralAndStillGetsDefaultAppended() {
        assertEquals("data/!{timestamp:yyyy2026/07/13/10/",
                S3ObjectKeyResolver.evaluatePrefix("data/!{timestamp:yyyy", TIME));
    }

    @Test
    void objectNameSuffixFollowsAwsFormat() {
        String suffix = S3ObjectKeyResolver.objectNameSuffix("my-stream", "1", TIME);
        assertTrue(suffix.matches("my-stream-1-2026-07-13-10-42-07-" + UUID_PATTERN), suffix);
    }

    private static S3Destination destination(String prefix, String customTimeZone, String fileExtension) {
        S3Destination s3 = new S3Destination();
        s3.setPrefix(prefix);
        s3.setCustomTimeZone(customTimeZone);
        s3.setFileExtension(fileExtension);
        return s3;
    }

    @Test
    void resolveKeyConcatenatesEvaluatedPrefixAndSuffix() {
        String key = S3ObjectKeyResolver.resolveKey(destination("legacy", null, null), "my-stream", "3",
                INSTANT, FirehoseCompression.UNCOMPRESSED);
        assertTrue(key.matches("legacy2026/07/13/10/my-stream-3-2026-07-13-10-42-07-" + UUID_PATTERN), key);
    }

    @Test
    void customTimeZoneShiftsPrefixAndSuffixAcrossTheDayBoundary() {
        String key = S3ObjectKeyResolver.resolveKey(destination(null, "Europe/Madrid", null), "s", "1",
                Instant.parse("2026-01-01T23:30:00Z"), FirehoseCompression.UNCOMPRESSED);
        assertTrue(key.matches("2026/01/02/00/s-1-2026-01-02-00-30-00-" + UUID_PATTERN), key);
    }

    @Test
    void keyEndsWithTheCompressionExtension() {
        String key = S3ObjectKeyResolver.resolveKey(destination(null, null, null), "s", "1",
                INSTANT, FirehoseCompression.GZIP);
        assertTrue(key.endsWith(".gz"), key);
    }

    /** Verified against real AWS: FileExtension replaces the compression extension. */
    @Test
    void fileExtensionReplacesTheCompressionExtension() {
        String key = S3ObjectKeyResolver.resolveKey(destination(null, null, ".custom.log"), "s", "1",
                INSTANT, FirehoseCompression.GZIP);
        assertTrue(key.endsWith(".custom.log"), key);
        assertFalse(key.contains(".gz"), key);
    }

    @Test
    void fileExtensionIsAppendedWhenTheStreamIsUncompressed() {
        String key = S3ObjectKeyResolver.resolveKey(destination(null, null, ".custom.log"), "s", "1",
                INSTANT, FirehoseCompression.UNCOMPRESSED);
        assertTrue(key.endsWith(".custom.log"), key);
    }

    /** The empty string is a valid FileExtension AWS treats as "not specified". */
    @Test
    void emptyFileExtensionFallsBackToTheCompressionExtension() {
        String key = S3ObjectKeyResolver.resolveKey(destination(null, null, ""), "s", "1",
                INSTANT, FirehoseCompression.GZIP);
        assertTrue(key.endsWith(".gz"), key);
    }

    @Test
    void explicitExtensionKeysEndWithItUnlessFileExtensionReplacesIt() {
        String key = S3ObjectKeyResolver.resolveKey(destination(null, null, null), "s", "1",
                INSTANT, ".parquet");
        assertTrue(key.endsWith(".parquet"), key);

        String replaced = S3ObjectKeyResolver.resolveKey(destination(null, null, ".custom.log"), "s", "1",
                INSTANT, ".parquet");
        assertTrue(replaced.endsWith(".custom.log"), replaced);
        assertFalse(replaced.contains(".parquet"), replaced);
    }

    /** Verified against real AWS: the error object carries no file extension. */
    @Test
    void errorKeyEvaluatesErrorOutputTypeAndCarriesNoExtension() {
        S3Destination s3 = destination(null, null, ".custom.log");
        s3.setErrorOutputPrefix("errors/!{firehose:error-output-type}/!{timestamp:yyyy}/");
        String key = S3ObjectKeyResolver.resolveErrorKey(s3, "my-stream", "2", INSTANT,
                "format-conversion-failed");
        assertTrue(key.matches("errors/format-conversion-failed/2026/"
                + "my-stream-2-2026-07-13-10-42-07-" + UUID_PATTERN), key);
    }

    /** Unlike the data prefix, an absent ErrorOutputPrefix gets no default time prefix. */
    @Test
    void absentErrorOutputPrefixYieldsABareSuffixAtTheBucketRoot() {
        String key = S3ObjectKeyResolver.resolveErrorKey(destination(null, null, null), "s", "1",
                INSTANT, "format-conversion-failed");
        assertTrue(key.matches("s-1-2026-07-13-10-42-07-" + UUID_PATTERN), key);
    }

    @Test
    void resolveZoneFallsBackToUtc() {
        assertEquals(ZoneOffset.UTC, S3ObjectKeyResolver.resolveZone(null));
        assertEquals(ZoneOffset.UTC, S3ObjectKeyResolver.resolveZone("  "));
        assertEquals(ZoneOffset.UTC, S3ObjectKeyResolver.resolveZone("Not/AZone"));
        assertEquals(ZoneId.of("Europe/Madrid"), S3ObjectKeyResolver.resolveZone("Europe/Madrid"));
    }

    @Test
    void partitionOfResolvesOnlyTheLambdaKeysThePrefixUses() {
        String prefix = "data/tenant=!{partitionKeyFromLambda:tenant}/!{timestamp:yyyy}/";

        assertEquals("data/tenant=t1/!{timestamp:yyyy}/",
                S3ObjectKeyResolver.partitionOf(prefix, Map.of("tenant", "t1", "unused", "x")));
        assertEquals(prefix, S3ObjectKeyResolver.partitionOf(prefix, Map.of()));
    }
}
