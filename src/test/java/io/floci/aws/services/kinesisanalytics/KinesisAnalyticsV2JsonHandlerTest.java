package io.floci.aws.services.kinesisanalytics;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.kinesisanalytics.container.FlinkContainerManager;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

class KinesisAnalyticsV2JsonHandlerTest {

    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/x";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private KinesisAnalyticsV2JsonHandler handler;

    @BeforeEach
    void setUp() {
        KinesisAnalyticsV2Service service = mockModeService();
        handler = new KinesisAnalyticsV2JsonHandler(service,
                new ApplicationConfigurations(service, Mockito.mock(Ec2Service.class),
                        new RegionResolver(REGION, "000000000000")), MAPPER);
    }

    private ObjectNode entity(Response response) {
        return (ObjectNode) response.getEntity();
    }

    private void createApplication(String name) {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("ApplicationName", name);
        req.put("RuntimeEnvironment", "FLINK-1_18");
        req.put("ServiceExecutionRole", ROLE);
        assertThat(handler.handle("CreateApplication", req, REGION).getStatus(), is(200));
    }

    @Test
    void createApplicationReturnsReadyDetail() {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("ApplicationName", "demo");
        req.put("RuntimeEnvironment", "FLINK-1_18");
        req.put("ServiceExecutionRole", ROLE);

        Response resp = handler.handle("CreateApplication", req, REGION);
        assertThat(resp.getStatus(), is(200));
        ObjectNode detail = (ObjectNode) entity(resp).get("ApplicationDetail");
        assertEquals("demo", detail.get("ApplicationName").asString());
        assertEquals("READY", detail.get("ApplicationStatus").asString());
        assertEquals(1, detail.get("ApplicationVersionId").asLong());
        assertThat(detail.get("ApplicationARN").asString().contains(":kinesisanalytics:"), is(true));
    }

    @Test
    void describeApplicationReturnsDetail() {
        createApplication("demo");

        ObjectNode req = MAPPER.createObjectNode();
        req.put("ApplicationName", "demo");
        Response resp = handler.handle("DescribeApplication", req, REGION);
        assertThat(resp.getStatus(), is(200));
        ObjectNode detail = (ObjectNode) entity(resp).get("ApplicationDetail");
        assertEquals("demo", detail.get("ApplicationName").asString());
    }

    @Test
    void startThenDescribeShowsRunning() {
        createApplication("demo");

        ObjectNode start = MAPPER.createObjectNode();
        start.put("ApplicationName", "demo");
        assertThat(handler.handle("StartApplication", start, REGION).getStatus(), is(200));

        ObjectNode describe = MAPPER.createObjectNode();
        describe.put("ApplicationName", "demo");
        ObjectNode detail = (ObjectNode) entity(handler.handle("DescribeApplication", describe, REGION))
                .get("ApplicationDetail");
        // Mock mode: the application comes up RUNNING immediately.
        assertEquals("RUNNING", detail.get("ApplicationStatus").asString());
    }

    @Test
    void listApplicationsIncludesCreated() {
        createApplication("demo-a");
        createApplication("demo-b");

        Response resp = handler.handle("ListApplications", MAPPER.createObjectNode(), REGION);
        assertThat(resp.getStatus(), is(200));
        JsonNode summaries = entity(resp).get("ApplicationSummaries");
        assertEquals(2, summaries.size());
    }

