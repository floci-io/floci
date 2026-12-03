package io.floci.aws.services.iot;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iot.IotClient;
import software.amazon.awssdk.services.iot.model.ConflictException;
import software.amazon.awssdk.services.iot.model.CreatePackageResponse;
import software.amazon.awssdk.services.iot.model.CreatePackageVersionResponse;
import software.amazon.awssdk.services.iot.model.GetPackageResponse;
import software.amazon.awssdk.services.iot.model.GetPackageVersionResponse;
import software.amazon.awssdk.services.iot.model.ListPackageVersionsResponse;
import software.amazon.awssdk.services.iot.model.ListPackagesResponse;
import software.amazon.awssdk.services.iot.model.PackageSummary;
import software.amazon.awssdk.services.iot.model.PackageVersionAction;
import software.amazon.awssdk.services.iot.model.PackageVersionStatus;
import software.amazon.awssdk.services.iot.model.ResourceNotFoundException;
import software.amazon.awssdk.services.iot.model.Tag;
import software.amazon.awssdk.services.iot.model.ValidationException;
import software.amazon.awssdk.services.iot.model.VersionUpdateByJobsConfig;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The IoT software package catalog, driven by the AWS SDK. Each test uses its own account. */
@QuarkusTest
class IotPackageIntegrationTest {

    @TestHTTPResource
    URI endpoint;

    @Test
    void packageAndVersionLifecycle() {
        try (IotClient iot = client("111100000201")) {
            CreatePackageResponse created = iot.createPackage(r -> r.packageName("firmware")
                    .description("device firmware"));
            assertEquals("arn:aws:iot:us-east-1:111100000201:package/firmware", created.packageArn());

            CreatePackageVersionResponse version = iot.createPackageVersion(r -> r.packageName("firmware")
                    .versionName("1.0.0").attributes(Map.of("channel", "beta")).recipe("{}"));
            assertEquals(PackageVersionStatus.DRAFT, version.status());
            assertEquals("arn:aws:iot:us-east-1:111100000201:package/firmware/version/1.0.0",
                    version.packageVersionArn());

            assertThrows(ValidationException.class,
                    () -> iot.updatePackage(r -> r.packageName("firmware").defaultVersionName("1.0.0")));
            assertThrows(ValidationException.class, () -> iot.updatePackageVersion(r -> r.packageName("firmware")
                    .versionName("1.0.0").action(PackageVersionAction.DEPRECATE)));

            iot.updatePackageVersion(r -> r.packageName("firmware").versionName("1.0.0")
                    .artifact(a -> a.s3Location(s -> s.bucket("builds").key("firmware.bin")))
                    .action(PackageVersionAction.PUBLISH));
            iot.updatePackage(r -> r.packageName("firmware").defaultVersionName("1.0.0"));

            GetPackageVersionResponse published = iot.getPackageVersion(r -> r.packageName("firmware")
                    .versionName("1.0.0"));
            assertEquals(PackageVersionStatus.PUBLISHED, published.status());
            assertEquals(Map.of("channel", "beta"), published.attributes());
            assertEquals("firmware.bin", published.artifact().s3Location().key());
            assertEquals("{}", published.recipe());
            assertNotNull(published.creationDate());

            GetPackageResponse found = iot.getPackage(r -> r.packageName("firmware"));
            assertEquals("device firmware", found.description());
            assertEquals("1.0.0", found.defaultVersionName());

            assertThrows(ValidationException.class, () -> iot.updatePackageVersion(r -> r.packageName("firmware")
                    .versionName("1.0.0").attributes(Map.of("channel", "stable"))));
            iot.updatePackageVersion(r -> r.packageName("firmware").versionName("1.0.0")
                    .description("retired").action(PackageVersionAction.DEPRECATE));
            ListPackageVersionsResponse deprecated = iot.listPackageVersions(r -> r.packageName("firmware")
                    .status(PackageVersionStatus.DEPRECATED));
            assertEquals(List.of("1.0.0"), deprecated.packageVersionSummaries().stream()
                    .map(summary -> summary.versionName()).toList());

            assertThrows(ValidationException.class, () -> iot.deletePackage(r -> r.packageName("firmware")));
            assertThrows(ValidationException.class,
                    () -> iot.deletePackageVersion(r -> r.packageName("firmware").versionName("1.0.0")));
            iot.updatePackage(r -> r.packageName("firmware").unsetDefaultVersion(true));
            assertNull(iot.getPackage(r -> r.packageName("firmware")).defaultVersionName());
            iot.deletePackageVersion(r -> r.packageName("firmware").versionName("1.0.0"));
            iot.deletePackage(r -> r.packageName("firmware"));
            iot.deletePackage(r -> r.packageName("firmware"));

            assertThrows(ResourceNotFoundException.class, () -> iot.getPackage(r -> r.packageName("firmware")));
        }
    }

