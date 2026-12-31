package io.floci.aws.services.codebuild;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CodeBuildIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createProject() {
        given()
            .header("X-Amz-Target", "CodeBuild_20161006.CreateProject")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "name": "my-build-project",
                    "description": "Integration test project",
                    "source": {
                        "type": "S3",
                        "location": "my-bucket/source.zip"
                    },
                    "artifacts": {
                        "type": "NO_ARTIFACTS"
                    },
                    "environment": {
                        "type": "LINUX_CONTAINER",
                        "image": "aws/codebuild/standard:7.0",
                        "computeType": "BUILD_GENERAL1_SMALL"
                    },
                    "serviceRole": "arn:aws:iam::000000000000:role/codebuild-role"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("project.name", equalTo("my-build-project"))
            .body("project.description", equalTo("Integration test project"))
            .body("project.arn", containsString("arn:aws:codebuild:"))
            .body("project.arn", containsString(":project/my-build-project"))
            .body("project.serviceRole", equalTo("arn:aws:iam::000000000000:role/codebuild-role"))
            .body("project.timeoutInMinutes", equalTo(60))
            .body("project.projectVisibility", equalTo("PRIVATE"));
    }

    @Test
    @Order(2)
    void createDuplicateProjectFails() {
        given()
            .header("X-Amz-Target", "CodeBuild_20161006.CreateProject")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "name": "my-build-project",
                    "source": {"type": "NO_SOURCE"},
                    "artifacts": {"type": "NO_ARTIFACTS"},
                    "environment": {
                        "type": "LINUX_CONTAINER",
                        "image": "aws/codebuild/standard:7.0",
                        "computeType": "BUILD_GENERAL1_SMALL"
                    },
                    "serviceRole": "arn:aws:iam::000000000000:role/codebuild-role"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ResourceAlreadyExistsException"));
    }

    @Test
    @Order(3)
    void batchGetProjects() {
        given()
            .header("X-Amz-Target", "CodeBuild_20161006.BatchGetProjects")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "names": [
                        "arn:aws:codebuild:us-east-1:000000000000:project/my-build-project",
                        "nonexistent-project"
                    ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("projects", hasSize(1))
            .body("projects[0].name", equalTo("my-build-project"))
            .body("projectsNotFound", hasSize(1))
            .body("projectsNotFound[0]", equalTo("nonexistent-project"));
    }

    @Test
    @Order(4)
    void listProjects() {
        given()
            .header("X-Amz-Target", "CodeBuild_20161006.ListProjects")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("projects", hasItem("my-build-project"));
    }

    @Test
    @Order(5)
    void updateProject() {
        given()
            .header("X-Amz-Target", "CodeBuild_20161006.UpdateProject")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "name": "my-build-project",
                    "description": "Updated description",
                    "timeoutInMinutes": 120
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("project.name", equalTo("my-build-project"))
            .body("project.description", equalTo("Updated description"))
            .body("project.timeoutInMinutes", equalTo(120));
    }

    @Test
    @Order(6)
    void createReportGroup() {
        given()
            .header("X-Amz-Target", "CodeBuild_20161006.CreateReportGroup")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "name": "my-report-group",
                    "type": "TEST",
                    "exportConfig": {
                        "exportConfigType": "NO_EXPORT"
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("reportGroup.name", equalTo("my-report-group"))
            .body("reportGroup.type", equalTo("TEST"))
            .body("reportGroup.arn", containsString(":report-group/my-report-group"))
            .body("reportGroup.status", equalTo("ACTIVE"));
    }

    @Test
    @Order(7)
    void listReportGroups() {
        given()
            .header("X-Amz-Target", "CodeBuild_20161006.ListReportGroups")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("reportGroups", hasSize(greaterThanOrEqualTo(1)));
    }

    @Test
    @Order(8)
    void batchGetReportGroups() {
        // Fetch ARN first
        String arn = given()
            .header("X-Amz-Target", "CodeBuild_20161006.ListReportGroups")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("reportGroups[0]");

        given()
            .header("X-Amz-Target", "CodeBuild_20161006.BatchGetReportGroups")
            .contentType(CONTENT_TYPE)
            .body("{\"reportGroupArns\": [\"" + arn + "\", \"arn:aws:codebuild:us-east-1:000000000000:report-group/nonexistent\"]}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("reportGroups", hasSize(1))
            .body("reportGroupsNotFound", hasSize(1));
    }

    @Test
    @Order(9)
    void importAndListSourceCredentials() {
        given()
            .header("X-Amz-Target", "CodeBuild_20161006.ImportSourceCredentials")
            .contentType(CONTENT_TYPE)
            .body("""
                {
                    "token": "ghp_test_token",
                    "serverType": "GITHUB",
                    "authType": "OAUTH"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("arn", containsString(":token/github-"));

        given()
            .header("X-Amz-Target", "CodeBuild_20161006.ListSourceCredentials")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("sourceCredentialsInfos", hasSize(greaterThanOrEqualTo(1)))
            .body("sourceCredentialsInfos[0].serverType", equalTo("GITHUB"))
            .body("sourceCredentialsInfos[0].authType", equalTo("OAUTH"));
    }

    @Test
    @Order(10)
    void listCuratedEnvironmentImages() {
        given()
            .header("X-Amz-Target", "CodeBuild_20161006.ListCuratedEnvironmentImages")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("platforms", hasSize(greaterThanOrEqualTo(1)))
            .body("platforms[0].platform", notNullValue());
    }

    @Test
    @Order(11)
    void deleteSourceCredentials() {
        String arn = given()
            .header("X-Amz-Target", "CodeBuild_20161006.ListSourceCredentials")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("sourceCredentialsInfos[0].arn");

        given()
            .header("X-Amz-Target", "CodeBuild_20161006.DeleteSourceCredentials")
            .contentType(CONTENT_TYPE)
            .body("{\"arn\": \"" + arn + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("arn", equalTo(arn));
    }

    @Test
    @Order(12)
    void deleteProject() {
        given()
            .header("X-Amz-Target", "CodeBuild_20161006.DeleteProject")
            .contentType(CONTENT_TYPE)
            .body("""
                {"name": "my-build-project"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(13)
    void deleteNonexistentProjectFails() {
        given()
            .header("X-Amz-Target", "CodeBuild_20161006.DeleteProject")
            .contentType(CONTENT_TYPE)
            .body("""
                {"name": "my-build-project"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ResourceNotFoundException"));
    }

    @Test
    @Order(14)
    void listProjectsHonorsSortOptionsOverTheWire() {
        List<String> names = List.of("sort-project-zeta", "sort-project-alpha", "sort-project-mu");
        try {
            for (String name : names) {
                given().header("X-Amz-Target", "CodeBuild_20161006.CreateProject")
                        .contentType(CONTENT_TYPE)
                        .body("""
                                {"name":"%s","source":{"type":"NO_SOURCE"},
                                 "artifacts":{"type":"NO_ARTIFACTS"},
                                 "environment":{"type":"LINUX_CONTAINER","image":"unused",
                                                "computeType":"BUILD_GENERAL1_SMALL"},
                                 "serviceRole":"arn:aws:iam::000000000000:role/codebuild-role"}
                                """.formatted(name))
                        .post("/").then().statusCode(200);
            }
            for (String direction : List.of("ASCENDING", "DESCENDING")) {
                List<String> expected = List.of("sort-project-alpha", "sort-project-mu", "sort-project-zeta");
                if ("DESCENDING".equals(direction)) {
                    expected = expected.reversed();
                }
                List<String> projects = given()
                        .header("X-Amz-Target", "CodeBuild_20161006.ListProjects")
                        .contentType(CONTENT_TYPE)
                        .body("{\"sortBy\":\"NAME\",\"sortOrder\":\"" + direction + "\"}")
                        .post("/").then().statusCode(200)
                        .extract().jsonPath().getList("projects", String.class);
                assertEquals(expected,
                        projects.stream().filter(names::contains).toList());
            }
        } finally {
            for (String name : names) {
                given().header("X-Amz-Target", "CodeBuild_20161006.DeleteProject")
                        .contentType(CONTENT_TYPE).body("{\"name\":\"" + name + "\"}")
                        .post("/");
            }
        }
    }

    @Test
    @Order(15)
    void listProjectsRejectsInvalidSortOptionsOverTheWire() {
        given().header("X-Amz-Target", "CodeBuild_20161006.ListProjects")
                .contentType(CONTENT_TYPE).body("{\"sortOrder\":\"UNKNOWN\"}")
                .post("/").then().statusCode(400)
                .body("__type", containsString("InvalidInputException"));
    }

    /**
     * A privilegedModeOverride with no other environment override still reaches the privilege gate, read as
     * CodeBuild's model types it: text names a boolean in any case, and a number or a structure is refused before it
     * is read.
     */
    @Test
    @Order(16)
    void startBuildRefusesAStandalonePrivilegedModeOverrideByDefault() {
        given().header("X-Amz-Target", "CodeBuild_20161006.CreateProject").contentType(CONTENT_TYPE)
                .body("""
                    {"name": "privileged-override-project", "source": {"type": "NO_SOURCE", "buildspec": "version: 0.2"},
                     "artifacts": {"type": "NO_ARTIFACTS"},
                     "environment": {"type": "LINUX_CONTAINER", "image": "aws/codebuild/standard:7.0",
                                     "computeType": "BUILD_GENERAL1_SMALL"},
                     "serviceRole": "arn:aws:iam::000000000000:role/codebuild-role"}
                    """)
                .post("/").then().statusCode(200);
        try {
            given().header("X-Amz-Target", "CodeBuild_20161006.StartBuild").contentType(CONTENT_TYPE)
                    .body("{\"projectName\": \"privileged-override-project\", \"privilegedModeOverride\": true}")
                    .post("/").then().statusCode(400)
                    .body("__type", containsString("InvalidInputException"))
                    .body("message", containsString("FLOCI_SERVICES_CODEBUILD_ALLOW_PRIVILEGED_CONTAINERS"));
            given().header("X-Amz-Target", "CodeBuild_20161006.StartBuild").contentType(CONTENT_TYPE)
                    .body("{\"projectName\": \"privileged-override-project\", \"privilegedModeOverride\": \"TRUE\"}")
                    .post("/").then().statusCode(400)
                    .body("message", containsString("FLOCI_SERVICES_CODEBUILD_ALLOW_PRIVILEGED_CONTAINERS"));
            given().header("X-Amz-Target", "CodeBuild_20161006.StartBuild").contentType(CONTENT_TYPE)
                    .body("{\"projectName\": \"privileged-override-project\", \"privilegedModeOverride\": 1}")
                    .post("/").then().statusCode(400)
                    .body("__type", containsString("SerializationException"))
                    .body("message", equalTo("NUMBER_VALUE can not be converted to a Boolean"));
            given().header("X-Amz-Target", "CodeBuild_20161006.StartBuild").contentType(CONTENT_TYPE)
                    .body("{\"projectName\": \"privileged-override-project\", \"privilegedModeOverride\": {}}")
                    .post("/").then().statusCode(400)
                    .body("message", equalTo("Start of structure or map found where not expected."));
        } finally {
            given().header("X-Amz-Target", "CodeBuild_20161006.DeleteProject").contentType(CONTENT_TYPE)
                    .body("{\"name\": \"privileged-override-project\"}")
                    .post("/").then().statusCode(200);
        }
    }

    /**
     * An operation CodeBuild's model has and Floci does not serve is answered as unsupported whatever its body holds,
     * before the body is checked against the model: BatchGetBuildBatches with a structure where its list of ids goes.
     */
    @Test
    void anOperationNotServedIsUnsupportedWhateverItsBodyHolds() {
        given().header("X-Amz-Target", "CodeBuild_20161006.BatchGetBuildBatches").contentType(CONTENT_TYPE)
                .body("{\"ids\": {}}")
                .post("/").then().statusCode(400)
                .body("__type", containsString("InvalidAction"))
                .body("message", equalTo("Action BatchGetBuildBatches is not supported"));
    }
}