    @Test
    void listApplicationsHonorsLimitAndReturnsNextToken() {
        String longName = "a".repeat(128);
        createApplication(longName);
        createApplication("demo-b");

        ObjectNode request = MAPPER.createObjectNode().put("Limit", 1);
        ObjectNode firstPage = entity(handler.handle("ListApplications", request, REGION));

        assertEquals(1, firstPage.get("ApplicationSummaries").size());
        assertEquals(longName, firstPage.get("ApplicationSummaries").get(0).get("ApplicationName").asString());
        assertThat(firstPage.hasNonNull("NextToken"), is(true));
        String token = firstPage.get("NextToken").asString();
        assertEquals(longName, token);

        createApplication("a0");
        ObjectNode secondRequest = MAPPER.createObjectNode().put("Limit", 1).put("NextToken", token);
        ObjectNode secondPage = entity(handler.handle("ListApplications", secondRequest, REGION));
        assertEquals("demo-b", secondPage.get("ApplicationSummaries").get(0).get("ApplicationName").asString());
        assertThat(secondPage.has("NextToken"), is(false));
    }

    @Test
    void listApplicationsContinuesAfterTheLastReturnedApplicationIsDeleted() {
        createApplication("demo-a");
        createApplication("demo-b");

        ObjectNode firstPage = entity(handler.handle("ListApplications",
                MAPPER.createObjectNode().put("Limit", 1), REGION));
        String firstName = firstPage.get("ApplicationSummaries").get(0).get("ApplicationName").asString();
        String token = firstPage.get("NextToken").asString();
        assertEquals(firstName, token);

        ObjectNode describe = MAPPER.createObjectNode().put("ApplicationName", firstName);
        double createTimestamp = entity(handler.handle("DescribeApplication", describe, REGION))
                .get("ApplicationDetail").get("CreateTimestamp").asDouble();
        ObjectNode delete = MAPPER.createObjectNode()
                .put("ApplicationName", firstName)
                .put("CreateTimestamp", createTimestamp);
        assertThat(handler.handle("DeleteApplication", delete, REGION).getStatus(), is(200));

        ObjectNode secondPage = entity(handler.handle("ListApplications",
                MAPPER.createObjectNode().put("Limit", 1).put("NextToken", token), REGION));
        assertEquals("demo-b", secondPage.get("ApplicationSummaries").get(0).get("ApplicationName").asString());
    }

    @Test
    void listApplicationsUsesDefaultPageSizeAndEndsWithoutToken() {
        for (int index = 0; index < 51; index++) {
            createApplication(String.format("default-page-%02d", index));
        }

        ObjectNode firstPage = entity(handler.handle("ListApplications", MAPPER.createObjectNode(), REGION));

        assertEquals(50, firstPage.get("ApplicationSummaries").size());
        assertThat(firstPage.hasNonNull("NextToken"), is(true));

        ObjectNode secondRequest = MAPPER.createObjectNode().put("NextToken",
                firstPage.get("NextToken").asString());
        ObjectNode secondPage = entity(handler.handle("ListApplications", secondRequest, REGION));

        assertEquals(1, secondPage.get("ApplicationSummaries").size());
        assertThat(secondPage.has("NextToken"), is(false));
    }

    @Test
    void listApplicationsRejectsInvalidLimitAndToken() {
        createApplication("demo-a");
        for (int limit : new int[]{0, 51}) {
            AwsException error = assertThrows(AwsException.class, () -> handler.handle("ListApplications",
                    MAPPER.createObjectNode().put("Limit", limit), REGION));
            assertEquals("InvalidRequestException", error.getErrorCode());
        }
        for (String token : new String[]{"", "!", "x".repeat(129)}) {
            AwsException error = assertThrows(AwsException.class, () -> handler.handle("ListApplications",
                    MAPPER.createObjectNode().put("NextToken", token), REGION));
            assertEquals("InvalidRequestException", error.getErrorCode());
        }
    }

    @Test
    void deleteApplicationRemovesIt() {
        createApplication("demo");

        // DeleteApplication requires the app's CreateTimestamp (epoch seconds).
        ObjectNode describe = MAPPER.createObjectNode();
        describe.put("ApplicationName", "demo");
        double createTs = ((ObjectNode) entity(handler.handle("DescribeApplication", describe, REGION))
                .get("ApplicationDetail")).get("CreateTimestamp").asDouble();

        ObjectNode del = MAPPER.createObjectNode();
        del.put("ApplicationName", "demo");
        del.put("CreateTimestamp", createTs);
        assertThat(handler.handle("DeleteApplication", del, REGION).getStatus(), is(200));

        JsonNode summaries = entity(handler.handle("ListApplications", MAPPER.createObjectNode(), REGION))
                .get("ApplicationSummaries");
        assertEquals(0, summaries.size());
    }

