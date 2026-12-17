package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.provisioners.CfnDynamicReferences;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A TemplateURL is often a presigned S3 URL, whose query holds the signature, the security token and the credential.
 * A template that cannot be fetched is reported by its bucket and key, in the log and in the error the caller gets,
 * and never with the query.
 */
class CloudFormationTemplateUrlSecretsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String TOKEN = "SESSIONTOKENVALUE0123";
    private static final String SIGNATURE = "SIGNATUREVALUE4567";
    private static final String CREDENTIAL = "AKIDCREDENTIAL89";
    private static final String PRESIGNED = "https://my-bucket.s3.us-east-1.amazonaws.com/templates/app.json"
            + "?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Credential=" + CREDENTIAL + "%2F20260101%2Fus-east-1%2Fs3"
            + "%2Faws4_request&X-Amz-Security-Token=" + TOKEN + "&X-Amz-Signature=" + SIGNATURE;

    private final S3Service s3 = mock(S3Service.class);
    private CloudFormationService service;

    @BeforeEach
    void createService() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.getAccountId()).thenReturn(ACCOUNT);
        service = new CloudFormationService(mock(CfnResourceDispatcher.class), s3, mock(SsmService.class),
                mock(GetStackOutputRoleAuthorizer.class), mock(CfnDynamicReferences.class),
                JacksonConfig.jsonMapper(), config, resolver, Clock.systemUTC(), new InMemoryStorageFactory(ACCOUNT));
    }

    @AfterEach
    void closeService() {
        service.stop();
    }

    @Test
    void anUnreadableTemplateIsReportedByBucketAndKeyWithoutTheQuery() {
        when(s3.getObject(anyString(), anyString())).thenThrow(new AwsException("InternalError", "storage down", 500));
        List<RuntimeException> thrown = new ArrayList<>();

        List<String> logged = logged(() -> thrown.add(assertThrows(RuntimeException.class,
                () -> service.resolveTemplateBody(null, PRESIGNED))));

        assertFalse(logged.isEmpty(), "the failure is logged");
        assertTrue(logged.stream().anyMatch(line -> line.contains("my-bucket") && line.contains("templates/app.json")),
                logged.toString());
        assertNoSecret(logged.toString());
        assertNoSecret(allMessages(thrown.get(0)));
        assertTrue(thrown.get(0).getMessage().contains("my-bucket") && thrown.get(0).getMessage().contains(
                "templates/app.json"), thrown.get(0).getMessage());
    }

    @Test
    void anUnexpectedFailureOfTheFetchLeavesTheQueryOutToo() {
        when(s3.getObject(anyString(), anyString())).thenThrow(new IllegalStateException("storage unavailable"));
        List<RuntimeException> thrown = new ArrayList<>();

        List<String> logged = logged(() -> thrown.add(assertThrows(RuntimeException.class,
                () -> service.resolveTemplateBody(null, PRESIGNED))));

        assertNoSecret(logged.toString());
        assertNoSecret(allMessages(thrown.get(0)));
        assertTrue(thrown.get(0).getMessage().contains("storage unavailable"), thrown.get(0).getMessage());
    }

    // Measured on AWS (us-east-1, 2026-12-17), alike for CreateStack and ValidateTemplate: a TemplateURL that is not a
    // usable URL is a 400 ValidationError that never echoes the URL, whatever its query holds.
    @Test
    void aMalformedTemplateUrlIsRefusedWithAwsWordingAndWithoutEchoingIt() {
        String malformed = "https://my-bucket.s3.amazonaws.com/a b.json?X-Amz-Security-Token=" + TOKEN
                + "&X-Amz-Signature=" + SIGNATURE;

        AwsException refused = assertThrows(AwsException.class, () -> service.resolveTemplateBody(null, malformed));

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("TemplateURL must be a supported URL.", refused.getMessage());
        assertNoSecret(allMessages(refused));
    }

    @Test
    void aTemplateUrlWithNoHostIsRefusedWithAwsWording() {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.resolveTemplateBody(null, "https:///t.json?X-Amz-Signature=" + SIGNATURE));

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals("TemplateURL must be a supported URL.", refused.getMessage());
        assertNoSecret(allMessages(refused));
    }

    @Test
    void aTemplateUrlOnAHostWithAnUnderscoreIsReadPathStyle() {
        S3Object template = mock(S3Object.class);
        when(template.getData()).thenReturn("{}".getBytes(StandardCharsets.UTF_8));
        when(s3.getObject("my-bucket", "templates/app.json")).thenReturn(template);

        assertEquals("{}", service.resolveTemplateBody(null, "http://floci_app:4566/my-bucket/templates/app.json"));
    }

    @Test
    void aTemplateUrlWithNoSchemeIsRefusedWithAwsWording() {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.resolveTemplateBody(null, "not a url?X-Amz-Signature=" + SIGNATURE));

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("The location for an Amazon S3 bucket must start with https://", refused.getMessage());
        assertNoSecret(allMessages(refused));
    }

    @Test
    void anObjectTheCallerMayNotReadIsAnS3ErrorAsAwsWordsIt() {
        when(s3.getObject(anyString(), anyString())).thenThrow(new AwsException("AccessDenied", "Access Denied", 403));

        AwsException refused = assertThrows(AwsException.class,
                () -> service.resolveTemplateBody(null, PRESIGNED));

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("S3 error: Access Denied\nFor more information check"
                + " http://docs.aws.amazon.com/AmazonS3/latest/API/ErrorResponses.html", refused.getMessage());
        assertNoSecret(allMessages(refused));
    }

    private static List<String> logged(Runnable action) {
        return LogCapture.captureFromThisThread(CloudFormationService.class, action).stream()
                .map(LogCapture::formatted).toList();
    }

    private static String allMessages(Throwable error) {
        StringBuilder text = new StringBuilder();
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            text.append(cause).append('\n');
        }
        return text.toString();
    }

    private static void assertNoSecret(String text) {
        for (String secret : List.of(TOKEN, SIGNATURE, CREDENTIAL, "X-Amz-")) {
            assertFalse(text.contains(secret), secret + " in " + text);
        }
    }
}
