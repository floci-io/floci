package io.floci.aws.services.lambda;

import io.floci.aws.services.lambda.model.LambdaUrlConfig;
import io.floci.aws.testing.ValidateSignaturesProfile;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * With signature validation on, a function URL whose auth type is AWS_IAM takes a signature made for Lambda and no
 * other service's, and one whose auth type is NONE passes a signature on to its function whatever service it names.
 * The function is mocked to answer with the event it was given.
 */
@QuarkusTest
@TestProfile(ValidateSignaturesProfile.class)
class LambdaFunctionUrlSignatureIntegrationTest {

    private static final String URL_ID = "signature-url";
    private static final String FUNCTION_ARN = "arn:aws:lambda:us-east-1:000000000000:function:url-signature";

    @TestHTTPResource("/lambda-url/" + URL_ID + "/hello")
    URI url;

    @InjectMock
    LambdaService lambdaService;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anIamUrlTakesOnlyASignatureMadeForLambda(boolean presigned) throws Exception {
        functionUrl("AWS_IAM");

        invoke("lambda", presigned).statusCode(200);
        invoke("execute-api", presigned).statusCode(403)
                .header("x-amzn-ErrorType", "InvalidSignatureException")
                .body(equalTo("{\"message\":\"Credential should be scoped to correct service: 'lambda'. \"}"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aUrlThatAuthenticatesNobodyPassesAnySignatureOn(boolean presigned) throws Exception {
        functionUrl("NONE");

        invoke("execute-api", presigned).statusCode(200).body(containsString("/execute-api/aws4_request"));
    }

    private void functionUrl(String authType) {
        LambdaUrlConfig config = new LambdaUrlConfig();
        config.setAuthType(authType);
        LambdaFunctionUrlFixtures.echoInvocationEvent(lambdaService, URL_ID, FUNCTION_ARN).setUrlConfig(config);
    }

    private ValidatableResponse invoke(String service, boolean presigned) throws Exception {
        AwsRequestSigner signer = AwsRequestSigner.signedAs("test", "test", service);
        return presigned
                ? given().urlEncodingEnabled(false).get(signer.presignedUri("GET", url, Map.of(), new byte[0])).then()
                : given().filter(signer).get(url).then();
    }
}
