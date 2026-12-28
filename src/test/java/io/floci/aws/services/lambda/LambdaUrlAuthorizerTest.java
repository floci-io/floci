package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.services.lambda.model.LambdaUrlConfig;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** What a function URL decides on an auth type AWS does not have, and on one that changes while it decides. */
class LambdaUrlAuthorizerTest {

    private static final String FUNCTION_ARN = "arn:aws:lambda:us-east-1:000000000000:function:fn";

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "aws_iam", "BOGUS"})
    void aUrlOfNeitherAuthTypeRefusesEveryCaller(String authType) {
        // Catches: a URL without a known auth type checked as a public one, the function policy then its only gate
        IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenReturn(true);
        LambdaUrlConfig url = new LambdaUrlConfig();
        url.setFunctionArn(FUNCTION_ARN);
        url.setAuthType(authType);

        assertEquals(LambdaUrlAuthorizer.Decision.FORBIDDEN, decide(enforcement, url));
        verify(enforcement).enforces();
        verifyNoMoreInteractions(enforcement);
    }

    @Test
    void anUpdateWhileARequestIsCheckedChangesNothingForThatRequest() {
        // Catches: the signed service checked with the auth type before an update, the caller with the one after it
        IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenReturn(true);
        when(enforcement.allowsAnonymousCaller(any(), any(), any())).thenReturn(true);
        doThrow(new AwsException("AccessDeniedException", "no caller", 403))
                .when(enforcement).authorizeSignedCaller(any(), any(), any(), any());
        LambdaUrlConfig url = new LambdaUrlConfig() {
            private String next = "NONE";

            @Override
            public String getAuthType() {
                String read = next;
                next = "AWS_IAM";
                return read;
            }
        };
        url.setFunctionArn(FUNCTION_ARN);

        assertEquals(LambdaUrlAuthorizer.Decision.INVOKE, decide(enforcement, url));
    }

    private static LambdaUrlAuthorizer.Decision decide(IamEnforcementFilter enforcement, LambdaUrlConfig url) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        return new LambdaUrlAuthorizer(enforcement, JacksonConfig.jsonMapper(), config,
                new ResolvedServiceCatalog(config))
                .decide(url, mock(HttpHeaders.class), mock(UriInfo.class));
    }
}
