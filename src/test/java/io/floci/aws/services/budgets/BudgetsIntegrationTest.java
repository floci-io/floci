package io.floci.aws.services.budgets;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
class BudgetsIntegrationTest {
    private static final String TYPE = "application/x-amz-json-1.1";
    private static final String AUTH = "AWS4-HMAC-SHA256 Credential=AKID/20260904/us-east-1/budgets/aws4_request";

    @BeforeAll
    static void configureRestAssured() { RestAssuredJsonUtils.configureAwsContentTypes(); }

    @Test
    void budgetLifecycle() {
        json("AWSBudgetServiceGateway.CreateBudget", "{\"AccountId\":\"000000000000\",\"Budget\":{\"BudgetName\":\"platform\",\"BudgetType\":\"COST\",\"TimeUnit\":\"MONTHLY\",\"BudgetLimit\":{\"Amount\":\"100\",\"Unit\":\"USD\"}}}")
                .statusCode(200);
        json("AWSBudgetServiceGateway.DescribeBudget", "{\"AccountId\":\"000000000000\",\"BudgetName\":\"platform\"}")
                .statusCode(200).body("Budget.BudgetName", equalTo("platform"));
        json("AWSBudgetServiceGateway.CreateNotification", "{\"AccountId\":\"000000000000\",\"BudgetName\":\"platform\",\"Notification\":{\"NotificationType\":\"ACTUAL\",\"ComparisonOperator\":\"GREATER_THAN\",\"Threshold\":80},\"Subscribers\":[{\"SubscriptionType\":\"EMAIL\",\"Address\":\"ops@example.com\"}]}")
                .statusCode(200);
        json("AWSBudgetServiceGateway.DescribeSubscribersForNotification", "{\"AccountId\":\"000000000000\",\"BudgetName\":\"platform\",\"Notification\":{\"NotificationType\":\"ACTUAL\",\"ComparisonOperator\":\"GREATER_THAN\",\"Threshold\":80}}")
                .statusCode(200).body("Subscribers[0].Address", equalTo("ops@example.com"));
    }


    @Test
    void crossAccountRequestsReturnAccessDenied() {
        String foreign = "210987654321";
        String caller = "123456789012";
        jsonAs(caller, "AWSBudgetServiceGateway.DescribeBudget",
                "{\"AccountId\":\"" + foreign + "\",\"BudgetName\":\"foreign\"}")
                .statusCode(400).body("__type", equalTo("AccessDeniedException"));
        jsonAs(caller, "AWSBudgetServiceGateway.ListTagsForResource",
                "{\"ResourceARN\":\"arn:aws:budgets::" + foreign + ":budget/foreign\"}")
                .statusCode(400).body("__type", equalTo("AccessDeniedException"));
    }

    @Test
    void theSpendOfABudgetOfPrincipals() {
        String name = "spend-it-" + UUID.randomUUID();
        json("AWSBudgetServiceGateway.CreateBudget", """
                {"AccountId":"000000000000","Budget":{"BudgetName":"%s","BudgetType":"COST","TimeUnit":"MONTHLY",
                 "BudgetLimit":{"Amount":"25","Unit":"USD"},"Metrics":["PublicOnDemandCost"],
                 "SpendAttributions":["IAM_PRINCIPAL"],
                 "BudgetLimitDimensions":[{"Type":"DIMENSION","Key":"IAM_PRINCIPAL"}]}}""".formatted(name)).statusCode(200);
        try {
            json("AWSBudgetServiceGateway.DescribeBudgetSpend",
                    "{\"AccountId\":\"000000000000\",\"BudgetName\":\"" + name + "\"}")
                    .statusCode(200)
                    .body("BudgetLimit.Amount", equalTo("25"))
                    .body("GroupDefinitions[0].Key", equalTo("IAM_PRINCIPAL"))
                    .body("SpendByGroup.size()", equalTo(0));
            json("AWSBudgetServiceGateway.DescribeBudgetSpendForPrincipal", """
                    {"AccountId":"000000000000","Principal":{"Type":"IAM_PRINCIPAL",
                     "Id":"arn:aws:iam::000000000000:role/builder"}}""")
                    .statusCode(200)
                    .body("SpendByBudget.find { it.BudgetName == '" + name + "' }.Keys[0]",
                            equalTo("arn:aws:iam::000000000000:role/builder"))
                    .body("SpendByBudget.find { it.BudgetName == '" + name + "' }.Spend.Amount", equalTo("0"));
            json("AWSBudgetServiceGateway.DescribeBudgetSpend",
                    "{\"AccountId\":\"000000000000\",\"BudgetName\":\"spend-none\"}")
                    .statusCode(400).body("__type", equalTo("NotFoundException"));
        } finally {
            json("AWSBudgetServiceGateway.DeleteBudget",
                    "{\"AccountId\":\"000000000000\",\"BudgetName\":\"" + name + "\"}").statusCode(200);
        }
    }

    @Test
    void missingBudgetReturnsNotFound() {
        json("AWSBudgetServiceGateway.DescribeBudget", "{\"AccountId\":\"000000000000\",\"BudgetName\":\"missing\"}")
                .statusCode(400).body("__type", equalTo("NotFoundException"));
    }

    private static ValidatableResponse json(String target, String body) {
        return given().contentType(TYPE).header("Authorization", AUTH).header("X-Amz-Target", target).body(body).post("/").then();
    }

    private static ValidatableResponse jsonAs(String accountId, String target, String body) {
        String auth = "AWS4-HMAC-SHA256 Credential=" + accountId + "/20260904/us-east-1/budgets/aws4_request";
        return given().contentType(TYPE).header("Authorization", auth).header("X-Amz-Target", target).body(body).post("/").then();
    }
}
