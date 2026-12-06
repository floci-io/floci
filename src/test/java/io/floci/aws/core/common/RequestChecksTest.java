package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A JSON request is checked as the enforcement filter checks the same request made directly. */
class RequestChecksTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String APPLICATION = "arn:aws:emr-serverless:us-east-1:000000000000:/applications/a";

    private static List<RequestChecks.Check> checks(String operation, String body) throws Exception {
        return RequestChecks.of(operation, MAPPER.readTree(body), "aws", "us-east-1", "000000000000", null);
    }

    @Test
    void anOperationIsCheckedOnTheResourcesItsRequestNames() throws Exception {
        assertEquals(List.of(new RequestChecks.Check("emr-serverless:StartApplication", APPLICATION, Map.of())),
                checks("emr-serverless:StartApplication", "{\"applicationId\":\"a\"}"));
        assertEquals(List.of(new RequestChecks.Check("emr-serverless:CreateApplication", "*", Map.of())),
                checks("emr-serverless:CreateApplication", "{}"));
    }

    /** A request naming none of the resources its operation acts on is checked on {@code *}, as the filter does. */
    @Test
    void aRequestNamingNoneOfItsResourcesIsCheckedOnAnyResource() throws Exception {
        assertEquals(List.of(new RequestChecks.Check("emr-serverless:StartApplication", "*", Map.of())),
                checks("emr-serverless:StartApplication", "{}"));
    }

    @Test
    void aJobRunsRoleAndTagsAreCheckedBesideItsAction() throws Exception {
        String role = "arn:aws:iam::000000000000:role/job";
        Map<String, List<String>> tagged = Map.of("aws:RequestTag/team", List.of("data"), "aws:TagKeys", List.of("team"));
        assertEquals(List.of(new RequestChecks.Check("emr-serverless:StartJobRun", APPLICATION, tagged),
                        new RequestChecks.Check("iam:PassRole", role,
                                Map.of("iam:PassedToService", List.of("emr-serverless.amazonaws.com"))),
                        new RequestChecks.Check("emr-serverless:TagResource", APPLICATION, tagged)),
                checks("emr-serverless:StartJobRun",
                        "{\"applicationId\":\"a\",\"executionRoleArn\":\"" + role + "\",\"tags\":{\"team\":\"data\"}}"));
    }

    /**
     * A create whose tags need several tagging actions is checked for each with the tags, on the resource the page
     * granting them names, as the Aurora User Guide has for a data group: "To add tags when you create a data group,
     * grant rds:AddTagsToResource and rds:AddTagsToDataGroup on *". The create itself is checked on its cluster.
     */
    @Test
    void aCreateWhoseTagsNeedSeveralTaggingActionsIsCheckedForEach() throws Exception {
        Map<String, List<String>> tagged = Map.of("aws:RequestTag/team", List.of("data"), "aws:TagKeys", List.of("team"));
        List<RequestChecks.Check> checks = checks("rds:CreateDataGroup", "{\"DBClusterIdentifier\":\"c\","
                + "\"DataGroupIdentifier\":\"g\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"data\"}]}");
        assertEquals(List.of("rds:CreateDataGroup", "rds:AddTagsToDataGroup", "rds:AddTagsToResource"),
                checks.stream().map(RequestChecks.Check::action).distinct().toList());
        assertEquals(List.of(tagged), checks.stream().map(RequestChecks.Check::context).distinct().toList());
        assertEquals(List.of("arn:aws:rds:us-east-1:000000000000:cluster:c"), checks.stream()
                .filter(check -> check.action().equals("rds:CreateDataGroup")).map(RequestChecks.Check::resource)
                .toList());
        assertEquals(List.of("*", "*"), checks.stream().filter(check -> !check.action().equals("rds:CreateDataGroup"))
                .map(RequestChecks.Check::resource).toList());
    }

    /**
     * An option group's role is read from a body as from a request of its own: the value of each option's
     * {@code IAM_ROLE_ARN} setting, and not that of a setting of another name beside it.
     */
    @Test
    void anOptionGroupPassesTheRoleItsIamRoleSettingHoldsFromABody() throws Exception {
        String role = "arn:aws:iam::000000000000:role/r";
        assertEquals(List.of(role), checks("rds:ModifyOptionGroup", "{\"OptionGroupName\":\"g\",\"OptionsToInclude\":[{"
                + "\"OptionName\":\"SQLSERVER_AUDIT\",\"OptionSettings\":[{\"Name\":\"S3_BUCKET_ARN\","
                + "\"Value\":\"arn:aws:iam::000000000000:role/bucket\"},{\"Name\":\"IAM_ROLE_ARN\",\"Value\":\"" + role
                + "\"}]}]}").stream().filter(check -> check.action().equals("iam:PassRole"))
                .map(RequestChecks.Check::resource).toList());
    }

    /**
     * A create whose tags need either of two tagging actions is refused rather than misread, since no list of checks
     * that must all pass says either: CreateLogGroup's API reference has "you must have either the logs:TagResource or
     * logs:TagLogGroup permission". One carrying no tags needs neither.
     */
    @Test
    void aCreateWhoseTagsNeedEitherOfTwoTaggingActionsIsNotReadFromABody() throws Exception {
        assertThrows(IllegalArgumentException.class,
                () -> checks("logs:CreateLogGroup", "{\"logGroupName\":\"g\",\"tags\":{\"team\":\"data\"}}"));
        assertEquals(List.of("logs:CreateLogGroup"), checks("logs:CreateLogGroup", "{\"logGroupName\":\"g\"}").stream()
                .map(RequestChecks.Check::action).toList());
    }

    /** An operation the request-resource table does not read needs nothing here. */
    @Test
    void anOperationTheTableDoesNotReadNeedsNothing() throws Exception {
        JsonNode body = MAPPER.readTree("{}");
        assertEquals(List.of(), RequestChecks.of("nothing:DoesIt", body, "aws", "us-east-1", "000000000000", null));
    }
}
