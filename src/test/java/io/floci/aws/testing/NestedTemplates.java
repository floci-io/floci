package io.floci.aws.testing;

import static io.restassured.RestAssured.given;

/** Hosts the template of a nested stack in a bucket of its own, for the parent's {@code TemplateURL}. */
public final class NestedTemplates {

    private static final String KEY = "child.json";

    private NestedTemplates() {
    }

    /** Creates {@code bucket}, stores {@code template} in it and returns the template's URL. */
    public static String host(String bucket, String template) {
        given().when().put("/" + bucket).then().statusCode(200);
        given().contentType("application/json").body(template)
                .when().put("/" + bucket + "/" + KEY).then().statusCode(200);
        return "http://localhost/" + bucket + "/" + KEY;
    }

    /** Deletes the template {@link #host} stored in {@code bucket}, and the bucket. */
    public static void delete(String bucket) {
        given().when().delete("/" + bucket + "/" + KEY).then().statusCode(204);
        given().when().delete("/" + bucket).then().statusCode(204);
    }
}