    @Test
    void listingPagesByNameAndStaysInItsAccount() {
        try (IotClient iot = client("111100000202"); IotClient other = client("111100000203")) {
            iot.createPackage(r -> r.packageName("beta"));
            iot.createPackage(r -> r.packageName("alpha"));
            assertThrows(ConflictException.class, () -> iot.createPackage(r -> r.packageName("alpha")));

            ListPackagesResponse first = iot.listPackages(r -> r.maxResults(1));
            assertEquals(List.of("alpha"), first.packageSummaries().stream().map(PackageSummary::packageName).toList());
            ListPackagesResponse second = iot.listPackages(r -> r.maxResults(1).nextToken(first.nextToken()));
            assertEquals(List.of("beta"), second.packageSummaries().stream().map(PackageSummary::packageName).toList());
            assertNull(second.nextToken());

            assertEquals(List.of(), other.listPackages(r -> { }).packageSummaries());
            assertThrows(ValidationException.class,
                    () -> iot.createPackageVersion(r -> r.packageName("missing").versionName("1")));
            assertThrows(ResourceNotFoundException.class,
                    () -> iot.getPackageVersion(r -> r.packageName("alpha").versionName("9")));
        }
    }

    @Test
    void packagesAndVersionsAreTaggable() {
        try (IotClient iot = client("111100000204")) {
            String packageArn = iot.createPackage(r -> r.packageName("tagged").tags(Map.of("team", "edge")))
                    .packageArn();
            String versionArn = iot.createPackageVersion(r -> r.packageName("tagged").versionName("2"))
                    .packageVersionArn();

            iot.tagResource(r -> r.resourceArn(versionArn).tags(Tag.builder().key("stage").value("qa").build()));
            assertEquals(List.of(Tag.builder().key("team").value("edge").build()),
                    iot.listTagsForResource(r -> r.resourceArn(packageArn)).tags());
            assertEquals(List.of(Tag.builder().key("stage").value("qa").build()),
                    iot.listTagsForResource(r -> r.resourceArn(versionArn)).tags());

            iot.untagResource(r -> r.resourceArn(packageArn).tagKeys("team"));
            assertEquals(List.of(), iot.listTagsForResource(r -> r.resourceArn(packageArn)).tags());
        }
    }

    @Test
    void configurationDefaultsToDisabledAndKeepsOmittedMembers() {
        String roleArn = "arn:aws:iam::111100000205:role/package-jobs";
        try (IotClient iot = client("111100000205")) {
            assertEquals(false, iot.getPackageConfiguration(r -> { }).versionUpdateByJobsConfig().enabled());

            iot.updatePackageConfiguration(r -> r.versionUpdateByJobsConfig(
                    VersionUpdateByJobsConfig.builder().enabled(true).roleArn(roleArn).build()));
            iot.updatePackageConfiguration(r -> r.versionUpdateByJobsConfig(
                    VersionUpdateByJobsConfig.builder().enabled(false).build()));

            VersionUpdateByJobsConfig stored = iot.getPackageConfiguration(r -> { }).versionUpdateByJobsConfig();
            assertEquals(false, stored.enabled());
            assertEquals(roleArn, stored.roleArn());
        }
    }

    @Test
    void aPageSizeThatIsNotANumberIsAValidationError() {
        for (String path : List.of("/packages?maxResults=abc", "/packages/any/versions?maxResults=abc")) {
            given().header("Authorization", auth("111100000207", "iot"))
            .when().get(path)
            .then().statusCode(400).header("x-amzn-ErrorType", equalTo("ValidationException"));
        }
    }

    @Test
    void anS3BucketNamedPackagesIsNotShadowed() {
        String s3 = auth("111100000206", "s3");
        given().header("Authorization", s3).when().put("/packages").then().statusCode(200);
        try {
            given().header("Authorization", s3)
            .when().get("/packages")
            .then().statusCode(200).body(containsString("<Name>packages</Name>"));
        } finally {
            given().header("Authorization", s3).when().delete("/packages").then().statusCode(204);
        }
        given().header("Authorization", auth("111100000206", "iot"))
        .when().get("/packages")
        .then().statusCode(200).body("packageSummaries.size()", equalTo(0));
    }

    private IotClient client(String account) {
        return IotClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(account, "test")))
                .build();
    }
}
