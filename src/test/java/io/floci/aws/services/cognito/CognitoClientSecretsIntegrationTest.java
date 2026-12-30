package io.floci.aws.services.cognito;

import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoAction;
import static io.floci.aws.services.cognito.CognitoSecretHashTestHelper.secretHash;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

/** An app client with a secret is served with any secret it has now, and with nothing else. */
@QuarkusTest
class CognitoClientSecretsIntegrationTest {

    private static final String PASSWORD = "Perm1234!";
    private static final String USER = "alice";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String pool;
    private String client;
    /** The secret the client was created with, and its ID. */
    private String first;
    private String firstId;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createTheClient() {
        pool = createPool("\"AutoVerifiedAttributes\":[\"email\"]");
        createTheClientOfThePool();
        createConfirmedUser(USER);
    }

    /** A pool with the members {@code settings} of its request, deleted after the test. */
    private String createPool(String settings) {
        String created = send("CreateUserPool", """
                {"PoolName":"client-secrets",%s}""".formatted(settings)).statusCode(200)
                .extract().path("UserPool.Id");
        cleanup.register(() -> send("DeleteUserPool", "{\"UserPoolId\":\"" + created + "\"}").statusCode(200));
        return created;
    }

    private void createTheClientOfThePool() {
        ValidatableResponse created = send("CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"server","GenerateSecret":true,"ExplicitAuthFlows":
                ["ALLOW_USER_PASSWORD_AUTH","ALLOW_USER_AUTH","ALLOW_REFRESH_TOKEN_AUTH"]}""".formatted(pool))
                .statusCode(200);
        client = created.extract().path("UserPoolClient.ClientId");
        first = created.extract().path("UserPoolClient.ClientSecret");
        firstId = send("ListUserPoolClientSecrets", ofTheClient("")).statusCode(200)
                .extract().path("ClientSecrets[0].ClientSecretId");
    }

    private void createAClientWithoutASecret() {
        client = send("CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"app",
                "ExplicitAuthFlows":["ALLOW_USER_PASSWORD_AUTH","ALLOW_REFRESH_TOKEN_AUTH"]}""".formatted(pool))
                .statusCode(200).extract().path("UserPoolClient.ClientId");
    }

    /** A user who can sign in with {@link #PASSWORD}; returns the username in the user's tokens. */
    private String createConfirmedUser(String signInName) {
        String username = send("AdminCreateUser", """
                {"UserPoolId":"%s","Username":"%s","MessageAction":"SUPPRESS"}""".formatted(pool, signInName))
                .statusCode(200).extract().path("User.Username");
        send("AdminSetUserPassword", """
                {"UserPoolId":"%s","Username":"%s","Password":"%s","Permanent":true}"""
                .formatted(pool, signInName, PASSWORD)).statusCode(200);
        return username;
    }

    @Test
    void aSignInTakesTheHashOfEitherSecretAndNoneOfTheDeletedOne() {
        String second = addSecret();
        signIn(hash(first)).statusCode(200);
        signIn(hash(second)).statusCode(200);

        deleteTheFirstSecret();

        signIn(hash(second)).statusCode(200).body("AuthenticationResult.AccessToken", notNullValue());
        hashRefused(signIn(hash(first)));
        hashMissing(signIn(null));
    }

    @Test
    void aRefreshGrantAndARevocationTakeEitherSecretAndNotTheDeletedOne() {
        String refreshToken = signIn(hash(first)).statusCode(200).extract().path("AuthenticationResult.RefreshToken");
        String second = addSecret();
        refreshGrant(refreshToken, first).statusCode(200);
        refreshGrant(refreshToken, second).statusCode(200);

        deleteTheFirstSecret();

        refreshGrant(refreshToken, second).statusCode(200).body("access_token", notNullValue());
        refreshGrant(refreshToken, first).statusCode(400).body("error", equalTo("invalid_client"));
        refreshGrant(refreshToken, null).statusCode(400).body("error", equalTo("invalid_client"));
        revoke(refreshToken, first).statusCode(403);
        revoke(refreshToken, null).statusCode(403);
        refreshGrant(refreshToken, second).statusCode(200);
        revoke(refreshToken, second).statusCode(200);
        refreshGrant(refreshToken, second).statusCode(400).body("error", equalTo("invalid_grant"));
    }

    @Test
    void anAuthorizationCodeTakesEitherSecretAndNotTheDeletedOne() {
        String second = addSecret();
        redeemUnknownCode(first).body("error", equalTo("invalid_grant"));
        redeemUnknownCode(second).body("error", equalTo("invalid_grant"));

        deleteTheFirstSecret();

        redeemUnknownCode(second).body("error", equalTo("invalid_grant"));
        redeemUnknownCode(first).body("error", equalTo("invalid_client"));
        redeemUnknownCode(null).body("error", equalTo("invalid_client"));
    }

    @Test
    void theClientIsDescribedWithoutASecretOnceItsFirstOneIsDeleted() {
        addSecret();
        describe().body("UserPoolClient.ClientSecret", equalTo(first));

        deleteTheFirstSecret();

        describe().body("UserPoolClient.ClientSecret", nullValue());
    }

    @Test
    void aClientMadeWithoutASecretHasToProveTheOneItWasGiven() {
        client = send("CreateUserPoolClient", """
                {"UserPoolId":"%s","ClientName":"public","ExplicitAuthFlows":["ALLOW_USER_PASSWORD_AUTH",
                "ALLOW_REFRESH_TOKEN_AUTH"]}""".formatted(pool)).statusCode(200)
                .extract().path("UserPoolClient.ClientId");
        signIn(null).statusCode(200);

        String given = addSecret();

        signIn(hash(given)).statusCode(200);
        hashMissing(signIn(null));
    }

    @ParameterizedTest
    @CsvSource({"InitiateAuth,REFRESH_TOKEN_AUTH", "InitiateAuth,REFRESH_TOKEN",
            "AdminInitiateAuth,REFRESH_TOKEN_AUTH", "AdminInitiateAuth,REFRESH_TOKEN"})
    void aTokenRefreshTakesTheHashOfTheUserInTheToken(String operation, String flow) {
        String refreshToken = signIn(hash(first)).statusCode(200).extract().path("AuthenticationResult.RefreshToken");
        hashMissing(refreshAuth(operation, flow, refreshToken, null));
        hashRefused(refreshAuth(operation, flow, refreshToken, secretHash(client, "wrong" + first, USER)));
        hashRefused(refreshAuth(operation, flow, refreshToken, secretHash(client, first, "nobody")));
        refreshAuth(operation, flow, refreshToken, hash(first)).statusCode(200)
                .body("AuthenticationResult.AccessToken", notNullValue());
        String second = addSecret();
        deleteTheFirstSecret();

        hashRefused(refreshAuth(operation, flow, refreshToken, hash(first)));
        hashMissing(refreshAuth(operation, flow, refreshToken, null));
        refreshAuth(operation, flow, refreshToken, hash(second)).statusCode(200);
    }

    @Test
    void aTokenRefreshTakesTheHashOfTheSubWhereUsersSignInWithAnEmailAddress() {
        pool = createPool("\"UsernameAttributes\":[\"email\"]");
        String email = "carol@" + client + ".example";
        createTheClientOfThePool();
        String sub = createConfirmedUser(email);
        String refreshToken = signIn(email, PASSWORD, secretHash(client, first, email)).statusCode(200)
                .extract().path("AuthenticationResult.RefreshToken");

        hashRefused(refreshAuth("InitiateAuth", "REFRESH_TOKEN_AUTH", refreshToken, secretHash(client, first, email)));
        refreshAuth("InitiateAuth", "REFRESH_TOKEN_AUTH", refreshToken, secretHash(client, first, sub))
                .statusCode(200);
    }

    /** The operations an app calls with a username, what each needs besides, and its answer for an unknown user. */
    static Stream<Arguments> operationsOfAUsername() {
        return Stream.of(
                Arguments.of("SignUp", ",\"Password\":\"" + PASSWORD + "\",\"UserAttributes\":[{\"Name\":\"email\","
                        + "\"Value\":\"nobody@shop.example\"}]", null),
                Arguments.of("ConfirmSignUp", ",\"ConfirmationCode\":\"123456\"", "UserNotFoundException"),
                Arguments.of("ResendConfirmationCode", "", "UserNotFoundException"),
                Arguments.of("ForgotPassword", "", "UserNotFoundException"),
                Arguments.of("ConfirmForgotPassword",
                        ",\"ConfirmationCode\":\"123456\",\"Password\":\"" + PASSWORD + "\"", "UserNotFoundException"));
    }

    @ParameterizedTest
    @MethodSource("operationsOfAUsername")
    void theHashIsReadBeforeTheUser(String operation, String more, String unknownUser) {
        hashMissing(send(operation, about("nobody", null, more)));
        hashRefused(send(operation, about("nobody", secretHash(client, "wrong" + first, "nobody"), more)));
        hashRefused(send(operation, about("nobody", hash(first), more)));
        send("AdminGetUser", "{\"UserPoolId\":\"" + pool + "\",\"Username\":\"nobody\"}")
                .statusCode(400).body("__type", equalTo("UserNotFoundException"));

        ValidatableResponse proven = send(operation, about("nobody", secretHash(client, first, "nobody"), more));
        if (unknownUser == null) {
            proven.statusCode(200);
        } else {
            proven.statusCode(400).body("__type", equalTo(unknownUser));
        }
    }

    @ParameterizedTest
    @MethodSource("operationsOfAUsername")
    void theFormOfAHashIsCheckedBeforeTheClientsSecret(String operation, String more, String unknownUser) {
        theFormOfAHashIsChecked(operation, more);

        createAClientWithoutASecret();

        theFormOfAHashIsChecked(operation, more);
    }

    private void theFormOfAHashIsChecked(String operation, String more) {
        String tooShort = "Value at 'secretHash' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 1";
        String tooLong = "Value at 'secretHash' failed to satisfy constraint: "
                + "Member must have length less than or equal to 128";
        String notBase64 = "Value at 'secretHash' failed to satisfy constraint: "
                + "Member must satisfy regular expression pattern: [\\w+=/]+";
        refused(send(operation, about("nobody", "", more)), "InvalidParameterException",
                "2 validation errors detected: " + tooShort + "; " + notBase64);
        refused(send(operation, about("nobody", "a".repeat(129), more)), "InvalidParameterException",
                "1 validation error detected: " + tooLong);
        refused(send(operation, about("nobody", "Hq3-uX0/eVb7+Lw9Ta==", more)), "InvalidParameterException",
                "1 validation error detected: " + notBase64);
    }

    @ParameterizedTest
    @MethodSource("operationsOfAUsername")
    void aClientWithoutASecretTakesNoHash(String operation, String more, String unknownUser) {
        createAClientWithoutASecret();

        hashNotNeeded(send(operation, about("nobody", secretHash(client, first, "nobody"), more)));
    }

    @Test
    void aSignInThroughAClientWithoutASecretTakesNoHash() {
        createAClientWithoutASecret();

        hashNotNeeded(signIn(hash(first)));
        String refreshToken = signIn(null).statusCode(200).extract().path("AuthenticationResult.RefreshToken");
        for (String operation : List.of("InitiateAuth", "AdminInitiateAuth")) {
            hashNotNeeded(refreshAuth(operation, "REFRESH_TOKEN_AUTH", refreshToken, hash(first)));
            refreshAuth(operation, "REFRESH_TOKEN_AUTH", refreshToken, null).statusCode(200);
        }
    }

    @Test
    void aChallengeAnswerThroughAClientWithoutASecretTakesNoHash() {
        createAClientWithoutASecret();
        send("AdminSetUserPassword", """
                {"UserPoolId":"%s","Username":"%s","Password":"%s","Permanent":false}"""
                .formatted(pool, USER, PASSWORD)).statusCode(200);
        String session = signIn(null).statusCode(200).body("ChallengeName", equalTo("NEW_PASSWORD_REQUIRED"))
                .extract().path("Session");

        hashNotNeeded(answerWithANewPassword(session, hash(first)));
        answerWithANewPassword(session, null).statusCode(200)
                .body("AuthenticationResult.AccessToken", notNullValue());
    }

    @Test
    void anEmailedCodeAnsweredWithoutTheHashStillSignsInWithIt() {
        pool = createPool("""
                "Policies":{"SignInPolicy":{"AllowedFirstAuthFactors":["PASSWORD","EMAIL_OTP"]}}""");
        createTheClientOfThePool();
        String email = "dora@" + client + ".example";
        send("AdminCreateUser", """
                {"UserPoolId":"%s","Username":"%s","MessageAction":"SUPPRESS","UserAttributes":[
                {"Name":"email","Value":"%s"},{"Name":"email_verified","Value":"true"}]}"""
                .formatted(pool, USER, email)).statusCode(200);
        String session = send("InitiateAuth", """
                {"AuthFlow":"USER_AUTH","ClientId":"%s","AuthParameters":{"USERNAME":"%s",
                "PREFERRED_CHALLENGE":"EMAIL_OTP","SECRET_HASH":"%s"}}""".formatted(client, USER, hash(first)))
                .statusCode(200).body("ChallengeName", equalTo("EMAIL_OTP")).extract().path("Session");
        String code = CognitoCodes.latestMailedSignInCode(email);

        hashMissing(answerWithTheCode(session, code, null));
        hashRefused(answerWithTheCode(session, code, hash("wrong" + first)));
        answerWithTheCode(session, code, hash(first)).statusCode(200)
                .body("AuthenticationResult.AccessToken", notNullValue());
    }

    @Test
    void aUserSignsUpAndResetsThePasswordThroughAClientThatProvesItsSecret() {
        String user = "bob@" + client + ".example";
        String hash = secretHash(client, first, user);
        send("SignUp", about(user, hash, ",\"Password\":\"" + PASSWORD
                + "\",\"UserAttributes\":[{\"Name\":\"email\",\"Value\":\"" + user + "\"}]")).statusCode(200);
        send("ResendConfirmationCode", about(user, hash, "")).statusCode(200);
        String confirmation = ",\"ConfirmationCode\":\"" + CognitoCodes.latestMailedCode(user) + "\"";
        hashMissing(send("ConfirmSignUp", about(user, null, confirmation)));
        send("ConfirmSignUp", about(user, hash, confirmation)).statusCode(200);

        send("ForgotPassword", about(user, hash, "")).statusCode(200);
        String reset = ",\"ConfirmationCode\":\"" + CognitoCodes.latestMailedCode(user) + "\",\"Password\":\"Changed1234!\"";
        hashMissing(send("ConfirmForgotPassword", about(user, null, reset)));
        send("ConfirmForgotPassword", about(user, hash, reset)).statusCode(200);
        signIn(user, "Changed1234!", hash).statusCode(200);
    }

    private String about(String username, String hash, String more) {
        return "{\"ClientId\":\"" + client + "\",\"Username\":\"" + username + "\""
                + member("SecretHash", hash) + more + "}";
    }

    private String addSecret() {
        return send("AddUserPoolClientSecret", ofTheClient("")).statusCode(200)
                .extract().path("ClientSecretDescriptor.ClientSecretValue");
    }

    private void deleteTheFirstSecret() {
        send("DeleteUserPoolClientSecret", ofTheClient(",\"ClientSecretId\":\"" + firstId + "\"")).statusCode(200);
    }

    private String ofTheClient(String more) {
        return "{\"UserPoolId\":\"" + pool + "\",\"ClientId\":\"" + client + "\"" + more + "}";
    }

    private String hash(String secret) {
        return secretHash(client, secret, USER);
    }

    private ValidatableResponse signIn(String hash) {
        return signIn(USER, PASSWORD, hash);
    }

    private ValidatableResponse signIn(String username, String password, String hash) {
        return send("InitiateAuth", """
                {"AuthFlow":"USER_PASSWORD_AUTH","ClientId":"%s",
                "AuthParameters":{"USERNAME":"%s","PASSWORD":"%s"%s}}"""
                .formatted(client, username, password, member("SECRET_HASH", hash)));
    }

    private ValidatableResponse refreshAuth(String operation, String flow, String refreshToken, String hash) {
        return send(operation, """
                {"UserPoolId":"%s","ClientId":"%s","AuthFlow":"%s","AuthParameters":{"REFRESH_TOKEN":"%s"%s}}"""
                .formatted(pool, client, flow, refreshToken, member("SECRET_HASH", hash)));
    }

    private ValidatableResponse answerWithANewPassword(String session, String hash) {
        return send("RespondToAuthChallenge", """
                {"ClientId":"%s","ChallengeName":"NEW_PASSWORD_REQUIRED","Session":"%s",
                "ChallengeResponses":{"USERNAME":"%s","NEW_PASSWORD":"Changed1234!"%s}}"""
                .formatted(client, session, USER, member("SECRET_HASH", hash)));
    }

    private ValidatableResponse answerWithTheCode(String session, String code, String hash) {
        return send("RespondToAuthChallenge", """
                {"ClientId":"%s","ChallengeName":"EMAIL_OTP","Session":"%s",
                "ChallengeResponses":{"USERNAME":"%s","EMAIL_OTP_CODE":"%s"%s}}"""
                .formatted(client, session, USER, code, member("SECRET_HASH", hash)));
    }

    private ValidatableResponse describe() {
        return send("DescribeUserPoolClient", ofTheClient("")).statusCode(200);
    }

    private ValidatableResponse revoke(String refreshToken, String secret) {
        return send("RevokeToken", """
                {"ClientId":"%s","Token":"%s"%s}""".formatted(client, refreshToken, member("ClientSecret", secret)));
    }

    private ValidatableResponse refreshGrant(String refreshToken, String secret) {
        return grant("refresh_token", secret, Map.of("refresh_token", refreshToken));
    }

    /** Redeems a code that does not exist, which is said only to a request that proves the client's secret. */
    private ValidatableResponse redeemUnknownCode(String secret) {
        return grant("authorization_code", secret, Map.of("code", "unknown", "redirect_uri", "https://app.test/"))
                .statusCode(400);
    }

    private ValidatableResponse grant(String type, String secret, Map<String, String> parameters) {
        return given().formParam("grant_type", type).formParam("client_id", client).formParams(parameters)
                .formParam("client_secret", secret == null ? "" : secret)
                .when().post("/cognito-idp/oauth2/token").then();
    }

    private void hashMissing(ValidatableResponse response) {
        refused(response, "NotAuthorizedException",
                "Client " + client + " is configured with secret but SECRET_HASH was not received");
    }

    private void hashRefused(ValidatableResponse response) {
        refused(response, "NotAuthorizedException", "Unable to verify secret hash for client " + client);
    }

    private void hashNotNeeded(ValidatableResponse response) {
        refused(response, "InvalidParameterException",
                "App client " + client + " is not configured for secret but secret hash was received");
    }

    private static void refused(ValidatableResponse response, String code, String message) {
        response.statusCode(400).body("__type", equalTo(code)).body("message", equalTo(message));
    }

    private static String member(String name, String value) {
        return value == null ? "" : ",\"" + name + "\":\"" + value + "\"";
    }

    private static ValidatableResponse send(String operation, String body) {
        return cognitoAction(operation, body).then();
    }
}
