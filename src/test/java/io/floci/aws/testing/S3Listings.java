package io.floci.aws.testing;

import io.floci.aws.core.common.XmlParser;

import java.util.List;

import static io.restassured.RestAssured.given;

/** S3 listings a {@code @QuarkusTest} reads with unsigned requests to the Floci instance it runs. */
public final class S3Listings {

    private S3Listings() {
    }

    /** The keys under {@code prefix} in {@code bucket}, from the first page of a ListObjectsV2 call. */
    public static List<String> keys(String bucket, String prefix) {
        String listing = given().queryParam("list-type", "2").queryParam("prefix", prefix).get("/" + bucket)
                .then().statusCode(200).extract().asString();
        return XmlParser.extractAll(listing, "Key");
    }
}
