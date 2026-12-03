package io.floci.aws.services.configservice;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class ConfigurationAggregatorIntegrationTest {

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static Response call(String action, String body) {
        return given()
            .header("X-Amz-Target", "StarlingDoveService." + action)
            .contentType("application/x-amz-json-1.1")
            .body(body)
        .when()
            .post("/");
    }

    private static final String ACCOUNTS = """
            [{"AccountIds": ["111122223333"], "AllAwsRegions": true}]""";

    @Test
    void putDescribeUpdateInPlaceTagsAndDelete() throws Exception {
        String name = "agg-lifecycle";
        String arn = call("PutConfigurationAggregator", """
            {"ConfigurationAggregatorName": "%s", "AccountAggregationSources": %s,
             "Tags": [{"Key": "env", "Value": "prod"}]}""".formatted(name, ACCOUNTS))
            .then().statusCode(200)
            .body("ConfigurationAggregator.ConfigurationAggregatorName", equalTo(name))
            .body("ConfigurationAggregator.ConfigurationAggregatorArn",
                    matchesPattern("arn:aws:config:[a-z0-9-]+:\\d{12}:config-aggregator/config-aggregator-[a-z0-9]+"))
            .body("ConfigurationAggregator.AccountAggregationSources[0].AccountIds[0]", equalTo("111122223333"))
            .body("ConfigurationAggregator.AccountAggregationSources[0].AllAwsRegions", equalTo(true))
            .body("ConfigurationAggregator.CreationTime", notNullValue())
            .extract().path("ConfigurationAggregator.ConfigurationAggregatorArn");

        call("DescribeConfigurationAggregators", "{\"ConfigurationAggregatorNames\": [\"" + name + "\"]}")
            .then().statusCode(200)
            .body("ConfigurationAggregators", hasSize(1))
            .body("ConfigurationAggregators[0].ConfigurationAggregatorArn", equalTo(arn));

        call("ListTagsForResource", "{\"ResourceArn\": \"" + arn + "\"}")
            .then().statusCode(200)
            .body("Tags", hasSize(1))
            .body("Tags[0].Key", equalTo("env"));
        call("TagResource", "{\"ResourceArn\": \"" + arn + "\", \"Tags\": [{\"Key\": \"k2\", \"Value\": \"v2\"}]}")
            .then().statusCode(200);
        call("UntagResource", "{\"ResourceArn\": \"" + arn + "\", \"TagKeys\": [\"env\"]}").then().statusCode(200);
        call("ListTagsForResource", "{\"ResourceArn\": \"" + arn + "\"}")
            .then().body("Tags", hasSize(1)).body("Tags[0].Key", equalTo("k2"));

        // update in place: same ARN, new body
        call("PutConfigurationAggregator", """
            {"ConfigurationAggregatorName": "%s",
             "OrganizationAggregationSource": {"RoleArn": "arn:aws:iam::000000000000:role/r", "AllAwsRegions": true}}"""
            .formatted(name))
            .then().statusCode(200)
            .body("ConfigurationAggregator.ConfigurationAggregatorArn", equalTo(arn))
            .body("ConfigurationAggregator.LastUpdatedTime", notNullValue());
        call("DescribeConfigurationAggregators", "{}")
            .then().body("ConfigurationAggregators.findAll { it.ConfigurationAggregatorName == '" + name + "' }",
                    hasSize(1))
            .body("ConfigurationAggregators.find { it.ConfigurationAggregatorName == '" + name
                    + "' }.OrganizationAggregationSource.RoleArn", equalTo("arn:aws:iam::000000000000:role/r"))
            .body("ConfigurationAggregators.find { it.ConfigurationAggregatorName == '" + name
                    + "' }.AccountAggregationSources", nullValue());

        call("DeleteConfigurationAggregator", "{\"ConfigurationAggregatorName\": \"" + name + "\"}")
            .then().statusCode(200);
        call("DescribeConfigurationAggregators", "{\"ConfigurationAggregatorNames\": [\"" + name + "\"]}")
            .then().statusCode(400).body("__type", equalTo("NoSuchConfigurationAggregatorException"));
        call("ListTagsForResource", "{\"ResourceArn\": \"" + arn + "\"}")
            .then().statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void deleteUnknownIsNotFound() {
        call("DeleteConfigurationAggregator", "{\"ConfigurationAggregatorName\": \"nope\"}")
            .then().statusCode(400).body("__type", equalTo("NoSuchConfigurationAggregatorException"));
    }

    @Test
    void rejectsInvalidSources() {
        String org = "{\"RoleArn\": \"arn:aws:iam::000000000000:role/r\"}";
        String both = "The configuration aggregator cannot be created because your request contains both the "
                + "AccountAggregationSource and the OrganizationAggregationSource. Include only one aggregation "
                + "source and try again.";
        String neither = "The configuration aggregator cannot be created because your request is missing both the "
                + "AccountAggregationSource and the OrganizationAggregationSource. Include one aggregation "
                + "source and try again.";
        String bothRegionForms = "Your configuration aggregator contains a list of regions and also specifies the "
                + "use of all regions. You must choose one of these options.";
        String noRegions = "Your request does not specify any regions. Select AWS Config-supported regions and "
                + "try again.";
        String[][] rejected = {
            {"{\"ConfigurationAggregatorName\": \"v1\"}", neither},
            {"{\"ConfigurationAggregatorName\": \"v2\", \"AccountAggregationSources\": " + ACCOUNTS
                    + ", \"OrganizationAggregationSource\": " + org + "}", both},
            {"{\"ConfigurationAggregatorName\": \"v6\", \"AccountAggregationSources\": "
                    + "[{\"AccountIds\": [\"111122223333\"], \"AllAwsRegions\": true, \"AwsRegions\": [\"us-east-1\"]}]}",
                    bothRegionForms},
            {"{\"ConfigurationAggregatorName\": \"v7\", \"AccountAggregationSources\": "
                    + "[{\"AccountIds\": [\"111122223333\"]}]}", noRegions},
            {"{\"ConfigurationAggregatorName\": \"v8\", \"OrganizationAggregationSource\": "
                    + "{\"RoleArn\": \"arn:aws:iam::000000000000:role/r\", \"AllAwsRegions\": true, "
                    + "\"AwsRegions\": [\"us-east-1\"]}}", bothRegionForms},
            {"{\"ConfigurationAggregatorName\": \"v9\", \"OrganizationAggregationSource\": " + org + "}",
                    noRegions},
        };
        for (String[] c : rejected) {
            call("PutConfigurationAggregator", c[0]).then().statusCode(400)
                .body("__type", equalTo("InvalidParameterValueException"))
                .body("message", equalTo(c[1]));
        }
        call("PutConfigurationAggregator", "{\"ConfigurationAggregatorName\": \"v10\", "
                + "\"AccountAggregationSources\": " + ACCOUNTS + ", \"AggregatorFilters\": {}}")
            .then().statusCode(400).body("__type", equalTo("InvalidParameterValueException"));
        // Constraints the Config model states on the shapes are ConfigRequestShapes' ValidationException.
        String[] badShape = {
            "{\"ConfigurationAggregatorName\": \"v3\", \"AccountAggregationSources\": [{\"AccountIds\": [\"12\"]}]}",
            "{\"ConfigurationAggregatorName\": \"bad name!\", \"AccountAggregationSources\": " + ACCOUNTS + "}",
            "{\"ConfigurationAggregatorName\": \"v5\", \"OrganizationAggregationSource\": {}}",
        };
        for (String body : badShape) {
            call("PutConfigurationAggregator", body).then().statusCode(400)
                .body("__type", equalTo("ValidationException"));
        }
        call("DescribeConfigurationAggregators", "{}")
            .then().body("ConfigurationAggregators.ConfigurationAggregatorName", not(hasItem("v1")));
    }

    @Test
    void describeLimitOutOfRangeIsInvalidLimit() {
        call("DescribeConfigurationAggregators", "{\"Limit\": 101}").then().statusCode(400)
            .body("__type", equalTo("InvalidLimitException"));
    }

    @Test
    void aggregatorFiltersAreEchoedOnPutAndDescribe() {
        String filters = "{\"ResourceType\": {\"Type\": \"INCLUDE\", \"Value\": [\"AWS::EC2::Instance\"]}}";
        call("PutConfigurationAggregator", "{\"ConfigurationAggregatorName\": \"agg-filters\", "
                + "\"AccountAggregationSources\": " + ACCOUNTS + ", \"AggregatorFilters\": " + filters + "}")
            .then().statusCode(200)
            .body("ConfigurationAggregator.AggregatorFilters.ResourceType.Type", equalTo("INCLUDE"));
        call("DescribeConfigurationAggregators", "{\"ConfigurationAggregatorNames\": [\"agg-filters\"]}")
            .then().body("ConfigurationAggregators[0].AggregatorFilters.ResourceType.Value[0]",
                equalTo("AWS::EC2::Instance"));
    }

    @Test
    void describeDefaultPageSizeIsOneHundred() {
        int total = 105;
        for (int i = 0; i < total; i++) {
            call("PutConfigurationAggregator", "{\"ConfigurationAggregatorName\": \"agg-page-" + i + "\", "
                    + "\"AccountAggregationSources\": " + ACCOUNTS + "}").then().statusCode(200);
        }
        Response first = call("DescribeConfigurationAggregators", "{}");
        first.then().body("ConfigurationAggregators.size()", equalTo(100)).body("NextToken", notNullValue());
        Response second = call("DescribeConfigurationAggregators",
                "{\"NextToken\": \"" + first.path("NextToken") + "\"}");
        second.then().body("NextToken", nullValue());

        List<String> names = new ArrayList<>(first.<List<String>>path("ConfigurationAggregators.ConfigurationAggregatorName"));
        names.addAll(second.<List<String>>path("ConfigurationAggregators.ConfigurationAggregatorName"));
        assertEquals(names.size(), new HashSet<>(names).size());
        for (int i = 0; i < total; i++) {
            assertTrue(names.contains("agg-page-" + i));
        }
    }
}
