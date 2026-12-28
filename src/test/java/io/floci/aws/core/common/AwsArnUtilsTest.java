package io.floci.aws.core.common;

import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.PartitionMatrix;
import io.floci.aws.testing.PartitionMatrix.PartitionCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AwsArnUtils} is the emulator's shared ARN helper and had no test of its own, despite
 * routing the whole cross-service tagging API through {@code TagDispatcher}. These pin the
 * parsing contract the callers depend on, most of it in the resource field: the helper splits
 * six segments and deliberately hands the resource back whole, because its structure is
 * service-specific.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class AwsArnUtilsTest {

    @Test
    void parsesTheSixSegments() {
        AwsArnUtils.Arn arn = AwsArnUtils.parse("arn:aws:sqs:us-east-1:000000000000:my-queue");

        assertEquals("aws", arn.partition());
        assertEquals("sqs", arn.service());
        assertEquals("us-east-1", arn.region());
        assertEquals("000000000000", arn.accountId());
        assertEquals("my-queue", arn.resource());
    }

    /**
     * The resource keeps its own colons. {@code split(":", 6)} is what makes a Lambda qualified
     * ARN survive; a plain {@code split(":")} would strip the alias off the end.
     */
    @Test
    void resourceKeepsItsOwnColons() {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(
                "arn:aws:lambda:us-east-1:000000000000:function:order-processor:PROD");

        assertEquals("function:order-processor:PROD", arn.resource());
    }

    /** Global services omit region and account, and those arrive as empty strings, never null. */
    @Test
    void omittedRegionAndAccountAreEmptyNotNull() {
        AwsArnUtils.Arn arn = AwsArnUtils.parse("arn:aws:s3:::my-bucket");

        assertEquals("", arn.region());
        assertEquals("", arn.accountId());
        assertEquals("my-bucket", arn.resource());
    }

    /** An empty resource is legal input and must not collapse the segment count. */
    @Test
    void emptyResourceStillParses() {
        AwsArnUtils.Arn arn = AwsArnUtils.parse("arn:aws:glue:us-east-1:000000000000:");

        assertEquals("glue", arn.service());
        assertEquals("", arn.resource());
    }

    @Test
    void parseIsTheInverseOfToString() {
        String text = "arn:aws:iam::000000000000:role/service-role/my-role";

        assertEquals(text, AwsArnUtils.parse(text).toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:sqs:us-east-1:000000000000",
            "arn:aws:sqs",
            "my-queue",
            "urn:aws:sqs:us-east-1:000000000000:my-queue",
            "  "})
    void malformedArnsAreRejected(String value) {
        assertThrows(IllegalArgumentException.class, () -> AwsArnUtils.parse(value));
    }

    @Test
    void nullIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> AwsArnUtils.parse(null));
    }

    /**
     * Non-commercial partitions parse like any other. Only construction pinned the partition,
     * never parsing.
     */
    @ParameterizedTest
    @CsvSource({
            "arn:aws-us-gov:kms:us-gov-west-1:000000000000:key/abc, aws-us-gov, us-gov-west-1",
            "arn:aws-cn:s3:cn-north-1:000000000000:bucket,          aws-cn,     cn-north-1",
            "arn:aws-iso:sns:us-iso-east-1:000000000000:topic,      aws-iso,    us-iso-east-1"})
    void foreignPartitionsParse(String text, String partition, String region) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(text);

        assertEquals(partition, arn.partition());
        assertEquals(region, arn.region());
    }

    @Test
    void regionOrDefaultFallsBackOnEveryFailureMode() {
        assertEquals("us-east-1", AwsArnUtils.regionOrDefault(null, "us-east-1"));
        assertEquals("us-east-1", AwsArnUtils.regionOrDefault("not-an-arn", "us-east-1"));
        assertEquals("us-east-1", AwsArnUtils.regionOrDefault("arn:aws:s3:::bucket", "us-east-1"));
        assertEquals("eu-west-1",
                AwsArnUtils.regionOrDefault("arn:aws:sqs:eu-west-1:000000000000:q", "us-east-1"));
    }

    @Test
    void accountOrDefaultFallsBackOnEveryFailureMode() {
        assertEquals("000000000000", AwsArnUtils.accountOrDefault(null, "000000000000"));
        assertEquals("000000000000", AwsArnUtils.accountOrDefault("not-an-arn", "000000000000"));
        assertEquals("000000000000",
                AwsArnUtils.accountOrDefault("arn:aws:s3:::bucket", "000000000000"));
        assertEquals("123456789012",
                AwsArnUtils.accountOrDefault("arn:aws:sqs:eu-west-1:123456789012:q", "000000000000"));
    }

    /**
     * The partition is derived from the region, so a resource in GovCloud or China is named with
     * the partition it actually lives in rather than always {@code aws}.
     */
    @ParameterizedTest
    @CsvSource({
            "us-east-1,      arn:aws:sqs:us-east-1:000000000000:q",
            "eu-west-1,      arn:aws:sqs:eu-west-1:000000000000:q",
            "us-gov-west-1,  arn:aws-us-gov:sqs:us-gov-west-1:000000000000:q",
            "cn-north-1,     arn:aws-cn:sqs:cn-north-1:000000000000:q",
            "us-iso-east-1,  arn:aws-iso:sqs:us-iso-east-1:000000000000:q",
            "us-isob-east-1, arn:aws-iso-b:sqs:us-isob-east-1:000000000000:q",
            "eu-isoe-west-1, arn:aws-iso-e:sqs:eu-isoe-west-1:000000000000:q",
            "us-isof-south-1,arn:aws-iso-f:sqs:us-isof-south-1:000000000000:q",
            "eusc-de-east-1, arn:aws-eusc:sqs:eusc-de-east-1:000000000000:q"})
    void partitionIsDerivedFromTheRegion(String region, String expected) {
        assertEquals(expected, AwsArnUtils.Arn.of("sqs", region, "000000000000", "q").toString());
    }

    /**
     * A regionless {@code Arn.of} keeps the commercial partition outside the test build: nothing in
     * the region argument can say otherwise, and an untested path must keep its response. Call
     * sites that know the request's partition use {@link AwsArnUtils.Arn#global}.
     */
    @Test
    void aRegionlessArnStaysInTheCommercialPartitionOutsideTheTestBuild() {
        String previous = System.clearProperty(BlankRegionGuard.FAIL_PROPERTY);
        try {
            assertEquals("arn:aws:iam::000000000000:role/r",
                    AwsArnUtils.Arn.of("iam", "", "000000000000", "role/r").toString());
        } finally {
            if (previous != null) {
                System.setProperty(BlankRegionGuard.FAIL_PROPERTY, previous);
            }
        }
    }

    /** The test build sets the guard's property, so a blank-region mint fails the test that reached it. */
    @Test
    void theTestBuildFailsABlankRegionMint() {
        assertEquals("true", System.getProperty(BlankRegionGuard.FAIL_PROPERTY));

        IllegalStateException blank = assertThrows(IllegalStateException.class,
                () -> AwsArnUtils.Arn.of("sqs", "", "000000000000", "q"));
        assertThrows(IllegalStateException.class, () -> AwsArnUtils.Arn.of("sqs", null, "000000000000", "q"));
        assertThrows(IllegalStateException.class, () -> AwsArnUtils.Arn.of("sqs", "  ", "000000000000", "q"));
        assertTrue(blank.getMessage().contains(AwsArnUtilsTest.class.getName()), blank.getMessage());
    }

    /** A regionless ARN minted the intended way is not a blank-region mint. */
    @Test
    void globalArnsDoNotTripTheGuard() {
        assertEquals("arn:aws-cn:iam::000000000000:role/r",
                AwsArnUtils.Arn.global("aws-cn", "iam", "000000000000", "role/r").toString());
        RegionResolver resolver = new RegionResolver("us-gov-west-1", "000000000000");
        assertEquals("arn:aws-us-gov:iam::000000000000:role/r", resolver.buildGlobalArn("iam", "role/r"));
        assertEquals("arn:aws-us-gov:iam::000000000000:role/r", resolver.buildArn("iam", "", "role/r"));
    }

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.PartitionMatrix#cases")
    void aGlobalArnCarriesTheGivenPartitionAndNoRegion(PartitionCase partitionCase) {
        AwsArnUtils.Arn arn = AwsArnUtils.Arn.global(partitionCase.partition(), "iam", "000000000000", "role/r");
        assertEquals("arn:" + partitionCase.partition() + ":iam::000000000000:role/r", arn.toString());
        PartitionMatrix.assertGlobalArnIn(partitionCase, arn.toString());
    }

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.PartitionMatrix#cases")
    void resourceIfArnForYieldsTheResourceTailInEveryPartition(PartitionCase partitionCase) {
        String prefix = "arn:" + partitionCase.partition() + ":s3:::";
        assertEquals("bucket/key", AwsArnUtils.resourceIfArnFor(prefix + "bucket/key", "s3").orElseThrow());
        assertEquals("", AwsArnUtils.resourceIfArnFor(prefix, "s3").orElseThrow());
        assertTrue(AwsArnUtils.resourceIfArnFor(prefix + "bucket", "sqs").isEmpty());
    }

    @Test
    void resourceIfArnForIsEmptyForNonArns() {
        assertTrue(AwsArnUtils.resourceIfArnFor(null, "s3").isEmpty());
        assertTrue(AwsArnUtils.resourceIfArnFor("bucket", "s3").isEmpty());
        assertTrue(AwsArnUtils.resourceIfArnFor("arn:aws:s3", "s3").isEmpty());
    }

    @Test
    void parseIfArnInMatchesOnlyTheServiceInTheRegionAndItsPartition() {
        String arn = "arn:aws-cn:states:cn-north-1:000000000000:stateMachine:m";
        assertEquals("stateMachine:m", AwsArnUtils.parseIfArnIn(arn, "states", "cn-north-1").orElseThrow().resource());
        assertTrue(AwsArnUtils.parseIfArnIn(arn, "states", "cn-northwest-1").isEmpty());
        assertTrue(AwsArnUtils.parseIfArnIn(arn, "sqs", "cn-north-1").isEmpty());
        assertTrue(AwsArnUtils.parseIfArnIn("arn:aws:states:cn-north-1:000000000000:stateMachine:m",
                "states", "cn-north-1").isEmpty());
    }

    @Test
    void parseIfArnInIsEmptyForNonArns() {
        assertTrue(AwsArnUtils.parseIfArnIn(null, "states", "us-east-1").isEmpty());
        assertTrue(AwsArnUtils.parseIfArnIn("m", "states", "us-east-1").isEmpty());
        assertTrue(AwsArnUtils.parseIfArnIn("arn:aws:states", "states", "us-east-1").isEmpty());
    }

    @Test
    void aPseudoRegionResolvesToItsPartitionWhenMinting() {
        assertEquals("arn:aws-cn:sqs:aws-cn-global:000000000000:q",
                AwsArnUtils.Arn.of("sqs", "aws-cn-global", "000000000000", "q").toString());
    }

    /** A region AWS has not launched yet must not fail closed. */
    @Test
    void anUnrecognisedRegionFallsBackToTheCommercialPartition() {
        assertEquals("arn:aws:sqs:xx-nowhere-9:000000000000:q",
                AwsArnUtils.Arn.of("sqs", "xx-nowhere-9", "000000000000", "q").toString());
    }

    /** The record constructor still takes an explicit partition, for echoing a caller's own. */
    @Test
    void theRecordConstructorKeepsAnExplicitPartition() {
        assertEquals("arn:aws-cn:secretsmanager:us-east-1:000000000000:secret:s",
                new AwsArnUtils.Arn("aws-cn", "secretsmanager", "us-east-1", "000000000000",
                        "secret:s").toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:sqs:us-east-1:000000000000:my-queue",
            "arn:aws-us-gov:sqs:us-gov-west-1:000000000000:my-queue",
            "arn:aws-cn:s3:::bucket",
            "arn:aws:lambda:us-east-1:000000000000:function:f:PROD"})
    void isArnAcceptsAnyPartition(String value) {
        assertTrue(AwsArnUtils.isArn(value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"my-queue", "arn:aws:sqs:us-east-1:000000000000", "arn:", "", "  "})
    void isArnRejectsNonArns(String value) {
        assertFalse(AwsArnUtils.isArn(value));
    }

    @Test
    void isArnRejectsNullRatherThanThrowing() {
        assertFalse(AwsArnUtils.isArn(null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:sqs:us-east-1:000000000000:q", "arn:aws-cn:rds", "arn:"})
    void looksLikeArnAcceptsAnyValueMeantAsAnArn(String value) {
        assertTrue(AwsArnUtils.looksLikeArn(value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"my-queue", "", "  ", "ARN:aws:sqs:us-east-1:000000000000:q", " arn:aws:sqs"})
    void looksLikeArnRejectsNames(String value) {
        assertFalse(AwsArnUtils.looksLikeArn(value));
    }

    @Test
    void looksLikeArnRejectsNullRatherThanThrowing() {
        assertFalse(AwsArnUtils.looksLikeArn(null));
    }

    @Test
    void looksLikeArnAcceptsAMalformedArnThatIsArnRejects() {
        assertTrue(AwsArnUtils.looksLikeArn("arn:aws:rds:us-east-1"));
        assertFalse(AwsArnUtils.isArn("arn:aws:rds:us-east-1"));
    }

    /**
     * The shape the {@code startsWith("arn:aws:dynamodb:")} probes were reaching for: is this
     * identifier an ARN for my service, whatever partition it came from.
     */
    @Test
    void isArnForMatchesTheServiceInAnyPartition() {
        assertTrue(AwsArnUtils.isArnFor("arn:aws:dynamodb:us-east-1:000000000000:table/t",
                "dynamodb"));
        assertTrue(AwsArnUtils.isArnFor("arn:aws-cn:dynamodb:cn-north-1:000000000000:table/t",
                "dynamodb"));
        assertFalse(AwsArnUtils.isArnFor("arn:aws:kinesis:us-east-1:000000000000:stream/s",
                "dynamodb"));
        assertFalse(AwsArnUtils.isArnFor("my-table", "dynamodb"));
        assertFalse(AwsArnUtils.isArnFor(null, "dynamodb"));
    }

    /**
     * {@code parse}, {@code isArn} and {@code isArnFor} read the six segments and nothing else: an
     * empty or a made-up partition parses. Stored data and 800 callers rely on that; a caller that
     * needs a real partition asks {@link AwsArnUtils.Arn#hasPublishedPartition}.
     */
    @ParameterizedTest
    @CsvSource({
            "arn::iam::123456789012:role/x,    ''",
            "arn:foo:iam::123456789012:role/x, foo"})
    void anEmptyOrMadeUpPartitionStillParses(String text, String partition) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(text);

        assertEquals(partition, arn.partition());
        assertEquals("iam", arn.service());
        assertEquals("", arn.region());
        assertEquals("123456789012", arn.accountId());
        assertEquals("role/x", arn.resource());
        assertEquals(text, arn.toString());
        assertTrue(AwsArnUtils.isArn(text));
        assertTrue(AwsArnUtils.isArnFor(text, "iam"));
        assertFalse(AwsArnUtils.isArnFor(text, "sts"));
        assertEquals("role/x", AwsArnUtils.resourceIfArnFor(text, "iam").orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "aws", "aws-cn", "aws-us-gov", "aws-iso", "aws-iso-b", "aws-iso-e", "aws-iso-f", "aws-eusc",
            "aws-a-b-c"})
    void partitionRegexMatchesEveryPartitionShapedId(String partition) {
        assertTrue(Pattern.matches(AwsArnUtils.PARTITION_REGEX, partition));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "foo", "AWS", "aws-", "aws-CN", "aws-toolong", "aws-a-b-c-d", "aws-1", "aws:cn", "xaws"})
    void partitionRegexRejectsAnythingElse(String partition) {
        assertFalse(Pattern.matches(AwsArnUtils.PARTITION_REGEX, partition));
    }

    /** The group is non-capturing, so a pattern built around it keeps its own group numbers. */
    @Test
    void partitionRegexAddsNoCapturingGroup() {
        Matcher matcher = Pattern.compile("arn:" + AwsArnUtils.PARTITION_REGEX + ":iam::(\\d{12}):root")
                .matcher("arn:aws-us-gov:iam::123456789012:root");

        assertTrue(matcher.matches());
        assertEquals(1, matcher.groupCount());
        assertEquals("123456789012", matcher.group(1));
    }

    @ParameterizedTest
    @CsvSource({
            "arn:aws:kinesis:us-east-1:000000000000:stream/orders,                 stream,    orders",
            "arn:aws:iam::000000000000:role/service-role/app,                      role,      app",
            "arn:aws:iam::000000000000:role/app,                                   role,      app",
            "arn:aws:lambda:us-east-1:000000000000:function:f,                     function,  f",
            "arn:aws:lambda:us-east-1:000000000000:function:f:PROD,                function,  PROD",
            "arn:aws:sns:us-east-1:000000000000:topic,                             '',        topic",
            "arn:aws:logs:us-east-1:000000000000:log-group:app:*,                  log-group, *",
            "arn:aws:logs:us-east-1:000000000000:log-group:/aws/lambda/f:*,        log-group, f:*",
            "arn:aws:kinesis:us-east-1:000000000000:stream/orders/consumer/c:17,   stream,    c:17",
            "arn:aws:s3:::bucket/dir/key,                                          bucket,    key",
            "arn:aws:iam::000000000000:root,                                       '',        root",
            "arn:aws:iam::000000000000:role/,                                      role,      ''"})
    void resourceTypeAndIdSliceTheResource(String text, String type, String id) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(text);

        assertEquals(type, arn.resourceType());
        assertEquals(id, arn.resourceId());
    }

    @Test
    void anEmptyResourceHasNoTypeAndNoId() {
        AwsArnUtils.Arn arn = AwsArnUtils.parse("arn:aws:sqs:us-east-1:000000000000:");

        assertEquals("", arn.resourceType());
        assertEquals("", arn.resourceId());
    }

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.PartitionMatrix#cases")
    void everyPublishedPartitionIsPublished(PartitionCase partitionCase) {
        assertTrue(AwsArnUtils.Arn.global(partitionCase.partition(), "iam", "000000000000", "root")
                .hasPublishedPartition());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn::iam::123456789012:role/x",
            "arn:foo:iam::123456789012:role/x",
            "arn:AWS:iam::123456789012:role/x",
            "arn: aws:iam::123456789012:role/x",
            "arn:aws-a-b-c:iam::123456789012:role/x"})
    void anEmptyMadeUpOrMisspelledPartitionIsNotPublished(String text) {
        assertFalse(AwsArnUtils.parse(text).hasPublishedPartition());
    }

    @Test
    void isArnForWithAResourceTypeMatchesTheLeadingWordOfTheResource() {
        assertTrue(AwsArnUtils.isArnFor("arn:aws:kinesis:us-east-1:000000000000:stream/s", "kinesis", "stream"));
        assertTrue(AwsArnUtils.isArnFor(
                "arn:aws-cn:kinesis:cn-north-1:000000000000:stream/s/consumer/c:1", "kinesis", "stream"));
        assertTrue(AwsArnUtils.isArnFor("arn:aws:lambda:us-east-1:000000000000:function:f", "lambda", "function"));
        assertFalse(AwsArnUtils.isArnFor("arn:aws:dynamodb:us-east-1:000000000000:stream/s", "kinesis", "stream"));
        assertFalse(AwsArnUtils.isArnFor("arn:aws:kinesis:us-east-1:000000000000:streams/s", "kinesis", "stream"));
        assertFalse(AwsArnUtils.isArnFor("arn:aws:kinesis:us-east-1:000000000000:stream", "kinesis", "stream"));
        assertFalse(AwsArnUtils.isArnFor("junk:stream/s", "kinesis", "stream"));
        assertFalse(AwsArnUtils.isArnFor(null, "kinesis", "stream"));
    }

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.PartitionMatrix#cases")
    void parseOrThrowReadsAnArnOfAnyPublishedPartition(PartitionCase partitionCase) {
        String text = "arn:" + partitionCase.partition() + ":sqs:" + partitionCase.region() + ":000000000000:q";

        assertEquals(AwsArnUtils.parse(text), AwsArnUtils.parseOrThrow(text, IllegalStateException::new));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {
            "", "  ", "my-queue", "arn:aws:sqs:us-east-1:000000000000",
            "arn::iam::123456789012:role/x", "arn:foo:iam::123456789012:role/x"})
    void parseOrThrowThrowsTheCallersErrorForAnythingElse(String value) {
        AwsException thrown = assertThrows(AwsException.class, () -> AwsArnUtils.parseOrThrow(value,
                () -> new AwsException("ValidationException", "not an ARN", 400)));

        assertEquals("ValidationException", thrown.getErrorCode());
    }

    @Test
    void regionIfArnIsEmptyUnlessTheArnNamesARegion() {
        assertEquals(Optional.of("eu-west-1"), AwsArnUtils.regionIfArn("arn:aws:sqs:eu-west-1:000000000000:q"));
        assertEquals(Optional.of("cn-north-1"), AwsArnUtils.regionIfArn("arn:aws-cn:sqs:cn-north-1:000000000000:q"));
        assertEquals(Optional.empty(), AwsArnUtils.regionIfArn("arn:aws:s3:::bucket"));
        assertEquals(Optional.empty(), AwsArnUtils.regionIfArn("arn:aws:sqs:eu-west-1:000000000000"));
        assertEquals(Optional.empty(), AwsArnUtils.regionIfArn("not-an-arn"));
        assertEquals(Optional.empty(), AwsArnUtils.regionIfArn(""));
        assertEquals(Optional.empty(), AwsArnUtils.regionIfArn(null));
    }

    @Test
    void s3ObjectArnSplitsBucketAndKey() {
        assertEquals(new AwsArnUtils.S3ObjectRef("logs", "firelens/extra.conf"),
                AwsArnUtils.parseS3ObjectArn("arn:aws:s3:::logs/firelens/extra.conf"));
        assertEquals(new AwsArnUtils.S3ObjectRef("logs", "extra.conf"),
                AwsArnUtils.parseS3ObjectArn("arn:aws:s3:us-east-1:000000000000:logs/extra.conf"));
    }

    /**
     * Everything ECS rejects as "Invalid arn syntax" for a FireLens {@code config-file-value}:
     * not an ARN at all (the {@code s3://bucket/key} form users try), another service's ARN, and
     * an ARN with no key or no bucket. Null rather than an exception, because the same helper
     * backs the defensive path at task launch.
     */
    @Test
    void s3ObjectArnIsNullForAnythingThatIsNotAnS3Object() {
        assertNull(AwsArnUtils.parseS3ObjectArn("s3://logs/extra.conf"));
        assertNull(AwsArnUtils.parseS3ObjectArn("arn:aws:s3:::logs"));
        assertNull(AwsArnUtils.parseS3ObjectArn("arn:aws:s3:::logs/"));
        assertNull(AwsArnUtils.parseS3ObjectArn("arn:aws:sqs:us-east-1:000000000000:my-queue"));
        assertNull(AwsArnUtils.parseS3ObjectArn(null));
    }

    @Test
    void queueUrlIsAccountThenQueueName() {
        assertEquals("http://localhost:4566/000000000000/my-queue",
                AwsArnUtils.arnToQueueUrl("arn:aws:sqs:us-east-1:000000000000:my-queue",
                        "http://localhost:4566"));
    }

    @Test
    void partitionOrDefaultUsesTheDefaultOnlyWhenTheValueIsNotAnArn() {
        assertEquals("aws-cn", AwsArnUtils.partitionOrDefault("arn:aws-cn:iam::000000000000:role/r", "aws"));
        assertEquals("aws-us-gov", AwsArnUtils.partitionOrDefault(null, "aws-us-gov"));
        assertEquals("aws-us-gov", AwsArnUtils.partitionOrDefault("", "aws-us-gov"));
        assertEquals("aws-us-gov", AwsArnUtils.partitionOrDefault("my-role", "aws-us-gov"));
        assertEquals("aws-us-gov", AwsArnUtils.partitionOrDefault("arn:aws:iam", "aws-us-gov"));
    }

    /**
     * A pin of today's behaviour, not a requirement: a six-segment ARN answers with whatever its partition field
     * holds, so an empty one comes back empty and an unpublished one comes back as written, and neither takes the
     * default. A caller minting from the answer has to check it ({@code Arn.hasPublishedPartition}).
     */
    @Test
    void partitionOrDefaultPinsThatAnEmptyOrUnpublishedPartitionIsReturnedAsWritten() {
        assertEquals("", AwsArnUtils.partitionOrDefault("arn::iam::000000000000:role/r", "aws-cn"));
        assertEquals("bogus", AwsArnUtils.partitionOrDefault("arn:bogus:iam::000000000000:role/r", "aws-cn"));
    }

    /**
     * A pin of today's behaviour, not a requirement: {@code parseIfArnIn} places a Region no partition publishes in
     * the commercial partition, whatever partition the deployment serves, while {@link RegionResolver#buildArn}
     * places it in the deployment's. So in a China deployment the ARN Floci mints for such a Region is not
     * recognised as being in it, and the commercial spelling is.
     */
    @Test
    void parseIfArnInPinsTheCommercialFallbackForAnUnknownRegionInANonCommercialDeployment() {
        RegionResolver china = new RegionResolver("cn-north-1", "000000000000");
        String minted = china.buildArn("states", "xx-nowhere-9", "000000000000", "stateMachine:m");

        assertEquals("arn:aws-cn:states:xx-nowhere-9:000000000000:stateMachine:m", minted);
        assertTrue(AwsArnUtils.parseIfArnIn(minted, "states", "xx-nowhere-9").isEmpty());
        assertTrue(AwsArnUtils.parseIfArnIn("arn:aws:states:xx-nowhere-9:000000000000:stateMachine:m", "states",
                "xx-nowhere-9").isPresent());
    }

    @Test
    void resourceAfterTypeKeepsEverythingTheTypePrefixes() {
        assertEquals("path/name", AwsArnUtils.parse("arn:aws:iam::000000000000:role/path/name").resourceAfterType());
        assertEquals("name:alias",
                AwsArnUtils.parse("arn:aws:lambda:us-east-1:000000000000:function:name:alias").resourceAfterType());
        assertEquals("aws.partner/a/b",
                AwsArnUtils.parse("arn:aws:events:us-east-1:000000000000:event-bus/aws.partner/a/b").resourceAfterType());
        assertEquals("sns:publish",
                AwsArnUtils.parse("arn:aws:scheduler:::aws-sdk:sns:publish").resourceAfterType());
        assertEquals("topic", AwsArnUtils.parse("arn:aws:sns:us-east-1:000000000000:topic").resourceAfterType());
    }

    @Test
    void resourceIfArnForWithAResourceTypeGivesWhatTheTypePrefixes() {
        assertEquals(Optional.of("orders"), AwsArnUtils.resourceIfArnFor(
                "arn:aws-us-gov:events:us-gov-west-1:000000000000:event-bus/orders", "events", "event-bus"));
        assertEquals(Optional.empty(), AwsArnUtils.resourceIfArnFor(
                "arn:aws:events:us-east-1:000000000000:rule/orders", "events", "event-bus"));
        assertEquals(Optional.empty(), AwsArnUtils.resourceIfArnFor("orders", "events", "event-bus"));
        assertEquals(Optional.empty(), AwsArnUtils.resourceIfArnFor(null, "events", "event-bus"));
    }

    @Test
    void isArnForComparesTheWholeService() {
        String directoryBucket = "arn:aws:s3express:us-east-1:000000000000:bucket/b--use1-az4--x-s3";
        assertTrue(AwsArnUtils.isArnFor(directoryBucket, "s3express"));
        assertFalse(AwsArnUtils.isArnFor(directoryBucket, "s3"));
        assertFalse(AwsArnUtils.isArnFor("arn:aws:s3:::bucket", "s3express"));
        assertFalse(AwsArnUtils.isArnFor("arn:aws:s3:::bucket", "s3:::bucket"));
        assertFalse(AwsArnUtils.isArnFor("arn:aws:s3:::bucket", ""));
        assertFalse(AwsArnUtils.isArnFor("arn:aws:s3:::bucket", null));
    }

    @Test
    void resourceLookupAcceptsEmptyFieldsAndKeepsResourceColons() {
        assertFalse(AwsArnUtils.isArnFor("arn:aws:s3::", "s3"));
        assertTrue(AwsArnUtils.isArnFor("arn:::::", ""));
        assertEquals(Optional.of(""), AwsArnUtils.resourceIfArnFor("arn:aws:s3:::", "s3"));
        assertEquals(Optional.of("name:alias"), AwsArnUtils.resourceIfArnFor("arn:aws:s3:::name:alias", "s3"));
    }
}