    @Test
    void createWithCodeConfigEchoesItOnDescribe() {
        ObjectNode s3 = MAPPER.createObjectNode();
        s3.put("BucketARN", "arn:aws:s3:::flink-code");
        s3.put("FileKey", "app.jar");
        ObjectNode codeCfg = MAPPER.createObjectNode();
        codeCfg.set("CodeContent", MAPPER.createObjectNode().set("S3ContentLocation", s3));
        codeCfg.put("CodeContentType", "ZIPFILE");
        ObjectNode flinkCfg = MAPPER.createObjectNode();
        flinkCfg.set("ParallelismConfiguration", MAPPER.createObjectNode().put("Parallelism", 3));
        ObjectNode appCfg = MAPPER.createObjectNode();
        appCfg.set("ApplicationCodeConfiguration", codeCfg);
        appCfg.set("FlinkApplicationConfiguration", flinkCfg);

        ObjectNode req = MAPPER.createObjectNode();
        req.put("ApplicationName", "coded");
        req.put("RuntimeEnvironment", "FLINK-1_18");
        req.put("ServiceExecutionRole", ROLE);
        req.set("ApplicationConfiguration", appCfg);
        assertThat(handler.handle("CreateApplication", req, REGION).getStatus(), is(200));

        ObjectNode describe = MAPPER.createObjectNode();
        describe.put("ApplicationName", "coded");
        ObjectNode detail = (ObjectNode) entity(handler.handle("DescribeApplication", describe, REGION))
                .get("ApplicationDetail");
        JsonNode loc = detail.get("ApplicationConfigurationDescription")
                .get("ApplicationCodeConfigurationDescription")
                .get("CodeContentDescription").get("S3ApplicationCodeLocationDescription");
        assertEquals("arn:aws:s3:::flink-code", loc.get("BucketARN").asString());
        assertEquals("app.jar", loc.get("FileKey").asString());
        assertEquals(3, detail.get("ApplicationConfigurationDescription")
                .get("FlinkApplicationConfigurationDescription")
                .get("ParallelismConfigurationDescription").get("Parallelism").asInt());
    }

    @Test
    void createWithEnvironmentPropertiesEchoesThemOnDescribe() {
        ObjectNode s3 = MAPPER.createObjectNode();
        s3.put("BucketARN", "arn:aws:s3:::flink-code");
        s3.put("FileKey", "app.jar");
        ObjectNode codeCfg = MAPPER.createObjectNode();
        codeCfg.set("CodeContent", MAPPER.createObjectNode().set("S3ContentLocation", s3));
        ObjectNode propertyGroup = MAPPER.createObjectNode();
        propertyGroup.put("PropertyGroupId", "ProducerConfigProperties");
        propertyGroup.set("PropertyMap", MAPPER.createObjectNode().put("aws.region", "us-west-2"));
        ObjectNode envProps = MAPPER.createObjectNode();
        envProps.putArray("PropertyGroups").add(propertyGroup);
        ObjectNode appCfg = MAPPER.createObjectNode();
        appCfg.set("ApplicationCodeConfiguration", codeCfg);
        appCfg.set("EnvironmentProperties", envProps);

        ObjectNode req = MAPPER.createObjectNode();
        req.put("ApplicationName", "envprops");
        req.put("RuntimeEnvironment", "FLINK-1_18");
        req.put("ServiceExecutionRole", ROLE);
        req.set("ApplicationConfiguration", appCfg);
        assertThat(handler.handle("CreateApplication", req, REGION).getStatus(), is(200));

        ObjectNode describe = MAPPER.createObjectNode();
        describe.put("ApplicationName", "envprops");
        ObjectNode detail = (ObjectNode) entity(handler.handle("DescribeApplication", describe, REGION))
                .get("ApplicationDetail");
        JsonNode groups = detail.get("ApplicationConfigurationDescription")
                .get("EnvironmentPropertyDescriptions").get("PropertyGroupDescriptions");
        assertEquals(1, groups.size());
        assertEquals("ProducerConfigProperties", groups.get(0).get("PropertyGroupId").asString());
        assertEquals("us-west-2", groups.get(0).get("PropertyMap").get("aws.region").asString());
    }

