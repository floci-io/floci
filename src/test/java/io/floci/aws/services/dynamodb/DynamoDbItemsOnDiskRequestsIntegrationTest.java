package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.DynamoDbItemsOnDiskFeaturesIntegrationTest.FilesProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/** {@link DynamoDbBlockEngineIntegrationTest} with the items in files. */
@QuarkusTest
@TestProfile(FilesProfile.class)
class DynamoDbItemsOnDiskRequestsIntegrationTest extends DynamoDbBlockEngineIntegrationTest {

    /** Runs first: another test looks for its table in the first 100, and the classes with this profile leave more. */
    @Test
    @Order(Integer.MIN_VALUE)
    void aResetRemovesTheTablesOfOtherClasses() {
        given().when().post("/_floci/state/reset").then().statusCode(200);
        ddb("ListTables", "{}").statusCode(200).body("TableNames", equalTo(List.of()));
    }
}
