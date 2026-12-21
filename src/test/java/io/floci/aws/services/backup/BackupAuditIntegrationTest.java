package io.floci.aws.services.backup;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.backup.BackupClient;
import software.amazon.awssdk.services.backup.model.ControlInputParameter;
import software.amazon.awssdk.services.backup.model.ControlScope;
import software.amazon.awssdk.services.backup.model.CreateFrameworkResponse;
import software.amazon.awssdk.services.backup.model.CreateReportPlanResponse;
import software.amazon.awssdk.services.backup.model.DescribeFrameworkResponse;
import software.amazon.awssdk.services.backup.model.FrameworkControl;
import software.amazon.awssdk.services.backup.model.ListFrameworksResponse;
import software.amazon.awssdk.services.backup.model.ReportDeliveryChannel;
import software.amazon.awssdk.services.backup.model.ReportPlan;
import software.amazon.awssdk.services.backup.model.ReportSetting;
import software.amazon.awssdk.services.backup.model.ResourceNotFoundException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class BackupAuditIntegrationTest {

    private static final String ACCOUNT = "741677900031";
    private static final String REGION = "eu-west-2";
    private static final String AUTH = "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20261219/" + REGION
            + "/backup/aws4_request";
    private static final String BUCKET = "audit-reports";
    private static final String CHANNEL = "\"ReportDeliveryChannel\":{\"S3BucketName\":\"" + BUCKET + "\"}";
    private static final String JOB = "\"ReportSetting\":{\"ReportTemplate\":\"BACKUP_JOB_REPORT\"}";

    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private final List<String> frameworks = new ArrayList<>();
    private final List<String> reportPlans = new ArrayList<>();
    private BackupClient client;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void openClient() {
        client = AwsTestClients.create(BackupClient.builder(), ACCOUNT, Region.of(REGION));
    }

    @AfterEach
    void cleanUp() {
        try {
            for (String name : frameworks) {
                request().delete("/audit/frameworks/" + name);
            }
            for (String name : reportPlans) {
                request().delete("/audit/report-plans/" + name);
            }
        } finally {
            client.close();
        }
    }

    // ── SDK lifecycles ─────────────────────────────────────────────────────────

    @Test
    void sdkCreatesDescribesListsUpdatesTagsAndDeletesAFramework() {
        String name = framework("lifecycle");
        FrameworkControl retention = FrameworkControl.builder()
                .controlName("BACKUP_PLAN_MIN_FREQUENCY_AND_MIN_RETENTION_CHECK")
                .controlInputParameters(parameter("requiredRetentionDays", "35"),
                        parameter("requiredFrequencyUnit", "hours"), parameter("requiredFrequencyValue", "24"))
                .controlScope(ControlScope.builder().tags(Map.of("team", "a")).build())
                .build();
        CreateFrameworkResponse created = client.createFramework(r -> r.frameworkName(name)
                .frameworkDescription("first").frameworkControls(retention)
                .frameworkTags(Map.of("env", "test")).idempotencyToken(UUID.randomUUID().toString()));
        assertEquals(name, created.frameworkName());
        assertTrue(created.frameworkArn().startsWith("arn:aws:backup:" + REGION + ":" + ACCOUNT + ":framework:"
                + name + "-"), created.frameworkArn());

        DescribeFrameworkResponse described = client.describeFramework(r -> r.frameworkName(name));
        assertEquals("COMPLETED", described.deploymentStatus());
        assertEquals("ACTIVE", described.frameworkStatus());
        assertEquals("first", described.frameworkDescription());
        assertNotNull(described.creationTime());
        assertNull(described.idempotencyToken());
        assertEquals(List.of(retention), described.frameworkControls());

        assertTrue(client.listFrameworks(r -> { }).frameworks().stream()
                .anyMatch(f -> f.frameworkName().equals(name) && f.numberOfControls() == 1
                        && "COMPLETED".equals(f.deploymentStatus())));

        FrameworkControl encrypted = FrameworkControl.builder().controlName("BACKUP_RECOVERY_POINT_ENCRYPTED").build();
        client.updateFramework(r -> r.frameworkName(name).frameworkDescription("second").frameworkControls(encrypted));
        DescribeFrameworkResponse updated = client.describeFramework(r -> r.frameworkName(name));
        assertEquals("second", updated.frameworkDescription());
        assertEquals("BACKUP_RECOVERY_POINT_ENCRYPTED", updated.frameworkControls().getFirst().controlName());

        String arn = created.frameworkArn();
        assertEquals(Map.of("env", "test"), client.listTags(r -> r.resourceArn(arn)).tags());
        client.tagResource(r -> r.resourceArn(arn).tags(Map.of("added", "yes")));
        client.untagResource(r -> r.resourceArn(arn).tagKeyList("env"));
        assertEquals(Map.of("added", "yes"), client.listTags(r -> r.resourceArn(arn)).tags());

        client.deleteFramework(r -> r.frameworkName(name));
        frameworks.remove(name);
        ResourceNotFoundException gone = assertThrows(ResourceNotFoundException.class,
                () -> client.describeFramework(r -> r.frameworkName(name)));
        assertEquals("Framework " + name + " not found in account " + ACCOUNT + ".", gone.awsErrorDetails().errorMessage());
        assertThrows(ResourceNotFoundException.class, () -> client.listTags(r -> r.resourceArn(arn)));
    }

    @Test
    void sdkCreatesDescribesListsUpdatesTagsAndDeletesAReportPlan() {
        String name = reportPlan("lifecycle");
        CreateReportPlanResponse created = client.createReportPlan(r -> r.reportPlanName(name)
                .reportPlanDescription("first")
                .reportDeliveryChannel(ReportDeliveryChannel.builder().s3BucketName(BUCKET).s3KeyPrefix("p").build())
                .reportSetting(ReportSetting.builder().reportTemplate("BACKUP_JOB_REPORT").build())
                .reportPlanTags(Map.of("env", "test")).idempotencyToken(UUID.randomUUID().toString()));
        assertEquals(name, created.reportPlanName());
        assertNotNull(created.creationTime());
        assertTrue(created.reportPlanArn().startsWith("arn:aws:backup:" + REGION + ":" + ACCOUNT + ":report-plan:"
                + name + "-"), created.reportPlanArn());

        ReportPlan described = client.describeReportPlan(r -> r.reportPlanName(name)).reportPlan();
        assertEquals("COMPLETED", described.deploymentStatus());
        assertEquals(List.of("CSV"), described.reportDeliveryChannel().formats());
        assertEquals("p", described.reportDeliveryChannel().s3KeyPrefix());
        assertEquals("BACKUP_JOB_REPORT", described.reportSetting().reportTemplate());
        assertEquals(0, described.reportSetting().numberOfFrameworks());
        assertNull(described.lastAttemptedExecutionTime());

        assertTrue(client.listReportPlans(r -> { }).reportPlans().stream().anyMatch(p -> p.reportPlanName().equals(name)));

        client.updateReportPlan(r -> r.reportPlanName(name)
                .reportDeliveryChannel(ReportDeliveryChannel.builder().s3BucketName(BUCKET).formats("JSON")
                        .build()));
        ReportPlan updated = client.describeReportPlan(r -> r.reportPlanName(name)).reportPlan();
        assertEquals("first", updated.reportPlanDescription());
        assertEquals(List.of("JSON"), updated.reportDeliveryChannel().formats());
        assertNull(updated.reportDeliveryChannel().s3KeyPrefix());

        String arn = created.reportPlanArn();
        assertEquals(Map.of("env", "test"), client.listTags(r -> r.resourceArn(arn)).tags());
        client.tagResource(r -> r.resourceArn(arn).tags(Map.of("added", "yes")));
        client.untagResource(r -> r.resourceArn(arn).tagKeyList("env"));
        assertEquals(Map.of("added", "yes"), client.listTags(r -> r.resourceArn(arn)).tags());

        client.deleteReportPlan(r -> r.reportPlanName(name));
        reportPlans.remove(name);
        assertThrows(ResourceNotFoundException.class, () -> client.describeReportPlan(r -> r.reportPlanName(name)));
    }

    @Test
    void sdkPagesFrameworks() {
        framework("page_a");
        framework("page_b");
        for (String name : frameworks) {
            createFramework(name, "{\"ControlName\":\"BACKUP_RESOURCES_PROTECTED_BY_CROSS_REGION\","
                    + "\"ControlScope\":{\"Tags\":{\"name\":\"" + name + "\"}}}");
        }
        List<String> seen = new ArrayList<>();
        String token = null;
        do {
            String next = token;
            ListFrameworksResponse page = client.listFrameworks(r -> r.maxResults(1).nextToken(next));
            assertTrue(page.frameworks().size() <= 1);
            page.frameworks().forEach(f -> seen.add(f.frameworkName()));
            token = page.nextToken();
        } while (token != null);
        assertTrue(seen.containsAll(frameworks), seen.toString());
        assertEquals(seen.stream().sorted().toList(), seen);
    }

    // ── Wire shapes ────────────────────────────────────────────────────────────

    @Test
    void describeFrameworkAnswersTheControlsAsSentWithAwsNulls() {
        String name = framework("shape");
        createFramework(name, "{\"ControlName\":\"BACKUP_RECOVERY_POINT_ENCRYPTED\"},"
                + "{\"ControlName\":\"BACKUP_RECOVERY_POINT_MINIMUM_RETENTION_CHECK\",\"ControlScope\":{\"Tags\":{\"k\":\"v\"}}},"
                + "{\"ControlName\":\"BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN\"}");

        JsonPath body = request().get("/audit/frameworks/" + name).then().statusCode(200).extract().jsonPath();
        assertEquals("COMPLETED", body.getString("DeploymentStatus"));
        assertEquals("ACTIVE", body.getString("FrameworkStatus"));
        Map<String, Object> top = body.getMap("");
        assertTrue(top.containsKey("IdempotencyToken") && top.get("IdempotencyToken") == null, top.toString());
        assertTrue(top.containsKey("FrameworkDescription") && top.get("FrameworkDescription") == null);
        assertInstanceOf(Number.class, body.get("CreationTime"));
        assertEquals(List.of(), body.getList("FrameworkControls[0].ControlInputParameters"));
        Map<String, Object> first = body.getMap("FrameworkControls[0]");
        assertTrue(first.containsKey("ControlScope") && first.get("ControlScope") == null, first.toString());
        Map<String, Object> scope = body.getMap("FrameworkControls[1].ControlScope");
        assertEquals(3, scope.size());
        assertNull(scope.get("ComplianceResourceIds"));
        assertNull(scope.get("ComplianceResourceTypes"));
        assertEquals(Map.of("k", "v"), scope.get("Tags"));
        assertEquals(List.of("RDS", "S3", "Aurora", "EFS", "EC2", "Storage Gateway", "EBS", "DynamoDB", "FSx",
                "VirtualMachine"), body.getList("FrameworkControls[2].ControlScope.ComplianceResourceTypes"));

        JsonPath list = request().get("/audit/frameworks").then().statusCode(200).extract().jsonPath();
        assertTrue(list.getMap("").containsKey("NextToken"));
        assertEquals(3, list.getInt("Frameworks.find { it.FrameworkName == '" + name + "' }.NumberOfControls"));
    }

    @Test
    void reportPlanDescribeAnswersEmptyListsWhereListAnswersNull() {
        String name = reportPlan("shape");
        request().body("{\"ReportPlanName\":\"" + name + "\",\"ReportDeliveryChannel\":{\"S3BucketName\":\"" + BUCKET
                        + "\"},\"ReportSetting\":{\"ReportTemplate\":\"RESOURCE_COMPLIANCE_REPORT\",\"FrameworkArns\":["
                        + "\"arn:aws:backup:" + REGION + ":" + ACCOUNT + ":framework:any-1\"],\"Regions\":[\"us-east-1\"]}}")
                .post("/audit/report-plans")
                .then().statusCode(200)
                .body("ReportPlanName", equalTo(name))
                .body("CreationTime", notNullValue());

        JsonPath described = request().get("/audit/report-plans/" + name).then().statusCode(200).extract().jsonPath();
        assertEquals(List.of(), described.getList("ReportPlan.ReportSetting.Accounts"));
        assertEquals(List.of(), described.getList("ReportPlan.ReportSetting.OrganizationUnits"));
        assertEquals(List.of("us-east-1"), described.getList("ReportPlan.ReportSetting.Regions"));
        assertEquals(1, described.getInt("ReportPlan.ReportSetting.NumberOfFrameworks"));
        Map<String, Object> channel = described.getMap("ReportPlan.ReportDeliveryChannel");
        assertTrue(channel.containsKey("S3KeyPrefix") && channel.get("S3KeyPrefix") == null, channel.toString());
        Map<String, Object> plan = described.getMap("ReportPlan");
        assertTrue(plan.containsKey("LastAttemptedExecutionTime") && plan.get("LastAttemptedExecutionTime") == null);
        assertTrue(plan.containsKey("LastSuccessfulExecutionTime") && plan.get("LastSuccessfulExecutionTime") == null);
        assertTrue(plan.containsKey("ReportPlanDescription") && plan.get("ReportPlanDescription") == null);
        assertEquals(Map.of("ReportFrequencyHours", 24, "ReportStartHour", 0), described.getMap("ReportPlan.ReportTiming"));

        JsonPath list = request().get("/audit/report-plans").then().statusCode(200).extract().jsonPath();
        Map<String, Object> setting = list.getMap("ReportPlans.find { it.ReportPlanName == '" + name + "' }.ReportSetting");
        for (String member : List.of("Accounts", "FrameworkArns", "OrganizationUnits", "Regions")) {
            assertTrue(setting.containsKey(member) && setting.get(member) == null, setting.toString());
        }
        assertEquals(1, setting.get("NumberOfFrameworks"));
        assertTrue(list.getMap("").containsKey("NextToken"));
    }

    @Test
    void deleteAndUntagAnswer200WithNoBody() {
        String name = framework("delete");
        String arn = createFramework(name, "{\"ControlName\":\"BACKUP_RECOVERY_POINT_ENCRYPTED\"}");

        request().body("{\"TagKeyList\":[\"absent\"]}").post("/untag/" + arn).then().statusCode(200).body(emptyString());
        request().delete("/audit/frameworks/" + name).then().statusCode(200).body(emptyString());
        frameworks.remove(name);
    }

    // ── Errors ─────────────────────────────────────────────────────────────────

    @Test
    void errorsCarryTheErrorTypeHeaderAndAwsBody() {
        Response missing = request().get("/audit/frameworks/nope_" + suffix);
        missing.then().statusCode(400).header("X-Amzn-Errortype", "ResourceNotFoundException");
        Map<String, Object> body = missing.jsonPath().getMap("");
        assertEquals(List.of("Code", "Context", "Message", "Type"), List.copyOf(body.keySet()));
        assertNull(body.get("Code"));
        assertNull(body.get("Context"));
        assertNull(body.get("Type"));
        assertEquals("Framework nope_" + suffix + " not found in account " + ACCOUNT + ".", body.get("Message"));

        String name = reportPlan("dup");
        String create = reportPlanBody(name, JOB);
        request().body(create).post("/audit/report-plans").then().statusCode(200);
        Response duplicate = request().body(create).post("/audit/report-plans");
        duplicate.then().statusCode(400).header("X-Amzn-Errortype", "AlreadyExistsException");
        Map<String, Object> exists = duplicate.jsonPath().getMap("");
        assertEquals(List.of("Arn", "Code", "Context", "CreatorRequestId", "Message", "Type"),
                List.copyOf(exists.keySet()));
        assertEquals("Report plan with name " + name + " already exists in account " + ACCOUNT + " .",
                exists.get("Message"));
    }

    @Test
    void taggingAnArnThatNamesNothingAnswersCannotFindResource() {
        for (String type : List.of("framework", "report-plan")) {
            String arn = "arn:aws:backup:" + REGION + ":" + ACCOUNT + ":" + type
                    + ":nope-00000000-0000-0000-0000-000000000000";
            for (Response response : List.of(request().get("/tags/" + arn + "/"),
                    request().body("{\"Tags\":{\"k\":\"v\"}}").post("/tags/" + arn),
                    request().body("{\"TagKeyList\":[\"k\"]}").post("/untag/" + arn))) {
                response.then().statusCode(400)
                        .header("X-Amzn-Errortype", "ResourceNotFoundException")
                        .body("Code", equalTo("ERROR_2902"))
                        .body("Message", equalTo("Cannot find resource"));
            }
        }
    }

    @Test
    void secondFrameworkWithTheSameControlsIsRefused() {
        String first = framework("twin_a");
        String second = framework("twin_b");
        String controls = "{\"ControlName\":\"BACKUP_RESOURCES_PROTECTED_BY_CROSS_ACCOUNT\","
                + "\"ControlScope\":{\"Tags\":{\"twin\":\"" + suffix + "\"}}}";
        createFramework(first, controls);

        request().body("{\"FrameworkName\":\"" + second + "\",\"FrameworkControls\":[" + controls + "]}")
                .post("/audit/frameworks")
                .then().statusCode(400)
                .header("X-Amzn-Errortype", "AlreadyExistsException")
                .body("Message", equalTo("A framework with these controls and configurations already exists in this"
                        + " account " + ACCOUNT + ". To create new framework " + second
                        + ", change the number or scope of the controls."));
    }

    @Test
    void reportPlanTemplateCannotChange() {
        String name = reportPlan("template");
        request().body(reportPlanBody(name, JOB)).post("/audit/report-plans").then().statusCode(200);

        request().body("{\"ReportSetting\":{\"ReportTemplate\":\"RESTORE_JOB_REPORT\"}}")
                .put("/audit/report-plans/" + name)
                .then().statusCode(400)
                .header("X-Amzn-Errortype", "InvalidParameterValueException")
                .body("Message", equalTo("A report plan template cannot be updated"));
    }

    @Test
    void listsRefuseABadPageSizeOrToken() {
        request().get("/audit/frameworks?MaxResults=0").then().statusCode(400)
                .header("X-Amzn-Errortype", "ValidationException");
        request().get("/audit/report-plans?MaxResults=0").then().statusCode(400)
                .header("X-Amzn-Errortype", "InvalidParameterValueException")
                .body("Message", equalTo("Invalid max results 0. Max results must be between 1 and 1,000"
                        + " (inclusive). Choose a valid max results."));
        for (String path : List.of("/audit/frameworks", "/audit/report-plans")) {
            request().get(path + "?NextToken=garbage").then().statusCode(400)
                    .header("X-Amzn-Errortype", "InvalidParameterValueException")
                    .body("Message", equalTo("Malformed Next Token"));
        }
    }

    static Stream<Arguments> refusals() {
        String channel = CHANNEL;
        String job = JOB;
        // Rows that leave out or empty a member build the body by hand; the rest go through reportPlanBody.
        String fwArn = "arn:aws:backup:" + REGION + ":" + ACCOUNT + ":framework:x-1";
        return Stream.of(
                Arguments.of("/audit/frameworks", "{\"FrameworkControls\":[{\"ControlName\":\"BACKUP_RECOVERY_POINT_ENCRYPTED\"}]}",
                        "MissingParameterValueException", "A framework name is required."),
                Arguments.of("/audit/frameworks", "{\"FrameworkName\":\"1bad\",\"FrameworkControls\":[{\"ControlName\":\"BACKUP_RECOVERY_POINT_ENCRYPTED\"}]}",
                        "InvalidParameterValueException", "Invalid framework name 1bad. Framework names must be between"
                                + " 1 and 256 characters, start with a letter (A-Z and a-z), and consist only of letters,"
                                + " numbers (0-9), and underscores (_). Type a valid framework name."),
                Arguments.of("/audit/frameworks", "{\"FrameworkName\":\"none\"}",
                        "MissingParameterValueException", "A framework must have at least one control. Create a control."),
                Arguments.of("/audit/frameworks", "{\"FrameworkName\":\"none\",\"FrameworkControls\":[]}",
                        "MissingParameterValueException", "A framework must have at least one control. Create a control."),
                Arguments.of("/audit/frameworks", "{\"FrameworkName\":\"none\",\"FrameworkControls\":[{\"ControlName\":\"NOT_A_CONTROL\"}]}",
                        "InvalidParameterValueException", "You can't create the framework control NOT_A_CONTROL because it is unsupported."),
                Arguments.of("/audit/frameworks", "{\"FrameworkName\":\"none\",\"FrameworkControls\":[{\"ControlName\":\"BACKUP_RECOVERY_POINT_ENCRYPTED\","
                                + "\"ControlInputParameters\":[{\"ParameterName\":\"nope\",\"ParameterValue\":\"1\"}]}]}",
                        "InvalidParameterValueException", "Parameter name-value pair must be either both empty or both"
                                + " non-empty in control BACKUP_RECOVERY_POINT_ENCRYPTED."),
                Arguments.of("/audit/frameworks", "{\"FrameworkName\":\"none\",\"FrameworkControls\":[{\"ControlName\":\"BACKUP_RECOVERY_POINT_MINIMUM_RETENTION_CHECK\","
                                + "\"ControlInputParameters\":[{\"ParameterName\":\"requiredRetentionDays\",\"ParameterValue\":\"\"}]}]}",
                        "InvalidParameterValueException", "Parameter requiredRetentionDays in control"
                                + " BACKUP_RECOVERY_POINT_MINIMUM_RETENTION_CHECK must be an integer."),
                Arguments.of("/audit/frameworks", "{\"FrameworkName\":\"none\",\"FrameworkControls\":[{\"ControlName\":\"RESOURCES_IN_LOGICALLY_AIR_GAPPED_VAULT\"}]}",
                        "InvalidParameterValueException", "Invalid control scope null. The control scope must include one"
                                + " or more resource types with or without a single tag key/value pair, or a combination of"
                                + " one resource type and one resource ID. Choose a valid control scope."),
                Arguments.of("/audit/report-plans", "{" + channel + "," + job + "}",
                        "MissingParameterValueException", "A report plan name is required."),
                Arguments.of("/audit/report-plans", reportPlanBody("bad-name", job),
                        "InvalidParameterValueException", "Invalid report plan name bad-name. Report plan names must be"
                                + " between 1 and 256 characters, start with a letter (A-Z and a-z), and consist only of"
                                + " letters, numbers (0-9), and underscores (_). Type a valid report plan name."),
                Arguments.of("/audit/report-plans", "{\"ReportPlanName\":\"p\"," + job + "}",
                        "MissingParameterValueException", "A report delivery channel is required."),
                Arguments.of("/audit/report-plans", "{\"ReportPlanName\":\"p\"," + channel + "}",
                        "MissingParameterValueException", "A report setting is required."),
                Arguments.of("/audit/report-plans", reportPlanBody("p", "\"ReportSetting\":{}"),
                        "MissingParameterValueException", "A report template is required."),
                Arguments.of("/audit/report-plans", "{\"ReportPlanName\":\"p\",\"ReportDeliveryChannel\":{}," + job + "}",
                        "MissingParameterValueException", "An S3 bucket name is required."),
                Arguments.of("/audit/report-plans", reportPlanBody("p", "\"ReportSetting\":{\"ReportTemplate\":\"NOPE\"}"),
                        "InvalidParameterValueException", "Invalid report template NOPE. Supported report templates are"
                                + " RESOURCE_COMPLIANCE_REPORT, CONTROL_COMPLIANCE_REPORT, BACKUP_JOB_REPORT, COPY_JOB_REPORT,"
                                + " RESTORE_JOB_REPORT, RECOVERY_POINTS_REPORT, SCAN_JOB_REPORT. Type a valid report template."),
                Arguments.of("/audit/report-plans", "{\"ReportPlanName\":\"p\",\"ReportDeliveryChannel\":{\"S3BucketName\":\"b\",\"Formats\":[\"XML\"]}," + job + "}",
                        "InvalidParameterValueException", "Invalid delivery format XML. Choose one or both of the valid formats, JSON and/or CSV."),
                Arguments.of("/audit/report-plans", reportPlanBody("p", "\"ReportSetting\":{\"ReportTemplate\":\"BACKUP_JOB_REPORT\",\"Regions\":[\"mars-1\"]}"),
                        "InvalidParameterValueException", "Invalid parameter Regions in this request."),
                Arguments.of("/audit/report-plans", reportPlanBody("p", "\"ReportSetting\":{\"ReportTemplate\":\"BACKUP_JOB_REPORT\",\"Regions\":[\"*\",\"" + REGION + "\"]}"),
                        "InvalidParameterValueException", "Invalid parameter Regions in this request."),
                Arguments.of("/audit/frameworks", "{\"FrameworkName\":\"none\",\"FrameworkControls\":[{\"ControlName\":\"BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN\","
                                + "\"ControlScope\":{\"ComplianceResourceTypes\":[\"NOPE\"]}}]}",
                        "InvalidParameterValueException", "Invalid compliance resource type NOPE in control"
                                + " BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN."),
                Arguments.of("/audit/frameworks", "{\"FrameworkName\":\"none\",\"FrameworkControls\":[{\"ControlName\":\"RESOURCES_IN_LOGICALLY_AIR_GAPPED_VAULT\","
                                + "\"ControlScope\":{}}]}",
                        "InvalidParameterValueException", "Invalid control scope ControlScope(complianceResourceIds=null,"
                                + " complianceResourceTypes=null, tags=null). The control scope must include one or more"
                                + " resource types with or without a single tag key/value pair, or a combination of one"
                                + " resource type and one resource ID. Choose a valid control scope."),
                Arguments.of("/audit/report-plans", reportPlanBody("p", "\"ReportSetting\":{\"ReportTemplate\":\"CONTROL_COMPLIANCE_REPORT\"}"),
                        "InvalidParameterValueException", "A collection of framework ARNs is required."),
                Arguments.of("/audit/report-plans", reportPlanBody("p", "\"ReportSetting\":{\"ReportTemplate\":\"RESOURCE_COMPLIANCE_REPORT\",\"FrameworkArns\":[\"not-an-arn\"]}"),
                        "InvalidParameterValueException", "Invalid framework ARN not-an-arn. Make sure framework ARN is valid and try again."),
                Arguments.of("/audit/report-plans", reportPlanBody("p", "\"ReportSetting\":{\"ReportTemplate\":\"BACKUP_JOB_REPORT\",\"FrameworkArns\":[\"" + fwArn + "\"]}"),
                        "InvalidParameterValueException", "Invalid report coverage [" + fwArn + "] for selected template"
                                + " BACKUP_JOB_REPORT. Remove it and try again."));
    }

    @ParameterizedTest
    @MethodSource("refusals")
    void createRefusalsAreWordedAsAwsWordsThem(String path, String body, String type, String message) {
        request().body(body).post(path)
                .then().statusCode(400)
                .header("X-Amzn-Errortype", type)
                .body("Message", equalTo(message))
                .body("Code", nullValue());
    }

    /**
     * A member of the wrong JSON type is refused before anything is validated, as AWS's REST JSON deserializer refused
     * each of these: a number or a boolean is never stored as a string, and a scalar list is never read as an empty
     * one.
     */
    @ParameterizedTest
    @MethodSource("wronglyTyped")
    void wronglyTypedMembersAreRefusedAsAwsDeserializesThem(String method, String path, String body, String message) {
        request().body(body).request(method, path)
                .then().statusCode(400)
                .header("X-Amzn-Errortype", "SerializationException")
                .body("message", equalTo(message));
    }

    static Stream<Arguments> wronglyTyped() {
        String encrypted = "[{\"ControlName\":\"BACKUP_RECOVERY_POINT_ENCRYPTED\"}]";
        String plan = "{\"ControlName\":\"BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN\",\"ControlScope\":";
        return Stream.of(
                Arguments.of("POST", "/audit/frameworks", "{\"FrameworkName\":123,\"FrameworkControls\":" + encrypted + "}",
                        "NUMBER_VALUE can not be converted to a String"),
                Arguments.of("POST", "/audit/frameworks", "{\"FrameworkName\":true,\"FrameworkControls\":" + encrypted + "}",
                        "TRUE_VALUE can not be converted to a String"),
                Arguments.of("POST", "/audit/frameworks", "{\"FrameworkName\":\"x\",\"FrameworkControls\":{\"ControlName\":\"BACKUP_RECOVERY_POINT_ENCRYPTED\"}}",
                        "Start of structure or map found where not expected."),
                Arguments.of("POST", "/audit/frameworks", "{\"FrameworkName\":\"x\",\"FrameworkControls\":[{\"ControlName\":\"BACKUP_RECOVERY_POINT_MINIMUM_RETENTION_CHECK\","
                                + "\"ControlInputParameters\":[{\"ParameterName\":\"requiredRetentionDays\",\"ParameterValue\":35}]}]}",
                        "NUMBER_VALUE can not be converted to a String"),
                Arguments.of("POST", "/audit/frameworks", "{\"FrameworkName\":\"x\",\"FrameworkControls\":[" + plan + "{\"Tags\":{\"k\":5}}}]}",
                        "NUMBER_VALUE can not be converted to a String"),
                Arguments.of("POST", "/audit/frameworks", "{\"FrameworkName\":\"x\",\"FrameworkControls\":[" + plan + "{\"ComplianceResourceTypes\":\"S3\"}}]}",
                        "Expected list or null"),
                Arguments.of("PUT", "/audit/frameworks/x", "{\"FrameworkDescription\":7}",
                        "NUMBER_VALUE can not be converted to a String"),
                Arguments.of("POST", "/audit/report-plans", "{\"ReportPlanName\":123," + CHANNEL + "," + JOB + "}",
                        "NUMBER_VALUE can not be converted to a String"),
                Arguments.of("POST", "/audit/report-plans", "{\"ReportPlanName\":\"p\",\"ReportDeliveryChannel\":{\"S3BucketName\":\"" + BUCKET
                                + "\",\"Formats\":\"JSON\"}," + JOB + "}",
                        "Expected list or null"),
                Arguments.of("POST", "/audit/report-plans", "{\"ReportPlanName\":\"p\",\"ReportDeliveryChannel\":{\"S3BucketName\":\"" + BUCKET
                                + "\",\"Formats\":{\"x\":\"JSON\"}}," + JOB + "}",
                        "Start of structure or map found where not expected."),
                Arguments.of("POST", "/audit/report-plans", "{\"ReportPlanName\":\"p\",\"ReportDeliveryChannel\":{\"S3BucketName\":\"" + BUCKET
                                + "\",\"Formats\":[5]}," + JOB + "}",
                        "NUMBER_VALUE can not be converted to a String"),
                Arguments.of("POST", "/audit/report-plans", "{\"ReportPlanName\":\"p\",\"ReportDeliveryChannel\":{\"S3BucketName\":123}," + JOB + "}",
                        "NUMBER_VALUE can not be converted to a String"),
                Arguments.of("POST", "/audit/report-plans", reportPlanBody("p", "\"ReportSetting\":{\"ReportTemplate\":\"BACKUP_JOB_REPORT\",\"Regions\":\"" + REGION + "\"}"),
                        "Expected list or null"),
                Arguments.of("POST", "/audit/report-plans", "{\"ReportPlanName\":\"p\",\"ReportDeliveryChannel\":\"x\"," + JOB + "}",
                        "Expected null"),
                Arguments.of("PUT", "/audit/report-plans/p", "{\"ReportSetting\":{\"ReportTemplate\":\"BACKUP_JOB_REPORT\",\"Regions\":\"" + REGION + "\"}}",
                        "Expected list or null"));
    }

    /**
     * A JSON null in a list or a tag map passes the shape check, as AWS's deserializer lets it through, and is then
     * refused with a client error, never stored and never a server error. AWS answered each refusal here as worded,
     * except where the docs say it answered an internal error or an organization check hid the answer.
     */
    @ParameterizedTest
    @MethodSource("nullElementsOnCreate")
    void aNullElementInACreateIsRefused(String path, String body, String message) {
        request().body(body).post(path)
                .then().statusCode(400)
                .header("X-Amzn-Errortype", "InvalidParameterValueException")
                .body("Message", equalTo(message));
    }

    static Stream<Arguments> nullElementsOnCreate() {
        String plan = "{\"ControlName\":\"BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN\",\"ControlScope\":";
        return Stream.concat(Stream.concat(nullSettings().map(row -> Arguments.of("/audit/report-plans",
                        reportPlanBody("p", (String) row.get()[0]), row.get()[1])),
                nullScopes().map(row -> Arguments.of("/audit/frameworks",
                        "{\"FrameworkName\":\"x\",\"FrameworkControls\":[" + row.get()[0] + "]}", row.get()[1]))),
                Stream.of(
                        Arguments.of("/audit/report-plans", "{\"ReportPlanName\":\"p\",\"ReportDeliveryChannel\":{\"S3BucketName\":\""
                                        + BUCKET + "\",\"Formats\":[null]}," + JOB + "}",
                                "Invalid delivery format null. Choose one or both of the valid formats, JSON and/or CSV."),
                        Arguments.of("/audit/report-plans", "{\"ReportPlanName\":\"p\"," + CHANNEL + "," + JOB
                                        + ",\"ReportPlanTags\":{\"k\":null}}",
                                "Invalid tags for report plan p on account " + ACCOUNT
                                        + ". Learn more (https://docs.aws.amazon.com/general/latest/gr/aws_tagging.html)."),
                        Arguments.of("/audit/frameworks", "{\"FrameworkName\":\"x\",\"FrameworkControls\":[" + plan
                                        + "{\"ComplianceResourceTypes\":[\"EFS\"]}}],\"FrameworkTags\":{\"k\":null}}",
                                "Invalid tags for framework x on account " + ACCOUNT
                                        + ". Learn more (https://docs.aws.amazon.com/general/latest/gr/aws_tagging.html)."),
                        Arguments.of("/audit/frameworks", "{\"FrameworkName\":\"x\",\"FrameworkControls\":[null]}",
                                "You can't create the framework control null because it is unsupported."),
                        Arguments.of("/audit/frameworks", "{\"FrameworkName\":\"x\",\"FrameworkControls\":[{\"ControlName\":"
                                        + "\"BACKUP_RECOVERY_POINT_MINIMUM_RETENTION_CHECK\",\"ControlInputParameters\":[null]}]}",
                                "Parameter name-value pair must be either both empty or both non-empty in control"
                                        + " BACKUP_RECOVERY_POINT_MINIMUM_RETENTION_CHECK.")));
    }

    /** The same nulls in an update of a report plan or a framework that exists are refused the same way. */
    @ParameterizedTest
    @MethodSource("nullElementsOnUpdate")
    void aNullElementInAnUpdateIsRefused(boolean reportPlan, String member, String message) {
        String name;
        String body;
        if (reportPlan) {
            name = reportPlan("null_update");
            request().body(reportPlanBody(name, JOB)).post("/audit/report-plans").then().statusCode(200);
            body = "{" + CHANNEL + "," + member + "}";
        } else {
            name = framework("null_update");
            createFramework(name, "{\"ControlName\":\"BACKUP_RECOVERY_POINT_ENCRYPTED\",\"ControlScope\":{\"Tags\":{\"test\":\""
                    + name + "\"}}}");
            body = "{\"FrameworkControls\":[" + member + "]}";
        }
        String path = (reportPlan ? "/audit/report-plans/" : "/audit/frameworks/") + name;

        request().body(body).put(path)
                .then().statusCode(400)
                .header("X-Amzn-Errortype", "InvalidParameterValueException")
                .body("Message", equalTo(message));
        request().get(path).then().statusCode(200);
    }

    static Stream<Arguments> nullElementsOnUpdate() {
        return Stream.concat(nullSettings().map(row -> Arguments.of(true, row.get()[0], row.get()[1])),
                nullScopes().map(row -> Arguments.of(false, row.get()[0], row.get()[1])));
    }

    /** A report setting with a null in one of its lists, and the refusal. */
    private static Stream<Arguments> nullSettings() {
        String job = "\"ReportSetting\":{\"ReportTemplate\":\"BACKUP_JOB_REPORT\",";
        return Stream.of(
                Arguments.of(job + "\"Accounts\":[null]}", "Invalid parameter Accounts in this request."),
                Arguments.of(job + "\"OrganizationUnits\":[null]}", "Invalid parameter OrganizationUnits in this request."),
                Arguments.of(job + "\"Regions\":[null]}", "Invalid parameter Regions in this request."),
                Arguments.of(job + "\"Regions\":[\"" + REGION + "\",null]}", "Invalid parameter Regions in this request."),
                Arguments.of("\"ReportSetting\":{\"ReportTemplate\":\"CONTROL_COMPLIANCE_REPORT\",\"FrameworkArns\":[null]}",
                        "Invalid framework ARN null. Make sure framework ARN is valid and try again."));
    }

    /** A control whose scope holds a null, and the refusal. */
    private static Stream<Arguments> nullScopes() {
        String plan = "{\"ControlName\":\"BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN\",\"ControlScope\":";
        String canInclude = ". The control scope can include one or more resource types, a single tag key/value pair, or a"
                + " combination of one resource type and one resource ID. Choose a valid control scope.";
        return Stream.of(
                Arguments.of(plan + "{\"ComplianceResourceTypes\":[null]}}",
                        "Invalid compliance resource type null in control BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN."),
                Arguments.of(plan + "{\"ComplianceResourceTypes\":[\"RDS\",null]}}",
                        "Invalid compliance resource type null in control BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN."),
                Arguments.of(plan + "{\"ComplianceResourceTypes\":[\"RDS\"],\"ComplianceResourceIds\":[null]}}",
                        "Invalid control scope ControlScope(complianceResourceIds=[null], complianceResourceTypes=[RDS],"
                                + " tags=null)" + canInclude),
                Arguments.of(plan + "{\"Tags\":{\"k\":null}}}",
                        "Invalid control scope ControlScope(complianceResourceIds=null, complianceResourceTypes=null,"
                                + " tags={k=null})" + canInclude));
    }

    /** {@code Regions: ["*"]} covers every Region; AWS accepts it and answers it back. */
    @Test
    void reportPlanTakesTheAllRegionsWildcard() {
        String name = reportPlan("all_regions");
        request().body(reportPlanBody(name, "\"ReportSetting\":{\"ReportTemplate\":\"BACKUP_JOB_REPORT\",\"Regions\":[\"*\"]}"))
                .post("/audit/report-plans").then().statusCode(200);

        request().get("/audit/report-plans/" + name).then().statusCode(200)
                .body("ReportPlan.ReportSetting.Regions", equalTo(List.of("*")));
    }

    /**
     * TagResource and UntagResource on a framework or report plan refuse a malformed body as AWS refused each of
     * these, and store nothing: the tag set read afterwards is the one the resource had.
     */
    @ParameterizedTest
    @MethodSource("malformedTagging")
    void taggingAFrameworkOrReportPlanRefusesWhatAwsRefuses(boolean reportPlan, String operation, String body,
                                                           String type, String code, String message) {
        String arn;
        if (reportPlan) {
            String name = reportPlan("bad_tags");
            arn = request().body("{\"ReportPlanName\":\"" + name + "\"," + CHANNEL + "," + JOB + ",\"ReportPlanTags\":{\"team\":\"a\"}}")
                    .post("/audit/report-plans").then().statusCode(200).extract().path("ReportPlanArn");
        } else {
            String name = framework("bad_tags");
            arn = request().body("{\"FrameworkName\":\"" + name + "\",\"FrameworkControls\":[{\"ControlName\":"
                            + "\"BACKUP_RECOVERY_POINT_ENCRYPTED\",\"ControlScope\":{\"Tags\":{\"test\":\"" + name + "\"}}}],"
                            + "\"FrameworkTags\":{\"team\":\"a\"}}")
                    .post("/audit/frameworks").then().statusCode(200).extract().path("FrameworkArn");
        }

        ValidatableResponse refused = request().body(body).post("/" + operation + "/" + arn)
                .then().statusCode(400)
                .header("X-Amzn-Errortype", type);
        if ("SerializationException".equals(type)) {
            refused.body("message", equalTo(message));
        } else {
            refused.body("Message", equalTo(message)).body("Code", equalTo(code));
        }
        request().get("/tags/" + arn + "/").then().statusCode(200)
                .body("Tags", equalTo(Map.of("team", "a")));
    }

    static Stream<Arguments> malformedTagging() {
        String ser = "SerializationException";
        List<Arguments> rows = List.of(
                Arguments.of("tags", "{\"Tags\":{\"team\":123}}", ser, null, "NUMBER_VALUE can not be converted to a String"),
                Arguments.of("tags", "{\"Tags\":{\"team\":true}}", ser, null, "TRUE_VALUE can not be converted to a String"),
                Arguments.of("tags", "{\"Tags\":{\"team\":{\"a\":\"b\"}}}", ser, null, "Start of structure or map found where not expected."),
                Arguments.of("tags", "{\"Tags\":{\"team\":[\"b\"]}}", ser, null, "Start of list found where not expected"),
                Arguments.of("tags", "{\"Tags\":\"x\"}", ser, null, "Expected map or null"),
                Arguments.of("tags", "{\"Tags\":[\"x\"]}", ser, null, "Start of list found where not expected"),
                Arguments.of("tags", "{\"Tags\":{\"team\":null}}", "InvalidParameterValueException", "ERROR_3028",
                        "Invalid tag value, tag values must be non-null"),
                Arguments.of("tags", "{\"Tags\":{\"other\":\"b\",\"team\":null}}", "InvalidParameterValueException", "ERROR_3028",
                        "Invalid tag value, tag values must be non-null"),
                Arguments.of("tags", "{}", "MissingParameterValueException", "ERROR_4903", "Tags is null"),
                Arguments.of("untag", "{\"TagKeyList\":[5]}", ser, null, "NUMBER_VALUE can not be converted to a String"),
                Arguments.of("untag", "{\"TagKeyList\":\"team\"}", ser, null, "Expected list or null"),
                Arguments.of("untag", "{\"TagKeyList\":{\"a\":\"b\"}}", ser, null, "Start of structure or map found where not expected."),
                Arguments.of("untag", "{\"TagKeyList\":[null]}", "InvalidParameterValueException", "ERROR_3027",
                        "Invalid tag key, tag keys must be non-null"),
                Arguments.of("untag", "{\"TagKeyList\":[\"team\",null]}", "InvalidParameterValueException", "ERROR_3027",
                        "Invalid tag key, tag keys must be non-null"),
                Arguments.of("untag", "{}", "MissingParameterValueException", "ERROR_4905", "Tags is null"));
        return Stream.of(true, false).flatMap(reportPlan -> rows.stream().map(row -> {
            Object[] values = row.get();
            return Arguments.of(reportPlan, values[0], values[1], values[2], values[3], values[4]);
        }));
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private RequestSpecification request() {
        return given().header("Authorization", AUTH).contentType("application/json");
    }

    /** A report plan create of {@code name} delivering to the test bucket, with the setting member given. */
    private static String reportPlanBody(String name, String setting) {
        return "{\"ReportPlanName\":\"" + name + "\"," + CHANNEL + "," + setting + "}";
    }

    private String framework(String label) {
        String name = "fw_" + label + "_" + suffix;
        frameworks.add(name);
        return name;
    }

    private String reportPlan(String label) {
        String name = "rp_" + label + "_" + suffix;
        reportPlans.add(name);
        return name;
    }

    private String createFramework(String name, String controls) {
        return request().body("{\"FrameworkName\":\"" + name + "\",\"FrameworkControls\":[" + controls + "]}")
                .post("/audit/frameworks")
                .then().statusCode(200)
                .extract().path("FrameworkArn");
    }

    private static ControlInputParameter parameter(String name, String value) {
        return ControlInputParameter.builder().parameterName(name).parameterValue(value).build();
    }
}