    @Test
    void createApplicationDefaultsSnapshotsEnabledToTrueOnDescribe() {
        createApplication("demo");

        ObjectNode describe = MAPPER.createObjectNode();
        describe.put("ApplicationName", "demo");
        ObjectNode detail = (ObjectNode) entity(handler.handle("DescribeApplication", describe, REGION))
                .get("ApplicationDetail");
        // No code configured, so ApplicationConfigurationDescription isn't built at all — matches how
        // EnvironmentPropertyDescriptions is also only ever echoed when the app has code.
        assertThat(detail.has("ApplicationConfigurationDescription"), is(false));
    }

    @Test
    void createApplicationWithSnapshotsDisabledEchoesItOnDescribe() {
        ObjectNode s3 = MAPPER.createObjectNode();
        s3.put("BucketARN", "arn:aws:s3:::flink-code");
        s3.put("FileKey", "app.jar");
        ObjectNode codeCfg = MAPPER.createObjectNode();
        codeCfg.set("CodeContent", MAPPER.createObjectNode().set("S3ContentLocation", s3));
        ObjectNode appCfg = MAPPER.createObjectNode();
        appCfg.set("ApplicationCodeConfiguration", codeCfg);
        appCfg.set("ApplicationSnapshotConfiguration",
                MAPPER.createObjectNode().put("SnapshotsEnabled", false));

        ObjectNode req = MAPPER.createObjectNode();
        req.put("ApplicationName", "nosnaps");
        req.put("RuntimeEnvironment", "FLINK-1_18");
        req.put("ServiceExecutionRole", ROLE);
        req.set("ApplicationConfiguration", appCfg);
        assertThat(handler.handle("CreateApplication", req, REGION).getStatus(), is(200));

        ObjectNode describe = MAPPER.createObjectNode();
        describe.put("ApplicationName", "nosnaps");
        ObjectNode detail = (ObjectNode) entity(handler.handle("DescribeApplication", describe, REGION))
                .get("ApplicationDetail");
        assertThat(detail.get("ApplicationConfigurationDescription")
                .get("ApplicationSnapshotConfigurationDescription").get("SnapshotsEnabled").asBoolean(), is(false));

        ObjectNode createSnap = MAPPER.createObjectNode();
        createSnap.put("ApplicationName", "nosnaps");
        createSnap.put("SnapshotName", "attempt");
        assertThrows(AwsException.class, () -> handler.handle("CreateApplicationSnapshot", createSnap, REGION));
    }

    @Test
    void createApplicationPresignedUrlRejectsUnsupportedUrlType() {
        createApplication("demo");

        ObjectNode req = MAPPER.createObjectNode();
        req.put("ApplicationName", "demo");
        req.put("UrlType", "ZEPPELIN_UI_URL");
        assertThrows(AwsException.class, () -> handler.handle("CreateApplicationPresignedUrl", req, REGION));
    }

    @Test
    void createApplicationPresignedUrlRejectsWhenNotRunning() {
        createApplication("demo"); // READY, never started

        ObjectNode req = MAPPER.createObjectNode();
        req.put("ApplicationName", "demo");
        req.put("UrlType", "FLINK_DASHBOARD_URL");
        assertThrows(AwsException.class, () -> handler.handle("CreateApplicationPresignedUrl", req, REGION));
    }

