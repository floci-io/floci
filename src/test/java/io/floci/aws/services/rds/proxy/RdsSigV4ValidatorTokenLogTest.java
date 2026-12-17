package io.floci.aws.services.rds.proxy;

import io.floci.aws.core.common.auth.IamAuthTokenAuthorizer;
import io.floci.aws.testutil.IamServiceTestHelper;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A token the URI parser rejects is refused without its contents in the log: the parser's message quotes the whole
 * token, which carries the security token and the signature.
 */
class RdsSigV4ValidatorTokenLogTest {

    private static final String TOKEN_VALUE = "SESSIONTOKENVALUE0123";
    private static final String SIGNATURE = "SIGNATUREVALUE4567";

    @Test
    void aMalformedTokenIsRefusedWithoutItsContentsInTheLog() {
        RdsSigV4Validator validator = new RdsSigV4Validator(
                IamServiceTestHelper.iamServiceWithAccessKey("AKIATEST", "secret"), mock(IamAuthTokenAuthorizer.class));
        RdsProxyBinding binding = new RdsProxyBinding("mydb.abc123.us-east-1.rds.amazonaws.com", 3306, "us-east-1",
                "123456789012", "db-ABCDEFGHIJKL01234", true);
        String token = "mydb.abc123.us-east-1.rds.amazonaws.com:3306/?Action=connect&DBUser=app&X-Amz-Security-Token="
                + TOKEN_VALUE + " broken&X-Amz-Signature=" + SIGNATURE;
        boolean[] accepted = new boolean[1];

        List<String> logged = LogCapture.captureFromThisThread(RdsSigV4Validator.class,
                () -> accepted[0] = validator.validate(token, "app", binding)).stream()
                .map(LogCapture::formatted).toList();

        assertFalse(accepted[0]);
        assertFalse(logged.isEmpty(), "the refusal is logged");
        assertTrue(logged.stream().noneMatch(line -> line.contains(TOKEN_VALUE) || line.contains(SIGNATURE)),
                logged.toString());
    }
}
