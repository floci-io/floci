package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testutil.BedrockApiKeyTokens;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.token.credentials.StaticTokenProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.identity.spi.AwsCredentialsIdentity;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.bedrock.auth.scheme.BedrockAuthSchemeProvider;
import software.amazon.awssdk.services.bedrock.model.BedrockException;
import software.amazon.awssdk.services.bedrock.model.FoundationModelSummary;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Amazon Bedrock API keys under enforcement, as the Amazon Bedrock guide describes them. A short-term key "Inherits
 * permissions from the IAM principal used to generate it" and works only in its Region; a long-term key,
 * a service-specific credential for {@code bedrock.amazonaws.com}, acts as its IAM user. Either needs
 * {@code bedrock:CallWithBearerToken} besides the operation's own action, with {@code bedrock:BearerTokenType} giving
 * the kind of key.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class BedrockApiKeyEnforcementIntegrationTest {

    private static final String ADMIN = "test";
    private static final String LIST_MODELS = statement("Allow", "bedrock:ListFoundationModels", "*");
    private static final String USE_ANY_KEY = statement("Allow", "bedrock:CallWithBearerToken", "*");
    /** Spelled as the Amazon Bedrock guide's example policies spell the key; condition keys match in any case. */
    private static final String USE_LONG_TERM_KEYS = """
            {"Effect":"Allow","Action":"bedrock:CallWithBearerToken","Resource":"*",
             "Condition":{"StringEquals":{"bedrock:bearerTokenType":"LONG_TERM"}}}""";
    private static final String CREDENTIAL = "CreateServiceSpecificCredentialResponse"
            + ".CreateServiceSpecificCredentialResult.ServiceSpecificCredential.";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aShortTermKeyActsAsTheUserWhoseKeySignedItInItsRegion() {
        UserCredentials user = user(LIST_MODELS, USE_ANY_KEY);

        listModels("Bearer " + shortTermKey(user, "us-west-2"))
                .statusCode(200)
                .body(containsString("arn:aws:bedrock:us-west-2::foundation-model/"))
                .body(not(containsString("arn:aws:bedrock:us-east-1::foundation-model/")));
    }

    @Test
    void theSdkCallsWithAShortTermKeyAsItsBearerToken() {
        UserCredentials user = user(LIST_MODELS, USE_ANY_KEY);

        try (BedrockClient bedrock = bearerClient(shortTermKey(user, "us-west-2"))) {
            List<FoundationModelSummary> models = bedrock.listFoundationModels(request -> { }).modelSummaries();

            assertFalse(models.isEmpty());
            assertTrue(models.getFirst().modelArn().startsWith("arn:aws:bedrock:us-west-2::"),
                    models.getFirst().modelArn());
        }
    }

    @Test
    void theSdkReadsTheRefusalOfAKeyThatIsNone() {
        try (BedrockClient bedrock = bearerClient("not-an-api-key")) {
            BedrockException refused = assertThrows(BedrockException.class,
                    () -> bedrock.listFoundationModels(request -> { }));

            assertEquals(403, refused.statusCode());
            assertEquals("UnrecognizedClientException", refused.awsErrorDetails().errorCode());
        }
    }

    @Test
    void aKeyCallsBedrockRuntimeAsWell() {
        // Converse is authorized as bedrock:InvokeModel on the model.
        UserCredentials user = user(statement("Allow", "bedrock:InvokeModel", "*"), USE_ANY_KEY);

        given()
                .header("Authorization", "Bearer " + shortTermKey(user, "us-east-1"))
                .contentType("application/json")
                .body("{\"messages\":[{\"role\":\"user\",\"content\":[{\"text\":\"hi\"}]}]}")
        .when()
                .post("/model/anthropic.claude-3-haiku-20240307-v1:0/converse")
        .then()
                .statusCode(200)
                .body("output.message.role", equalTo("assistant"));
    }

    @Test
    void aLongTermKeyActsAsTheUserItBelongsTo() {
        String userName = userName();
        namedUser(userName, LIST_MODELS, USE_ANY_KEY);

        listModels("Bearer " + longTermKey(userName).secret())
                .statusCode(200)
                .body(containsString("modelSummaries"));
    }

    @Test
    void aLongTermKeyIsServedInTheRegionItsEndpointNames() {
        String userName = userName();
        namedUser(userName, LIST_MODELS, USE_ANY_KEY);
        String secret = longTermKey(userName).secret();

        given().header("Authorization", "Bearer " + secret).header("Host", "bedrock.eu-west-1.amazonaws.com")
        .when().get("/foundation-models")
        .then()
                .statusCode(200)
                .body(containsString("arn:aws:bedrock:eu-west-1::foundation-model/"))
                .body(not(containsString("arn:aws:bedrock:us-east-1::foundation-model/")));
        listModels("Bearer " + secret)
                .statusCode(200)
                .body(containsString("arn:aws:bedrock:us-east-1::foundation-model/"));
    }

    @Test
    void aCallWithAKeyNeedsTheActionControllingTheUseOfKeys() {
        String userName = userName();
        UserCredentials user = namedUser(userName, LIST_MODELS);

        listModels("Bearer " + shortTermKey(user, "us-east-1"))
                .statusCode(403)
                .body(containsString("AccessDeniedException"))
                .body(containsString("bedrock:CallWithBearerToken"));
        listModels("Bearer " + longTermKey(userName).secret())
                .statusCode(403)
                .body(containsString("bedrock:CallWithBearerToken"));
    }

    @Test
    void aKeyOpensOnlyWhatItsUserMay() {
        UserCredentials user = user(USE_ANY_KEY);

        listModels("Bearer " + shortTermKey(user, "us-east-1"))
                .statusCode(403)
                .body(containsString("bedrock:ListFoundationModels"));
    }

    @Test
    void theKindOfKeyIsItsBearerTokenType() {
        String userName = userName();
        UserCredentials user = namedUser(userName, LIST_MODELS, USE_LONG_TERM_KEYS);

        listModels("Bearer " + longTermKey(userName).secret()).statusCode(200);
        listModels("Bearer " + shortTermKey(user, "us-east-1"))
                .statusCode(403)
                .body(containsString("bedrock:CallWithBearerToken"));
    }

    @Test
    void anInactiveLongTermKeyIsRefusedAsAnUnrecognizedClient() {
        String userName = userName();
        namedUser(userName, LIST_MODELS, USE_ANY_KEY);
        LongTermKey key = longTermKey(userName);
        iam("UpdateServiceSpecificCredential").formParam("UserName", userName)
                .formParam("ServiceSpecificCredentialId", key.credentialId()).formParam("Status", "Inactive")
                .post("/").then().statusCode(200);

        listModels("Bearer " + key.secret())
                .statusCode(403)
                .body(containsString("UnrecognizedClientException"));
    }

    @Test
    void anExpiredShortTermKeyIsRefusedAsAnUnrecognizedClient() {
        UserCredentials user = user(LIST_MODELS, USE_ANY_KEY);
        String expired = BedrockApiKeyTokens.shortTermKey(identity(user), "us-east-1", Duration.ofMinutes(5),
                Instant.now().minus(Duration.ofHours(1)));

        listModels("Bearer " + expired)
                .statusCode(403)
                .body(containsString("UnrecognizedClientException"));
    }

    @Test
    void aBearerTokenThatIsNoKeyIsRefusedAsAnUnrecognizedClient() {
        listModels("Bearer not-an-api-key")
                .statusCode(403)
                .body(containsString("UnrecognizedClientException"));
        listModels("Bearer " + BedrockApiKeyTokens.encode("bedrock.amazonaws.com/?Action=CallWithBearerToken"))
                .statusCode(403)
                .body(containsString("UnrecognizedClientException"));
    }

    @Test
    void aLongTermKeysIdSignsNothing() {
        // The id is listed by ListServiceSpecificCredentials; only the secret, sent as a bearer token, is the key.
        String userName = userName();
        namedUser(userName, LIST_MODELS, USE_ANY_KEY);
        String credentialId = longTermKey(userName).credentialId();

        listModels(auth(credentialId, "bedrock"))
                .statusCode(403)
                .body(containsString("UnrecognizedClientException"));
    }

    @Test
    void anUnsignedCallToTheControlPlaneIsRefused() {
        given()
        .when()
                .get("/foundation-models")
        .then()
                .statusCode(403)
                .header("x-amzn-ErrorType", "MissingAuthenticationTokenException")
                .body("message", equalTo("Missing Authentication Token"));
    }

    /** A Bedrock client that authenticates with {@code token} alone, as one given an API key does. */
    private static BedrockClient bearerClient(String token) {
        return BedrockClient.builder()
                .endpointOverride(URI.create("http://localhost:" + baseUri.getPort()))
                .region(Region.US_WEST_2)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .authSchemeProvider(BedrockAuthSchemeProvider.defaultProvider(List.of("httpBearerAuth")))
                .tokenProvider(StaticTokenProvider.create(() -> token))
                .build();
    }

    private ValidatableResponse listModels(String authorization) {
        return given().header("Authorization", authorization).when().get("/foundation-models").then();
    }

    private UserCredentials user(String... statements) {
        return namedUser(userName(), statements);
    }

    private UserCredentials namedUser(String userName, String... statements) {
        UserCredentials user = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ADMIN, "iam"),
                userName);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ADMIN, "iam"), userName, "BedrockKeys",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}");
        return user;
    }

    /** A long-term key: the service-specific credential's id, which IAM lists, and its secret, the key itself. */
    private record LongTermKey(String credentialId, String secret) {
    }

    private LongTermKey longTermKey(String userName) {
        XmlPath created = iam("CreateServiceSpecificCredential").formParam("UserName", userName)
                .formParam("ServiceName", "bedrock.amazonaws.com")
                .post("/").then().statusCode(200).extract().xmlPath();
        String credentialId = created.getString(CREDENTIAL + "ServiceSpecificCredentialId");
        cleanup.register(() -> iam("DeleteServiceSpecificCredential").formParam("UserName", userName)
                .formParam("ServiceSpecificCredentialId", credentialId).post("/"));
        return new LongTermKey(credentialId, created.getString(CREDENTIAL + "ServiceCredentialSecret"));
    }

    private static String shortTermKey(UserCredentials user, String region) {
        return BedrockApiKeyTokens.shortTermKey(identity(user), region);
    }

    private static AwsCredentialsIdentity identity(UserCredentials user) {
        return AwsCredentialsIdentity.create(user.accessKeyId(), user.secretAccessKey());
    }

    private static String userName() {
        return "bedrock-api-key-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static RequestSpecification iam(String action) {
        return given().contentType("application/x-www-form-urlencoded")
                .header("Authorization", auth(ADMIN, "iam"))
                .formParam("Action", action);
    }
}