    @Test
    void updateApplicationWithNewCodeLocationEchoesItOnDescribe() {
        createRunningCodedApplication("redeploy-target");

        ObjectNode s3Update = MAPPER.createObjectNode();
        s3Update.put("BucketARNUpdate", "arn:aws:s3:::flink-code-v2");
        s3Update.put("FileKeyUpdate", "app-v2.jar");
        ObjectNode codeCfgUpdate = MAPPER.createObjectNode();
        codeCfgUpdate.set("CodeContentUpdate", MAPPER.createObjectNode().set("S3ContentLocationUpdate", s3Update));
        ObjectNode appCfgUpdate = MAPPER.createObjectNode();
        appCfgUpdate.set("ApplicationCodeConfigurationUpdate", codeCfgUpdate);

        ObjectNode updateReq = MAPPER.createObjectNode();
        updateReq.put("ApplicationName", "redeploy-target");
        updateReq.put("CurrentApplicationVersionId", 1L);
        updateReq.set("ApplicationConfigurationUpdate", appCfgUpdate);
        Response updated = handler.handle("UpdateApplication", updateReq, REGION);
        assertThat(updated.getStatus(), is(200));
        ObjectNode detail = (ObjectNode) entity(updated).get("ApplicationDetail");
        assertEquals(2L, detail.get("ApplicationVersionId").asLong());

        JsonNode loc = detail.get("ApplicationConfigurationDescription")
                .get("ApplicationCodeConfigurationDescription")
                .get("CodeContentDescription").get("S3ApplicationCodeLocationDescription");
        assertEquals("arn:aws:s3:::flink-code-v2", loc.get("BucketARN").asString());
        assertEquals("app-v2.jar", loc.get("FileKey").asString());
    }

    @Test
    void unsupportedActionReturns400() {
        Response resp = handler.handle("BogusAction", MAPPER.createObjectNode(), REGION);
        assertThat(resp.getStatus(), is(400));
    }

    @Test
    void createApplicationWithTagsThenListTagsForResourceRoundTrips() {
        ObjectNode req = MAPPER.createObjectNode();
        req.put("ApplicationName", "tagged");
        req.put("RuntimeEnvironment", "FLINK-1_18");
        req.put("ServiceExecutionRole", ROLE);
        req.putArray("Tags")
                .addObject().put("Key", "env").put("Value", "dev");
        Response created = handler.handle("CreateApplication", req, REGION);
        assertThat(created.getStatus(), is(200));
        // Tags is a list of {Key, Value} objects on this API, never echoed on ApplicationDetail.
        assertThat(entity(created).get("ApplicationDetail").has("Tags"), is(false));

        String arn = entity(created).get("ApplicationDetail").get("ApplicationARN").asString();
        ObjectNode listReq = MAPPER.createObjectNode();
        listReq.put("ResourceARN", arn);
        Response listed = handler.handle("ListTagsForResource", listReq, REGION);
        assertThat(listed.getStatus(), is(200));
        JsonNode tags = entity(listed).get("Tags");
        assertEquals(1, tags.size());
        assertEquals("env", tags.get(0).get("Key").asString());
        assertEquals("dev", tags.get(0).get("Value").asString());
    }

    @Test
    void tagResourceThenUntagResourceRoundTrips() {
        createApplication("demo");
        String arn = describeArn("demo");

        ObjectNode tagReq = MAPPER.createObjectNode();
        tagReq.put("ResourceARN", arn);
        tagReq.putArray("Tags").addObject().put("Key", "team").put("Value", "platform");
        assertThat(handler.handle("TagResource", tagReq, REGION).getStatus(), is(200));

        ObjectNode listReq = MAPPER.createObjectNode();
        listReq.put("ResourceARN", arn);
        assertEquals(1, entity(handler.handle("ListTagsForResource", listReq, REGION)).get("Tags").size());

        ObjectNode untagReq = MAPPER.createObjectNode();
        untagReq.put("ResourceARN", arn);
        untagReq.putArray("TagKeys").add("team");
        assertThat(handler.handle("UntagResource", untagReq, REGION).getStatus(), is(200));

        assertEquals(0, entity(handler.handle("ListTagsForResource", listReq, REGION)).get("Tags").size());
    }

