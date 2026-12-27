package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.amplify.AmplifyClient;
import software.amazon.awssdk.services.amplify.model.App;
import software.amazon.awssdk.services.amplify.model.BadRequestException;
import software.amazon.awssdk.services.amplify.model.Branch;
import software.amazon.awssdk.services.amplify.model.Job;
import software.amazon.awssdk.services.amplify.model.JobStatus;
import software.amazon.awssdk.services.amplify.model.JobType;
import software.amazon.awssdk.services.amplify.model.NotFoundException;
import software.amazon.awssdk.services.amplify.model.SourceUrlType;
import software.amazon.awssdk.services.amplify.model.Stage;
import software.amazon.awssdk.services.amplify.model.Webhook;
import software.amazon.awssdk.services.s3.S3Client;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AmplifyTest {

    @Test
    void appBranchAndTagLifecycle() {
        try (AmplifyClient client = TestFixtures.amplifyClient()) {
            App app = client.createApp(r -> r.name("sdk-app").tags(Map.of("team", "web"))).app();
            try {
                assertEquals(app.appId() + ".amplifyapp.com", app.defaultDomain());
                assertTrue(client.listAppsPaginator(r -> r.maxResults(1)).stream()
                        .flatMap(page -> page.apps().stream())
                        .anyMatch(listed -> listed.appId().equals(app.appId())));

                Branch branch = client.createBranch(r -> r.appId(app.appId()).branchName("feature/login")
                        .stage(Stage.PRODUCTION)).branch();
                assertEquals(app.appArn() + "/branches/feature/login", branch.branchArn());
                assertEquals("feature/login", client.getBranch(r -> r.appId(app.appId())
                        .branchName("feature/login")).branch().branchName());
                assertEquals("feature/login",
                        client.getApp(r -> r.appId(app.appId())).app().productionBranch().branchName());

                client.tagResource(r -> r.resourceArn(branch.branchArn()).tags(Map.of("env", "test")));
                assertEquals(Map.of("env", "test"),
                        client.listTagsForResource(r -> r.resourceArn(branch.branchArn())).tags());
                client.untagResource(r -> r.resourceArn(app.appArn()).tagKeys("team"));
                assertTrue(client.listTagsForResource(r -> r.resourceArn(app.appArn())).tags().isEmpty());
            } finally {
                client.deleteApp(r -> r.appId(app.appId()));
            }
            assertThrows(NotFoundException.class, () -> client.getApp(r -> r.appId(app.appId())));
        }
    }

    @Test
    void webhookAndBackendEnvironmentLifecycle() {
        try (AmplifyClient client = TestFixtures.amplifyClient()) {
            String appId = client.createApp(r -> r.name("sdk-hooks")).app().appId();
            try {
                client.createBranch(r -> r.appId(appId).branchName("main"));
                Webhook webhook = client.createWebhook(r -> r.appId(appId).branchName("main")).webhook();
                assertEquals("main", client.getWebhook(r -> r.webhookId(webhook.webhookId())).webhook().branchName());
                assertEquals("cms", client.updateWebhook(r -> r.webhookId(webhook.webhookId()).description("cms"))
                        .webhook().description());
                assertEquals(1, client.listWebhooks(r -> r.appId(appId)).webhooks().size());
                client.deleteWebhook(r -> r.webhookId(webhook.webhookId()));

                client.createBackendEnvironment(r -> r.appId(appId).environmentName("dev"));
                assertEquals("dev", client.getBackendEnvironment(r -> r.appId(appId).environmentName("dev"))
                        .backendEnvironment().environmentName());
                assertEquals(1, client.listBackendEnvironments(r -> r.appId(appId)).backendEnvironments().size());
                client.deleteBackendEnvironment(r -> r.appId(appId).environmentName("dev"));
            } finally {
                client.deleteApp(r -> r.appId(appId));
            }
        }
    }

    @Test
    void deploymentFromAnS3Prefix() throws InterruptedException {
        try (AmplifyClient client = TestFixtures.amplifyClient(); S3Client s3 = TestFixtures.s3Client()) {
            String bucket = "sdk-amplify-source-" + System.currentTimeMillis();
            String appId = client.createApp(r -> r.name("sdk-deploy")).app().appId();
            s3.createBucket(r -> r.bucket(bucket));
            try {
                s3.putObject(r -> r.bucket(bucket).key("site/index.html"), RequestBody.fromString("hello"));
                client.createBranch(r -> r.appId(appId).branchName("main"));
                String jobId = client.startDeployment(r -> r.appId(appId).branchName("main")
                        .sourceUrl("s3://" + bucket + "/site/").sourceUrlType(SourceUrlType.BUCKET_PREFIX))
                        .jobSummary().jobId();

                Job job = client.getJob(r -> r.appId(appId).branchName("main").jobId(jobId)).job();
                for (int i = 0; i < 60 && job.summary().endTime() == null; i++) {
                    Thread.sleep(500);
                    job = client.getJob(r -> r.appId(appId).branchName("main").jobId(jobId)).job();
                }
                assertEquals(JobStatus.SUCCEED, job.summary().status());
                assertEquals(1, client.listJobs(r -> r.appId(appId).branchName("main")).jobSummaries().size());
                assertThrows(BadRequestException.class, () -> client.startJob(r -> r.appId(appId).branchName("main")
                        .jobType(JobType.RELEASE)));
                assertFalse(client.generateAccessLogs(r -> r.appId(appId).domainName(appId + ".amplifyapp.com")
                        .startTime(Instant.now().minusSeconds(3600)).endTime(Instant.now())).logUrl().isEmpty());
            } finally {
                try {
                    s3.deleteObject(r -> r.bucket(bucket).key("site/index.html"));
                    s3.deleteBucket(r -> r.bucket(bucket));
                } finally {
                    client.deleteApp(r -> r.appId(appId));
                }
            }
        }
    }

    @Test
    void bucketNamedAppsStaysWithS3() {
        try (S3Client s3 = TestFixtures.s3Client()) {
            s3.createBucket(r -> r.bucket("apps"));
            try {
                s3.putObject(r -> r.bucket("apps").key("site/index.html"), RequestBody.fromString("hello"));
                assertEquals("hello",
                        s3.getObjectAsBytes(r -> r.bucket("apps").key("site/index.html")).asUtf8String());
            } finally {
                s3.deleteObject(r -> r.bucket("apps").key("site/index.html"));
                s3.deleteBucket(r -> r.bucket("apps"));
            }
        }
    }
}
