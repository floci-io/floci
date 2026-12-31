package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The refusals AWS answered in the checks of aws/aws-emulator-evaluation-suite. */
class AmplifyGen3RequestShapesTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            ListPlanViolations | {} | Value null at 'targetPlan' failed to satisfy constraint: Member must not be null
            ListPlanViolations | {"TargetPlan":"FREE"} | Value 'FREE' at 'targetPlan' failed to satisfy constraint: \
            Member must satisfy enum value set: [PRO, BASIC]
            DeleteEnvironmentVariables | {"AppName":"a","EnvironmentName":"e","Keys":["1a"]} | Value '[1a]' at 'keys' \
            failed to satisfy constraint: Member must satisfy constraint: [Member must have length less than or equal \
            to 128, Member must have length greater than or equal to 1, Member must satisfy regular expression \
            pattern: [a-zA-Z]([a-zA-Z0-9_])*]
            CreateApp | {"AppName":"a","DefaultEnvironmentsConfiguration":[{"EnvironmentType":"PRODUCTION",\
            "EnvironmentPermissionsConfig":{"ExecutionRoleArn":"arn:aws:iam::000000000000:role/r"}}]} | Value \
            '[DefaultEnvironmentConfiguration(environmentType=PRODUCTION, \
            environmentPermissionsConfig=EnvironmentPermissionsConfigRequest(\
            executionRoleArn=arn:aws:iam::000000000000:role/r, permissionMode=null), environmentNetworkConfig=null, \
            backend=null)]' at 'defaultEnvironmentsConfiguration' failed to satisfy constraint: Member must have \
            length greater than or equal to 2
            """, quoteCharacter = '`')
    void requestIsRefusedInTheWordsOfAws(String operation, String request, String violation) {
        AwsException refused = assertThrows(AwsException.class,
                () -> AmplifyGen3RequestShapes.check(operation, new ObjectMapper().readTree(request)));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("1 validation error detected: " + violation, refused.getMessage());
    }
}
