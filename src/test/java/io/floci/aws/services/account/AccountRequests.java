package io.floci.aws.services.account;

import io.floci.aws.testing.EnforcementFixtures;
import io.restassured.response.ValidatableResponse;

import static io.restassured.RestAssured.given;

/** Requests sent as a given account to Account Management and to SNS's SMS inspection endpoint, for the tests. */
final class AccountRequests {

    private AccountRequests() {
    }

    static ValidatableResponse account(String caller, String path, String body) {
        return given().contentType("application/json")
                .header("Authorization", EnforcementFixtures.auth(caller, "account"))
                .body(body).post(path).then();
    }

    /** The SMS an account sent to a number, read from {@code GET /_aws/sns} signed as that account. */
    static ValidatableResponse textedMessages(String account, String phoneNumber) {
        return given().header("Authorization", EnforcementFixtures.auth(account, "sns"))
                .queryParam("phone", phoneNumber).get("/_aws/sns").then().statusCode(200);
    }
}
