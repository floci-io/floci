package io.floci.aws.services.rds;

import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.RdsRequests.rds;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;

/**
 * An instance created with {@code StorageEncrypted} and no {@code KmsKeyId} is encrypted with the account's AWS
 * managed {@code aws/rds} key, and DescribeDBInstances returns that key's ARN. Without it a caller that reads
 * {@code KmsKeyId} back, such as a module test asserting the instance has a key, sees none on an encrypted instance.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsInstanceDefaultKmsKeyIntegrationTest {

    private static final String ID = "default-kms-key-db";
    private static final String RESULT =
            "DescribeDBInstancesResponse.DescribeDBInstancesResult.DBInstances.DBInstance.";
    private static final String KEY_ARN = "arn:aws:kms:[a-z0-9-]+:\\d{12}:key/[0-9a-f-]+";

    private static RequestSpecification create() {
        return rds("CreateDBInstance")
                .formParam("DBInstanceIdentifier", ID)
                .formParam("Engine", "postgres")
                .formParam("DBInstanceClass", "db.t3.micro")
                .formParam("MasterUsername", "adminuser")
                .formParam("MasterUserPassword", "secret123")
                .formParam("AllocatedStorage", "20");
    }

    private static ValidatableResponse describe() {
        return rds("DescribeDBInstances").formParam("DBInstanceIdentifier", ID)
                .when().post("/").then().statusCode(200);
    }

    @AfterEach
    void cleanUp() {
        rds("DeleteDBInstance").formParam("DBInstanceIdentifier", ID)
                .formParam("SkipFinalSnapshot", "true").when().post("/");
    }

    @Test
    void anEncryptedInstanceCreatedWithoutAKeyReportsTheDefaultRdsKey() {
        create().formParam("StorageEncrypted", "true")
                .when().post("/").then().statusCode(200)
                .body("CreateDBInstanceResponse.CreateDBInstanceResult.DBInstance.KmsKeyId", matchesPattern(KEY_ARN));

        describe()
                .body(RESULT + "StorageEncrypted", equalTo("true"))
                .body(RESULT + "KmsKeyId", matchesPattern(KEY_ARN));
    }

    @Test
    void anInstanceCreatedWithoutEncryptionHasNoKmsKey() {
        create().when().post("/").then().statusCode(200)
                .body(not(containsString("<KmsKeyId>")));

        describe().body(not(containsString("<KmsKeyId>")));
    }
}
