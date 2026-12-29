package io.floci.aws.services.ce;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;

import static io.floci.aws.testing.CostExplorerRequests.costExplorer;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.nullValue;

/** Cost categories and cost allocation tags over HTTP, on the cost of a tagged bucket. */
@QuarkusTest
class CostCategoriesIntegrationTest {

    private static final String S3 = "'Filter':{'Dimensions':{'Key':'SERVICE','Values':['AmazonS3']}}";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = TestAccounts.randomId();
    private final YearMonth month = YearMonth.now(ZoneOffset.UTC);

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aCategoryCategorizesTheCostsOfItsMonths() {
        bucket("data");
        String arn = create("Team",
                "'EffectiveStart':'" + month.minusMonths(1) + "-01T00:00:00Z','DefaultValue':'none'", "data", "'ResourceTags':[{'Key':'owner','Value':'finance'}]");

        ce("DescribeCostCategoryDefinition", "{'CostCategoryArn':'" + arn + "'}").statusCode(200)
                .body("CostCategory.Name", equalTo("Team"))
                .body("CostCategory.RuleVersion", equalTo("CostCategoryExpression.v1"))
                .body("CostCategory.Rules[0].Value", equalTo("data-team"))
                .body("CostCategory.ProcessingStatus[0].Status", equalTo("APPLIED"));
        ce("ListCostCategoryDefinitions", "{}").statusCode(200)
                .body("CostCategoryReferences.CostCategoryArn", equalTo(List.of(arn)))
                .body("CostCategoryReferences[0].NumberOfRules", equalTo(1))
                .body("CostCategoryReferences[0].Values", equalTo(List.of("data-team", "none")));
        ce("ListCostCategoryResourceAssociations", "{'CostCategoryArn':'" + arn + "'}").statusCode(200)
                .body("CostCategoryResourceAssociations", empty());

        // The month before last has no value; the last and the current one do.
        ValidatableResponse costs = ce("GetCostAndUsage", "{'TimePeriod':" + period(2) + ",'Granularity':'MONTHLY',"
                + "'Metrics':['UsageQuantity'],'GroupBy':[{'Type':'COST_CATEGORY','Key':'Team'}]," + S3 + "}")
                .statusCode(200)
                .body("ResultsByTime.Groups.collect { it.Keys.flatten() }",
                        equalTo(List.of(List.of(""), List.of("none", "data-team"), List.of("none", "data-team"))));
        assertThat(Double.parseDouble(costs.extract().path(
                "ResultsByTime[2].Groups.find { it.Keys == ['data-team'] }.Metrics.UsageQuantity.Amount")),
                greaterThan(0.0));
        ce("GetCostCategories", "{'TimePeriod':" + period(2) + "}").statusCode(200)
                .body("CostCategoryNames", equalTo(List.of("Team")))
                .body("CostCategoryValues", nullValue())
                .body("TotalSize", equalTo(1));
        ce("GetCostCategories", "{'TimePeriod':" + period(0) + ",'CostCategoryName':'Team','MaxResults':1,"
                + "'SortBy':[{'Key':'UnblendedCost','SortOrder':'DESCENDING'}]}").statusCode(200)
                .body("CostCategoryValues", equalTo(List.of("data-team")))
                .body("ReturnSize", equalTo(1));
        ce("GetTags", "{'TimePeriod':" + period(0) + ",'TagKey':'team','Filter':{'CostCategories':"
                + "{'Key':'Team','Values':['data-team']}}}").statusCode(200)
                .body("Tags", equalTo(List.of("data")));
        ce("GetTags", "{'TimePeriod':" + period(0) + ",'TagKey':'team','Filter':{'CostCategories':"
                + "{'Key':'Team','MatchOptions':['ABSENT']}}}").statusCode(200).body("Tags", empty());
        ce("GetTags", "{'TimePeriod':" + period(0) + ",'Filter':{'CostCategories':{'Key':'Team'}}}").statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("CostCategories filter requires a Key and Values."));
    }

    @Test
    void aRequestIsRefusedWithoutAnyCostToMatch() {
        for (String operation : List.of("GetTags", "GetCostCategories")) {
            ce(operation, "{'TimePeriod':" + period(0) + ",'Filter':{'Not':{'CostCategories':{'Key':'Team'}}}}")
                    .statusCode(400).body("__type", equalTo("ValidationException"))
                    .body("message", equalTo("CostCategories filter requires a Key and Values."));
        }
        ce("GetDimensionValues", "{'TimePeriod':" + period(0) + ",'Dimension':'SERVICE','Filter':{'And':["
                + "{'Tags':{'Values':['a']}},{'Dimensions':{'Key':'SERVICE','Values':['AmazonS3']}}]}}").statusCode(400)
                .body("message", equalTo("Tags filter requires a Key."));
        ce("GetCostAndUsage", "{'TimePeriod':" + period(0) + ",'Granularity':'MONTHLY','Metrics':['UsageQuantity'],"
                + "'Filter':{'CostCategories':{'Values':['a'],'MatchOptions':['ABSENT']}}}").statusCode(400)
                .body("message", equalTo("CostCategories filter must not specify Values with the ABSENT match option."));
        for (String unsupported : List.of("'SearchString':'a'", "'NextPageToken':'a'")) {
            ce("GetCostCategories", "{'TimePeriod':" + period(0) + "," + unsupported
                    + ",'SortBy':[{'Key':'UnblendedCost'}]}").statusCode(400)
                    .body("__type", equalTo("ValidationException"))
                    .body("message", equalTo("NextPageToken and SearchString are not supported with SortBy."));
        }
    }

    @Test
    void aCategoryIsTaggedUpdatedAndDeleted() {
        String arn = create("Team", "'DefaultValue':'none'", "data", "'ResourceTags':[{'Key':'owner','Value':'a'}]");
        String resource = "{'ResourceArn':'" + arn + "'";
        ce("TagResource", resource + ",'ResourceTags':[{'Key':'stage','Value':'prod'}]}").statusCode(200);
        ce("UntagResource", resource + ",'ResourceTagKeys':['owner']}").statusCode(200);
        ce("ListTagsForResource", resource + "}").statusCode(200)
                .body("ResourceTags.Key", equalTo(List.of("stage")));

        ce("UpdateCostCategoryDefinition", "{'CostCategoryArn':'" + arn + "'," + rules("web") + "}").statusCode(200)
                .body("EffectiveStart", equalTo(month + "-01T00:00:00Z"));
        ce("DescribeCostCategoryDefinition", "{'CostCategoryArn':'" + arn + "'}").statusCode(200)
                .body("CostCategory.Rules[0].Value", equalTo("web-team"))
                .body("CostCategory.DefaultValue", nullValue());
        ce("CreateCostCategoryDefinition", "{'Name':'Team'," + rules("data") + "}").statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("A cost category named 'Team' already exists."));

        ce("DeleteCostCategoryDefinition", "{'CostCategoryArn':'" + arn + "'}").statusCode(200)
                .body("CostCategoryArn", equalTo(arn));
        for (String operation : List.of("DescribeCostCategoryDefinition", "DeleteCostCategoryDefinition",
                "ListCostCategoryResourceAssociations")) {
            ce(operation, "{'CostCategoryArn':'" + arn + "'}").statusCode(400)
                    .body("__type", equalTo("ResourceNotFoundException"));
        }
        ce("ListTagsForResource", resource + "}").statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void aPeriodEndingBeforeItStartsIsRefusedAndAnUnknownCategoryHasNoValues() {
        String start = month + "-01";
        String earlier = month.minusMonths(1) + "-01";
        ce("GetCostCategories", "{'CostCategoryName':'unknown','TimePeriod':{'Start':'" + earlier + "','End':'" + start
                + "'}}").statusCode(200)
                .body("CostCategoryValues", empty()).body("ReturnSize", equalTo(0)).body("TotalSize", equalTo(0));
        ce("GetCostCategories", "{'CostCategoryName':'unknown','TimePeriod':{'Start':'" + start + "','End':'" + earlier
                + "'}}").statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Start date (and hour) should be before end date (and hour)"));
        ce("GetCostCategories", "{'MaxResults':5,'TimePeriod':" + period(0) + "}").statusCode(400)
                .body("message", equalTo("MaxResults can be specified only with SortBy."));
    }

    @Test
    void theKeysOfTaggedResourcesAreAllocationTags() {
        bucket("data");
        ce("ListCostAllocationTags", "{'Status':'Inactive'}").statusCode(200)
                .body("CostAllocationTags.TagKey", equalTo(List.of("team")))
                .body("CostAllocationTags[0].Type", equalTo("UserDefined"));
        ce("UpdateCostAllocationTagsStatus", "{'CostAllocationTagsStatus':[{'TagKey':'team','Status':'Active'},"
                + "{'TagKey':'gone','Status':'Active'}]}").statusCode(200)
                .body("Errors.TagKey", equalTo(List.of("gone")))
                .body("Errors[0].Code", equalTo("404"));
        ce("ListCostAllocationTags", "{'TagKeys':['team']}").statusCode(200)
                .body("CostAllocationTags.Status", equalTo(List.of("Active")));
    }

    private void bucket(String team) {
        String bucket = "/" + uniqueName("cost-categories");
        String auth = EnforcementFixtures.auth(account, "s3");
        given().header("Authorization", auth).put(bucket).then().statusCode(200);
        cleanup.register(() -> given().header("Authorization", auth).delete(bucket).then().statusCode(204));
        given().header("Authorization", auth).contentType("application/xml")
                .body("<Tagging><TagSet><Tag><Key>team</Key><Value>" + team + "</Value></Tag></TagSet></Tagging>")
                .put(bucket + "?tagging").then().statusCode(204);
        given().header("Authorization", auth).body(new byte[1024 * 1024]).put(bucket + "/object")
                .then().statusCode(200);
        cleanup.register(() -> given().header("Authorization", auth).delete(bucket + "/object")
                .then().statusCode(204));
    }

    private String create(String name, String settings, String team, String tags) {
        String arn = ce("CreateCostCategoryDefinition",
                "{'Name':'" + name + "'," + settings + "," + tags + "," + rules(team) + "}")
                .statusCode(200).extract().path("CostCategoryArn");
        cleanup.register(() -> ce("DeleteCostCategoryDefinition", "{'CostCategoryArn':'" + arn + "'}"));
        return arn;
    }

    private static String rules(String team) {
        return "'RuleVersion':'CostCategoryExpression.v1','Rules':[{'Value':'" + team
                + "-team','Rule':{'Tags':{'Key':'team','Values':['" + team + "']}}}]";
    }

    /** From the first day of the month {@code months} before the current one to the end of the current one. */
    private String period(int months) {
        return "{'Start':'" + month.minusMonths(months) + "-01','End':'" + month.plusMonths(1) + "-01'}";
    }

    private ValidatableResponse ce(String operation, String body) {
        return costExplorer(EnforcementFixtures.auth(account, "ce"), operation, body.replace("'", "\""));
    }
}
