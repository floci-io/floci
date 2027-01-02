package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.ResourcePolicyScope;
import io.floci.aws.testing.GapsFile;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Replays each policy put AWS's evaluation suite recorded S3 or S3 Control answering, as
 * {@code tools/aws/fetch_s3_policy_refusals.py} vendors the suite's recordings into {@code aws/s3-policy-refusals.json}
 * ({@code answers}).
 *
 * <p>A policy refused as malformed is refused for what the document says, so each is replayed by itself, on a bucket or
 * an access point of the name the recording gives, IAM holding no role or user, and refused with the same status, code,
 * message and detail. A policy accepted is checked as Floci checks a policy put, against the bucket or access point of
 * the name the recording gives, every principal it names taken as held, as it was when AWS accepted it: none is
 * refused. A policy naming a principal the recording binds whole ({@code {{dev_arn}}}, an ARN an earlier step created)
 * is not replayed, its value being the earlier step's. Whether the put then goes through depends on the steps the
 * recording took before it, public access it blocked or left open, which a put replayed by itself does not take, and
 * so do the suite's {@code AccessDenied} answers; the integration tests cover those.
 *
 * <p>A value the recording leaves unbound is written in, the account and the Region as {@link #ACCOUNT} and
 * {@link #REGION}, any other value (a name it generated) after its own name. A refusal Floci knowingly answers
 * otherwise is listed with the reason in {@code resource-policy/s3-policy-refusals-gaps.tsv}, and must still differ.
 */
class S3PolicyAwsRecordingsTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "us-west-2";
    private static final String BUCKET = "recorded-bucket";
    private static final String MALFORMED_POLICY = "MalformedPolicy";
    private static final String PUT_BUCKET_POLICY = "s3:PutBucketPolicy";
    private static final String PUT_ACCESS_POINT_POLICY = "s3control:PutAccessPointPolicy";
    private static final String GAPS = "/resource-policy/s3-policy-refusals-gaps.tsv";
    private static final Pattern BINDING = Pattern.compile("\\{\\{([a-z0-9_]+)}}");

    @TempDir
    Path tempDir;

    /**
     * One recorded answer: the code, the message and the detail null for an acceptance, the detail null where AWS sent
     * none, and {@code gap} the reason Floci knowingly answers otherwise, null where it answers as AWS did.
     */
    record Answer(String id, String service, String operation, String name, String policy, int status, String code,
                  String message, String detail, String gap) {

        @Override
        public String toString() {
            return id;
        }
    }

    static List<Answer> recorded() {
        Map<String, String> gaps = GapsFile.read(GAPS);
        List<Answer> answers = new ArrayList<>();
        for (JsonNode answer : answers()) {
            if (!MALFORMED_POLICY.equals(answer.path("code").stringValue(null))) {
                continue;
            }
            String id = answer.path("id").stringValue();
            answers.add(new Answer(id, answer.path("service").stringValue(), answer.path("operation").stringValue(),
                    bound(answer.path("name").stringValue()), bound(answer.path("policy").stringValue()),
                    answer.path("status").intValue(), answer.path("code").stringValue(),
                    bound(answer.path("message").stringValue()),
                    Optional.ofNullable(answer.path("detail").stringValue(null))
                            .map(S3PolicyAwsRecordingsTest::bound).orElse(null),
                    gaps.remove(id)));
        }
        assertTrue(gaps.isEmpty(), "gap entries for refusals the recordings do not hold: " + gaps.keySet());
        assertFalse(answers.isEmpty(), S3PolicyRefusals.RESOURCE + " records no policy refused as malformed");
        return answers;
    }

    /**
     * Each policy put S3 or S3 Control was recorded accepting, of the two operations Floci checks a policy of, but one
     * naming a principal the recording binds whole.
     */
    static List<Answer> accepted() {
        List<Answer> answers = new ArrayList<>();
        for (JsonNode answer : answers()) {
            String operation = answer.path("service").stringValue() + ":" + answer.path("operation").stringValue();
            if (answer.has("code") || !List.of(PUT_BUCKET_POLICY, PUT_ACCESS_POINT_POLICY).contains(operation)
                    || namesABoundPrincipal(answer.path("policy").stringValue())) {
                continue;
            }
            answers.add(new Answer(answer.path("id").stringValue(), answer.path("service").stringValue(),
                    answer.path("operation").stringValue(), bound(answer.path("name").stringValue()),
                    bound(answer.path("policy").stringValue()), answer.path("status").intValue(), null, null, null,
                    null));
        }
        assertFalse(answers.isEmpty(), S3PolicyRefusals.RESOURCE + " records no policy accepted");
        return answers;
    }

    /** Whether {@code policy}, as the recording writes it, names a principal that is a value the recording binds. */
    private static boolean namesABoundPrincipal(String policy) {
        JsonNode statements = JacksonConfig.jsonMapper().readTree(policy).path("Statement");
        for (JsonNode statement : statements.isArray() ? statements : List.of(statements)) {
            for (String element : List.of("Principal", "NotPrincipal")) {
                for (JsonNode identifiers : statement.path(element)) {
                    for (JsonNode identifier : identifiers.isArray() ? identifiers : List.of(identifiers)) {
                        if (identifier.isString() && BINDING.matcher(identifier.stringValue()).matches()) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static JsonNode answers() {
        try (InputStream in = S3PolicyAwsRecordingsTest.class.getResourceAsStream("/" + S3PolicyRefusals.RESOURCE)) {
            return JacksonConfig.jsonMapper().readTree(in).path("answers");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** {@code text}, each value the recording leaves unbound written in. */
    private static String bound(String text) {
        Matcher binding = BINDING.matcher(text);
        StringBuilder bound = new StringBuilder();
        while (binding.find()) {
            String value = switch (binding.group(1)) {
                case "account" -> ACCOUNT;
                case "region" -> REGION;
                default -> "recorded-" + binding.group(1).replace('_', '-');
            };
            binding.appendReplacement(bound, Matcher.quoteReplacement(value));
        }
        binding.appendTail(bound);
        return bound.toString();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("recorded")
    void aPolicyRefusedAsMalformedIsRefusedAsAwsWasRecordedRefusingIt(Answer recorded) {
        AwsException actual = put(recorded);

        if (recorded.gap() != null) {
            boolean same = actual != null && recorded.status() == actual.getHttpStatus()
                    && recorded.code().equals(actual.getErrorCode()) && recorded.message().equals(actual.getMessage())
                    && Objects.equals(recorded.detail(), detail(actual));
            assertFalse(same, recorded.id() + " now answers as AWS did: remove it from the gaps file");
            return;
        }
        assertNotNull(actual, () -> recorded.id() + " was refused by AWS: " + recorded.message());
        assertEquals(recorded.status(), actual.getHttpStatus());
        assertEquals(recorded.code(), actual.getErrorCode());
        assertEquals(recorded.message(), actual.getMessage());
        assertEquals(recorded.detail(), detail(actual));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("accepted")
    void aPolicyAwsAcceptedPassesTheChecksOfAPolicyPut(Answer recorded) {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        Predicate<String> held = principal -> true;
        assertDoesNotThrow(() -> {
            if (PUT_BUCKET_POLICY.equals(recorded.service() + ":" + recorded.operation())) {
                S3BucketPolicyValidator.validate(recorded.policy(), ResourcePolicyScope.of(
                        S3ObjectActions.forOperation("PutBucketPolicy"),
                        S3ResourceArns.bucket(regionResolver.partitionForRegion(REGION), recorded.name())), held);
            } else {
                S3BucketPolicyValidator.validateAccessPointPolicy(recorded.policy(), ResourcePolicyScope.of(
                        S3ObjectActions.forControlOperation("PutAccessPointPolicy"),
                        regionResolver.buildArn("s3", REGION, ACCOUNT, "accesspoint/" + recorded.name())), held);
            }
        }, () -> recorded.id() + " was accepted by AWS");
    }

    /** The refusal Floci answers the recorded put with, none for an acceptance. */
    private AwsException put(Answer recorded) {
        try {
            switch (recorded.service() + ":" + recorded.operation()) {
                case PUT_BUCKET_POLICY -> {
                    S3Service s3Service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(),
                            tempDir.resolve("s3"), false);
                    s3Service.createBucket(recorded.name(), REGION);
                    s3Service.putBucketPolicy("s3:PutBucketPolicy", recorded.name(), recorded.policy());
                }
                case PUT_ACCESS_POINT_POLICY -> {
                    S3AccessPointService service = accessPoints();
                    service.create(recorded.name(), BUCKET, ACCOUNT, null, null, null);
                    service.putPolicy(recorded.operation(), recorded.name(), ACCOUNT, REGION, recorded.policy());
                }
                default -> fail(recorded.id() + " puts a policy with " + recorded.service() + " "
                        + recorded.operation() + ", which this test does not replay");
            }
            return null;
        } catch (AwsException e) {
            return e;
        }
    }

    private static String detail(AwsException refusal) {
        return refusal.getExtendedData() == null ? null
                : Objects.toString(refusal.getExtendedData().get("Detail"), null);
    }

    /** Access points over one bucket in the recording's Region, IAM holding no role or user. */
    @SuppressWarnings("unchecked")
    private static S3AccessPointService accessPoints() {
        S3Service s3Service = mock(S3Service.class);
        when(s3Service.findBucketRegionForAccount(ACCOUNT, BUCKET)).thenReturn(Optional.of(REGION));
        when(s3Service.accountBlockPublicAccess(anyString())).thenReturn(S3BlockPublicAccessSettings.NONE);
        RequestContext requestContext = new RequestContext();
        requestContext.setAccountId(ACCOUNT);
        Instance<RequestContext> context = mock(Instance.class);
        when(context.isResolvable()).thenReturn(true);
        when(context.get()).thenReturn(requestContext);
        return new S3AccessPointService(new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, ACCOUNT),
                s3Service, new RegionResolver(REGION, ACCOUNT), new ObjectMapper());
    }
}
