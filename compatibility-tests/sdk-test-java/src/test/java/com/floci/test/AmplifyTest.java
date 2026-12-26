package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.amplify.AmplifyClient;
import software.amazon.awssdk.services.amplify.model.App;
import software.amazon.awssdk.services.amplify.model.Branch;
import software.amazon.awssdk.services.amplify.model.NotFoundException;
import software.amazon.awssdk.services.amplify.model.Stage;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