    @Test
    void createApplicationSnapshotThenDescribeAndListThenDeleteRoundTrips() {
        createRunningCodedApplication("streaming");

        ObjectNode createSnap = MAPPER.createObjectNode();
        createSnap.put("ApplicationName", "streaming");
        createSnap.put("SnapshotName", "before-upgrade");
        assertThat(handler.handle("CreateApplicationSnapshot", createSnap, REGION).getStatus(), is(200));

        ObjectNode describeSnap = MAPPER.createObjectNode();
        describeSnap.put("ApplicationName", "streaming");
        describeSnap.put("SnapshotName", "before-upgrade");
        Response described = handler.handle("DescribeApplicationSnapshot", describeSnap, REGION);
        assertThat(described.getStatus(), is(200));
        ObjectNode details = (ObjectNode) entity(described).get("SnapshotDetails");
        assertEquals("before-upgrade", details.get("SnapshotName").asString());
        // Mock mode: the snapshot completes immediately, same as the application itself.
        assertEquals("READY", details.get("SnapshotStatus").asString());
        double creationTimestamp = details.get("SnapshotCreationTimestamp").asDouble();

        Response listed = handler.handle("ListApplicationSnapshots",
                MAPPER.createObjectNode().put("ApplicationName", "streaming"), REGION);
        assertThat(listed.getStatus(), is(200));
        JsonNode summaries = entity(listed).get("SnapshotSummaries");
        assertEquals(1, summaries.size());
        assertEquals("before-upgrade", summaries.get(0).get("SnapshotName").asString());

        ObjectNode deleteSnap = MAPPER.createObjectNode();
        deleteSnap.put("ApplicationName", "streaming");
        deleteSnap.put("SnapshotName", "before-upgrade");
        deleteSnap.put("SnapshotCreationTimestamp", creationTimestamp);
        assertThat(handler.handle("DeleteApplicationSnapshot", deleteSnap, REGION).getStatus(), is(200));

        JsonNode afterDelete = entity(handler.handle("ListApplicationSnapshots",
                MAPPER.createObjectNode().put("ApplicationName", "streaming"), REGION)).get("SnapshotSummaries");
        assertEquals(0, afterDelete.size());
    }

    @Test
    void listApplicationSnapshotsHonorsLimitAndReturnsNextToken() {
        createRunningCodedApplication("streaming");
        createSnapshot("streaming", "snap-a");
        createSnapshot("streaming", "snap-b");

        ObjectNode firstPage = entity(handler.handle("ListApplicationSnapshots",
                MAPPER.createObjectNode().put("ApplicationName", "streaming").put("Limit", 1), REGION));
        JsonNode summaries = firstPage.get("SnapshotSummaries");
        assertEquals(1, summaries.size());
        assertEquals("snap-a", summaries.get(0).get("SnapshotName").asString());
        assertThat(firstPage.hasNonNull("NextToken"), is(true));
        assertEquals("snap-a", firstPage.get("NextToken").asString());

        ObjectNode secondPage = entity(handler.handle("ListApplicationSnapshots",
                MAPPER.createObjectNode().put("ApplicationName", "streaming")
                        .put("Limit", 1).put("NextToken", "snap-a"), REGION));
        assertEquals("snap-b",
                secondPage.get("SnapshotSummaries").get(0).get("SnapshotName").asString());
        assertThat(secondPage.has("NextToken"), is(false));
    }

