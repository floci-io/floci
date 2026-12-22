package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ssm.model.Parameter;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SsmJsonHandlerSecretReferenceTest {

    private static final String REGION = "us-east-1";
    private static final String NAME = "/aws/reference/secretsmanager/app";
    private static final String CHECKED_ARN = "arn:aws:secretsmanager:us-east-1:000000000000:secret:app-AAAAAA";
    private static final String REPLACEMENT_ARN = "arn:aws:secretsmanager:us-east-1:000000000000:secret:app-BBBBBB";

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();

    @Test
    void aSecretReplacedBetweenTheCheckAndTheReadIsCheckedOnItsOwnArn() {
        SsmService ssmService = mock(SsmService.class);
        IamEnforcementFilter iamEnforcementFilter = mock(IamEnforcementFilter.class);
        Parameter replacement = new Parameter(NAME, "replacement-value", "SecureString");
        replacement.setArn(REPLACEMENT_ARN);
        when(ssmService.secretReferenceArn(NAME, REGION)).thenReturn(CHECKED_ARN);
        when(ssmService.getParameter(NAME, true, REGION)).thenReturn(replacement);
        when(ssmService.getParameters(List.of(NAME), true, REGION)).thenReturn(List.of(replacement));
        doThrow(new AwsException("AccessDenied", "denied", 403)).when(iamEnforcementFilter)
            .authorizeAdditionalResource("auth", "secretsmanager:GetSecretValue", REPLACEMENT_ARN);
        SsmJsonHandler handler = new SsmJsonHandler(ssmService, null, mock(SsmStateManagerService.class),
                objectMapper, iamEnforcementFilter, null, null, null, null, null, null);

        ObjectNode getParameter = objectMapper.createObjectNode().put("Name", NAME).put("WithDecryption", true);
        ObjectNode getParameters = objectMapper.createObjectNode().put("WithDecryption", true);
        getParameters.putArray("Names").add(NAME);

        assertEquals("An error occurred while calling one AWS dependency service.", assertThrows(AwsException.class,
            () -> handler.handle("GetParameter", getParameter, REGION, "auth", null)).getMessage());
        assertEquals("An error occurred while calling one AWS dependency service.", assertThrows(AwsException.class,
            () -> handler.handle("GetParameters", getParameters, REGION, "auth", null)).getMessage());
    }
}
