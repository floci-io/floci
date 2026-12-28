package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.model.LambdaUrlConfig;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** A function URL whose auth type is neither {@code AWS_IAM} nor {@code NONE} invokes nothing, whoever calls it. */
class LambdaUrlAuthorizerTest {

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "aws_iam", "BOGUS"})
    void aUrlOfNeitherAuthTypeRefusesEveryCaller(String authType) {
        // Catches: a URL without a known auth type checked as a public one, the function policy then its only gate
        IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenReturn(true);
        LambdaUrlConfig url = new LambdaUrlConfig();
        url.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:fn");
        url.setAuthType(authType);

        assertFalse(new LambdaUrlAuthorizer(enforcement, JacksonConfig.jsonMapper(), mock(EmulatorConfig.class))
                .allows(url, mock(HttpHeaders.class), mock(UriInfo.class)));
        verify(enforcement).enforces();
        verifyNoMoreInteractions(enforcement);
    }
}
