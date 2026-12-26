package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Replays what S3 Control answered each policy put on an access point that AWS's evaluation suite recorded from real
 * AWS, as {@code tools/aws/fetch_s3_policy_refusals.py} vendors it into {@code aws/s3-policy-refusals.json}
 * ({@code answers}): the status, the code, the message and the detail of each refusal, and each acceptance.
 *
 * <p>An acceptance is replayed as the policy being stored, not by its status: the recording shows S3 Control answering
 * it with 204, and {@code PutAccessPointPolicy} answers 200, the status botocore's S3 Control model gives it by
 * declaring none, which {@code docs/services/s3.md} states.
 */
class S3AccessPointPolicyAwsCorpusTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "us-west-2";
    private static final String BUCKET = "recorded-bucket";

    /** One recorded put; {@code code}, {@code message} and {@code detail} are null where AWS sent none. */
    record Answer(String name, String policy, int status, String code, String message, String detail) {

        @Override
        public String toString() {
            return status + " " + (message != null ? message : "accepted");
        }
    }

    static List<Answer> recorded() {
        JsonNode table;
        try (InputStream in = S3AccessPointPolicyAwsCorpusTest.class.getResourceAsStream(
                "/" + S3PolicyRefusals.RESOURCE)) {
            table = JacksonConfig.jsonMapper().readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        List<Answer> answers = new ArrayList<>();
        for (JsonNode answer : table.path("answers")) {
            answers.add(new Answer(answer.path("name").stringValue(), bound(answer.path("policy").stringValue()),
                    answer.path("status").intValue(), answer.path("code").stringValue(null),
                    answer.path("message").stringValue(null),
                    Optional.ofNullable(answer.path("detail").stringValue(null))
                            .map(S3AccessPointPolicyAwsCorpusTest::bound).orElse(null)));
        }
        assertFalse(answers.isEmpty(), S3PolicyRefusals.RESOURCE + " records no policy put on an access point");
        return answers;
    }

    /** {@code text}, the account and the Region the recording leaves unbound written in. */
    private static String bound(String text) {
        String bound = text.replace("{{account}}", ACCOUNT).replace("{{region}}", REGION);
        assertFalse(bound.contains("{{"), "the recording binds a value this replay does not: " + text);
        return bound;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("recorded")
    void putAccessPointPolicyAnswersAsS3ControlDid(Answer recorded) {
        S3AccessPointService service = service();
        service.create(recorded.name(), BUCKET, ACCOUNT, null, null, null);

        if (recorded.code() == null) {
            assertDoesNotThrow(() -> service.putPolicy(recorded.name(), ACCOUNT, REGION, recorded.policy()));
            return;
        }
        AwsException refused = assertThrows(AwsException.class,
                () -> service.putPolicy(recorded.name(), ACCOUNT, REGION, recorded.policy()));
        assertEquals(recorded.status(), refused.getHttpStatus());
        assertEquals(recorded.code(), refused.getErrorCode());
        assertEquals(recorded.message(), refused.getMessage());
        if (recorded.detail() != null) {
            assertEquals(Map.of("Detail", recorded.detail()), refused.getExtendedData());
        } else {
            assertNull(refused.getExtendedData());
        }
    }

    /** A service over one bucket in the recording's Region, IAM holding no role or user. */
    @SuppressWarnings("unchecked")
    private static S3AccessPointService service() {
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
