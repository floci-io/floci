package io.floci.aws.services.cognito;

import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;

import java.util.UUID;

import static io.floci.aws.services.cognito.CognitoRestAssuredUtils.cognitoJson;
import static io.restassured.RestAssured.given;

/** Pools, app clients and domains for the tests of what the hosted sign-in and sign-up pages show and refuse. */
final class CognitoHostedPageFixtures {

    /** Settings of a client the hosted pages serve. */
    static final String CODE_CLIENT = ",\"AllowedOAuthFlowsUserPoolClient\":true,"
            + "\"AllowedOAuthFlows\":[\"code\"],\"AllowedOAuthScopes\":[\"openid\"],"
            + "\"SupportedIdentityProviders\":[\"COGNITO\"],"
            + "\"CallbackURLs\":[\"https://app.example.test/callback\"]";

    private CognitoHostedPageFixtures() {
    }

    /** @param settings further members of the request, each after a comma */
    static String createPool(String settings) throws Exception {
        return cognitoJson("CreateUserPool", "{\"PoolName\":\"HostedPagePool\"" + settings + "}")
                .path("UserPool").path("Id").asString();
    }

    /** @param settings further members of the request, each after a comma */
    static String createClient(String poolId, String settings) throws Exception {
        return cognitoJson("CreateUserPoolClient",
                "{\"UserPoolId\":\"" + poolId + "\",\"ClientName\":\"app\"" + settings + "}")
                .path("UserPoolClient").path("ClientId").asString();
    }

    static void createDomain(String poolId, int managedLoginVersion) throws Exception {
        cognitoJson("CreateUserPoolDomain", """
                {"UserPoolId":"%s","Domain":"d-%s","ManagedLoginVersion":%d}
                """.formatted(poolId, UUID.randomUUID(), managedLoginVersion));
    }

    /** A hosted page for {@code clientId}, on the custom domain {@code host} and in {@code lang} when given. */
    static Response page(String host, String path, String clientId, String lang) {
        RequestSpecification request = given().redirects().follow(false)
                .queryParam("response_type", "code").queryParam("client_id", clientId)
                .queryParam("redirect_uri", "https://app.example.test/callback").queryParam("scope", "openid");
        if (host != null) {
            request.header("Host", host);
        }
        if (lang != null) {
            request.queryParam("lang", lang);
        }
        return request.when().get(path);
    }
}
