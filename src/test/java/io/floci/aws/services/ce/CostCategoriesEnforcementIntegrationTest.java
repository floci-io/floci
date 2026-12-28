package io.floci.aws.services.ce;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;

import static io.floci.aws.testing.CostExplorerRequests.costExplorer;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.putUserPolicy;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CostCategoriesEnforcementIntegrationTest {

    private static final String RULES = "\"RuleVersion\":\"CostCategoryExpression.v1\",\"Rules\":[{\"Value\":\"v\","
            + "\"Rule\":{\"Dimensions\":{\"Key\":\"REGION\",\"Values\":[\"us-east-1\"]}}}]";

    @TestHTTPResource("/")
    static URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    /** The billing guide's policy: only the holder of a role's tag edits a category that carries it. */
    @Test
    void aUserEditsOnlyTheCategoriesCarryingTheTagItsPolicyNames() {
        String account = TestAccounts.randomId();
        String root = auth(account, "ce");
        String mine = create(root, "Mine", "admin");
        String theirs = create(root, "Theirs", "finance");
        String user = uniqueName("cost-categories");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(account, "iam"), user);
        putUserPolicy(endpoint.getPort(), auth(account, "iam"), user, "categories", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ce:UpdateCostCategoryDefinition",
                "Resource":"*","Condition":{"StringEquals":{"aws:ResourceTag/role":"admin"}}},
                {"Effect":"Allow","Action":"ce:DescribeCostCategoryDefinition","Resource":"%s"}]}""".formatted(mine));
        String caller = auth(credentials.accessKeyId(), "ce");

        update(caller, mine).statusCode(200);
        update(caller, theirs).statusCode(400).body("__type", equalTo("AccessDeniedException"));
        costExplorer(caller, "DescribeCostCategoryDefinition", "{\"CostCategoryArn\":\"" + mine + "\"}").statusCode(200);
        costExplorer(caller, "DescribeCostCategoryDefinition", "{\"CostCategoryArn\":\"" + theirs + "\"}").statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
    }

    private String create(String auth, String name, String role) {
        String arn = costExplorer(auth, "CreateCostCategoryDefinition", "{\"Name\":\"" + name + "\"," + RULES
                + ",\"ResourceTags\":[{\"Key\":\"role\",\"Value\":\"" + role + "\"}]}")
                .statusCode(200).extract().path("CostCategoryArn");
        cleanup.register(() -> costExplorer(auth, "DeleteCostCategoryDefinition", "{\"CostCategoryArn\":\"" + arn + "\"}")
                .statusCode(200));
        return arn;
    }

    private static ValidatableResponse update(String auth, String arn) {
        return costExplorer(auth, "UpdateCostCategoryDefinition", "{\"CostCategoryArn\":\"" + arn + "\"," + RULES + "}");
    }
}