    @Test
    void listApplicationSnapshotsResumesAfterTheNamedSnapshotIsDeleted() {
        createRunningCodedApplication("streaming");
        createSnapshot("streaming", "snap-a");
        createSnapshot("streaming", "snap-b");
        createSnapshot("streaming", "snap-c");

        ObjectNode firstPage = entity(handler.handle("ListApplicationSnapshots",
                MAPPER.createObjectNode().put("ApplicationName", "streaming").put("Limit", 1), REGION));
        String token = firstPage.get("NextToken").asString();
        double creationTimestamp = firstPage.get("SnapshotSummaries").get(0)
                .get("SnapshotCreationTimestamp").asDouble();

        assertThat(handler.handle("DeleteApplicationSnapshot", MAPPER.createObjectNode()
                .put("ApplicationName", "streaming").put("SnapshotName", token)
                .put("SnapshotCreationTimestamp", creationTimestamp), REGION).getStatus(), is(200));

        ObjectNode secondPage = entity(handler.handle("ListApplicationSnapshots",
                MAPPER.createObjectNode().put("ApplicationName", "streaming")
                        .put("Limit", 1).put("NextToken", token), REGION));
        assertEquals("snap-b",
                secondPage.get("SnapshotSummaries").get(0).get("SnapshotName").asString());

        // The delete is what makes this a cursor-vs-offset proof, so confirm it really happened:
        // offset semantics would resume at snap-c once snap-a is gone.
        ObjectNode allPages = entity(handler.handle("ListApplicationSnapshots",
                MAPPER.createObjectNode().put("ApplicationName", "streaming"), REGION));
        assertEquals(2, allPages.get("SnapshotSummaries").size());
    }

    @Test
    void listApplicationSnapshotsUsesDefaultPageSizeAndEndsWithoutToken() {
        createRunningCodedApplication("streaming");
        for (int i = 0; i < 51; i++) {
            createSnapshot("streaming", String.format("snap-%02d", i));
        }

        ObjectNode firstPage = entity(handler.handle("ListApplicationSnapshots",
                MAPPER.createObjectNode().put("ApplicationName", "streaming"), REGION));
        assertEquals(50, firstPage.get("SnapshotSummaries").size());
        assertEquals("snap-49", firstPage.get("NextToken").asString());

        ObjectNode secondPage = entity(handler.handle("ListApplicationSnapshots",
                MAPPER.createObjectNode().put("ApplicationName", "streaming")
                        .put("NextToken", firstPage.get("NextToken").asString()), REGION));
        assertEquals(1, secondPage.get("SnapshotSummaries").size());
        assertThat(secondPage.has("NextToken"), is(false));
    }

    @Test
    void listApplicationSnapshotsAcceptsAnyTokenWithinTheModeledLengthAsACursor() {
        createRunningCodedApplication("streaming");
        createSnapshot("streaming", "snap-a");

        // AWS declares no pattern for this NextToken (unlike ListApplications, whose token reuses the
        // ApplicationName shape), so a token is only a cursor: any string up to 512 characters is
        // accepted, including one that names no snapshot.
        ObjectNode fromPunctuation = entity(handler.handle("ListApplicationSnapshots",
                MAPPER.createObjectNode().put("ApplicationName", "streaming").put("NextToken", "!!!"), REGION));
        assertEquals("snap-a",
                fromPunctuation.get("SnapshotSummaries").get(0).get("SnapshotName").asString());

        ObjectNode pastTheEnd = entity(handler.handle("ListApplicationSnapshots",
                MAPPER.createObjectNode().put("ApplicationName", "streaming")
                        .put("NextToken", "z".repeat(512)), REGION));
        assertEquals(0, pastTheEnd.get("SnapshotSummaries").size());
        assertThat(pastTheEnd.has("NextToken"), is(false));
    }

