package io.floci.aws.services.s3;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Set;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/** A PUT or a DELETE that names an object's sub-resource never stores its body as the object nor deletes the object. */
@QuarkusTest
class S3UnservedObjectSubresourceIntegrationTest {

    private static final String BUCKET = "unserved-object-subresources";
    private static final String KEPT = "/" + BUCKET + "/kept.txt";
    private static final String MISSING = "/" + BUCKET + "/missing.txt";
    private static final Set<String> SERVED = Set.of("PUT acl", "PUT annotation", "PUT legal-hold", "PUT retention",
            "PUT tagging", "DELETE annotation", "DELETE tagging");

    @BeforeEach
    void anObject() {
        given().when().put("/" + BUCKET).then().statusCode(200);
        given().body("kept").when().put(KEPT).then().statusCode(200);
    }

    @AfterEach
    void deleteTheBucket() {
        given().when().delete(KEPT);
        given().when().delete(MISSING);
        given().when().delete("/" + BUCKET).then().statusCode(204);
    }

    static Stream<Arguments> unserved() {
        return Stream.of("PUT", "DELETE").flatMap(method -> S3BucketSubresources.ofObjects().names().stream()
                .filter(name -> !SERVED.contains(method + " " + name)).map(name -> Arguments.of(method, name)));
    }

    @ParameterizedTest
    @MethodSource("unserved")
    void anUnservedSubresourceLeavesTheObjectAndMakesNone(String method, String name) {
        boolean defined = !S3BucketSubresources.ofObjects().operations(method, name).isEmpty();
        for (String object : new String[] {KEPT, MISSING}) {
            given().queryParam(name, "").body("other").when().request(method, object)
                    .then().statusCode(defined ? 501 : 405)
                    .body("Error.Code", equalTo(defined ? "NotImplemented" : "MethodNotAllowed"));
        }
        given().when().get(KEPT).then().statusCode(200).body(equalTo("kept"));
        given().when().head(MISSING).then().statusCode(404);
    }

    @Test
    void aRenameKeepsItsSourceAndWhatStandsUnderTheNewKey() {
        given().body("source").when().put(MISSING).then().statusCode(200);
        given().queryParam("renameObject", "").header("x-amz-rename-source", "missing.txt").when().put(KEPT)
                .then().statusCode(501).body("Error.Code", equalTo("NotImplemented"));
        given().when().get(MISSING).then().statusCode(200).body(equalTo("source"));
        given().when().get(KEPT).then().statusCode(200).body(equalTo("kept"));
    }
}