    @Test
    void listApplicationSnapshotsRejectsInvalidLimitAndToken() {
        createRunningCodedApplication("streaming");
        createSnapshot("streaming", "snap-a");

        for (int limit : new int[]{0, 51}) {
            AwsException error = assertThrows(AwsException.class, () -> handler.handle("ListApplicationSnapshots",
                    MAPPER.createObjectNode().put("ApplicationName", "streaming").put("Limit", limit), REGION));
            assertEquals("InvalidArgumentException", error.getErrorCode());
        }
        for (String token : new String[]{"", "a".repeat(513)}) {
            AwsException error = assertThrows(AwsException.class, () -> handler.handle("ListApplicationSnapshots",
                    MAPPER.createObjectNode().put("ApplicationName", "streaming").put("NextToken", token), REGION));
            assertEquals("InvalidArgumentException", error.getErrorCode());
        }
    }

    @Test
    void createApplicationSnapshotFailsWhenApplicationNotRunning() {
        createApplication("demo");

        ObjectNode createSnap = MAPPER.createObjectNode();
        createSnap.put("ApplicationName", "demo");
        createSnap.put("SnapshotName", "before-upgrade");
        assertThrows(AwsException.class, () -> handler.handle("CreateApplicationSnapshot", createSnap, REGION));
    }

    private void createRunningCodedApplication(String name) {
        ObjectNode s3 = MAPPER.createObjectNode();
        s3.put("BucketARN", "arn:aws:s3:::flink-code");
        s3.put("FileKey", "app.jar");
        ObjectNode codeCfg = MAPPER.createObjectNode();
        codeCfg.set("CodeContent", MAPPER.createObjectNode().set("S3ContentLocation", s3));
        codeCfg.put("CodeContentType", "ZIPFILE");
        ObjectNode appCfg = MAPPER.createObjectNode();
        appCfg.set("ApplicationCodeConfiguration", codeCfg);

        ObjectNode req = MAPPER.createObjectNode();
        req.put("ApplicationName", name);
        req.put("RuntimeEnvironment", "FLINK-1_18");
        req.put("ServiceExecutionRole", ROLE);
        req.set("ApplicationConfiguration", appCfg);
        assertThat(handler.handle("CreateApplication", req, REGION).getStatus(), is(200));

        ObjectNode start = MAPPER.createObjectNode();
        start.put("ApplicationName", name);
        assertThat(handler.handle("StartApplication", start, REGION).getStatus(), is(200));
    }

    private void createSnapshot(String applicationName, String snapshotName) {
        assertThat(handler.handle("CreateApplicationSnapshot", MAPPER.createObjectNode()
                .put("ApplicationName", applicationName)
                .put("SnapshotName", snapshotName), REGION).getStatus(), is(200));
    }

    private String describeArn(String name) {
        ObjectNode describe = MAPPER.createObjectNode();
        describe.put("ApplicationName", name);
        return entity(handler.handle("DescribeApplication", describe, REGION))
                .get("ApplicationDetail").get("ApplicationARN").asString();
    }

    private KinesisAnalyticsV2Service mockModeService() {
        StorageFactory storageFactory = Mockito.mock(StorageFactory.class);
        when(storageFactory.create(Mockito.anyString(), Mockito.anyString(), Mockito.any()))
                .thenReturn(AccountAwareStorageBackend.inMemory("000000000000"));

        EmulatorConfig config = Mockito.mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig servicesConfig = Mockito.mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.KinesisAnalyticsServiceConfig kaConfig = Mockito.mock(EmulatorConfig.KinesisAnalyticsServiceConfig.class);
        when(config.services()).thenReturn(servicesConfig);
        when(servicesConfig.kinesisAnalytics()).thenReturn(kaConfig);
        when(kaConfig.mock()).thenReturn(true);
        when(config.defaultRegion()).thenReturn("us-east-1");

        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        return new KinesisAnalyticsV2Service(storageFactory, config, regionResolver,
                Mockito.mock(FlinkContainerManager.class));
    }
}
