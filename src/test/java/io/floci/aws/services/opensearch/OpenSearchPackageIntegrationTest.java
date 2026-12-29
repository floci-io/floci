package io.floci.aws.services.opensearch;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/** Packages. Unless a test says otherwise, its statuses and messages were captured from AWS. */
@QuarkusTest
class OpenSearchPackageIntegrationTest {

    private static final String API = "/2021-01-01";
    private static final String LEGACY = "/2015-01-01";
    private static final String ID_RULE = "Member must satisfy regular expression pattern: "
            + "^([FG][0-9]+)$|^(pkg-[a-f0-9]+)$";

    private static final String SECURE = ",\"NodeToNodeEncryptionOptions\":{\"Enabled\":true},"
            + "\"EncryptionAtRestOptions\":{\"Enabled\":true},\"DomainEndpointOptions\":{\"EnforceHTTPS\":true}";

    private final Set<String> accounts = new LinkedHashSet<>();
    private final Set<String> files = new LinkedHashSet<>();

    /** The domains go first, which ends their associations: a package in use is not deleted. */
    @AfterEach
    void deleteWhatTheTestCreated() {
        for (String account : accounts) {
            List<String> domains = get(account, API + "/domain").extract().path("DomainNames.DomainName");
            domains.forEach(name -> delete(account, API + "/opensearch/domain/" + name));
            List<String> packages = post(account, API + "/packages/describe", "{}").extract()
                    .path("PackageDetailsList.PackageID");
            packages.forEach(id -> delete(account, API + "/packages/" + id));
            files.forEach(path -> s3(account).delete(path));
            files.forEach(path -> s3(account).delete(path.substring(0, path.lastIndexOf('/'))));
        }
    }

    @Test
    void aDictionaryKeepsItsVersions() {
        String account = "555500004001";
        putFile(account, "dict-versions", "one.txt", "sofa, couch".getBytes(StandardCharsets.UTF_8));
        String id = createDictionary(account, "dict-versions", "synonyms").statusCode(200)
                .body("PackageDetails.PackageID", matchesPattern("F[0-9]+"))
                .body("PackageDetails.PackageStatus", equalTo("COPYING"))
                .body("PackageDetails.AvailablePackageVersion", nullValue())
                .body("PackageDetails.ErrorDetails", nullValue())
                .body("PackageDetails", not(hasKey("EngineVersion")))
                .extract().path("PackageDetails.PackageID");
        describe(account, "PackageName", "synonyms").statusCode(200)
                .body("PackageDetailsList.PackageID", contains(id))
                .body("PackageDetailsList[0].PackageStatus", equalTo("AVAILABLE"))
                .body("PackageDetailsList[0].AvailablePackageVersion", equalTo("v1"));
        createDictionary(account, "dict-versions", "synonyms").statusCode(400)
                .body("__type", containsString("BaseException"))
                .body("message", equalTo("Package is already in desired state"));

        update(account, id, "dict-versions", "add bicycles").statusCode(200)
                .body("PackageDetails.PackageStatus", equalTo("COPYING"))
                .body("PackageDetails.AvailablePackageVersion", equalTo("v1"));
        get(account, API + "/packages/" + id + "/history").statusCode(200)
                .body("PackageID", equalTo(id))
                .body("PackageVersionHistoryList.PackageVersion", contains("v2", "v1"))
                .body("PackageVersionHistoryList.CommitMessage", contains("add bicycles", null))
                .body("NextToken", nullValue());
        String next = get(account, API + "/packages/" + id + "/history?maxResults=1").statusCode(200)
                .body("PackageVersionHistoryList.PackageVersion", contains("v2")).extract().path("NextToken");
        signed(account).queryParam("maxResults", 1).queryParam("nextToken", next)
                .get(LEGACY + "/packages/" + id + "/history").then().statusCode(200)
                .body("PackageVersionHistoryList.PackageVersion", contains("v1")).body("NextToken", nullValue());

        delete(account, API + "/packages/" + id).statusCode(200)
                .body("PackageDetails.PackageStatus", equalTo("DELETED"))
                .body("PackageDetails.AvailablePackageVersion", equalTo("v2"));
        describe(account, "PackageID", id).body("PackageDetailsList", empty());
        delete(account, API + "/packages/" + id).statusCode(400).body("message", equalTo("Package not found."));
        get(account, API + "/packages/" + id + "/history").statusCode(400)
                .body("__type", containsString("ValidationException"))
                .body("message", equalTo("Package not found."));
        update(account, id, "dict-versions", "gone").statusCode(400).body("message", equalTo("Package not found."));
    }

    @Test
    void aDomainUsesTheVersionItWasAssociatedWith() {
        String account = "555500004002";
        putFile(account, "dict-domain", "one.txt", "sofa, couch".getBytes(StandardCharsets.UTF_8));
        createDomain(account, "pkg-domain", "OpenSearch_2.19", "");
        String id = createDictionary(account, "dict-domain", "synonyms").extract().path("PackageDetails.PackageID");
        post(account, API + "/packages/associate/" + id + "/pkg-domain", "").statusCode(200)
                .body("DomainPackageDetails.DomainPackageStatus", equalTo("ASSOCIATING"))
                .body("DomainPackageDetails.PackageVersion", equalTo("v1"))
                .body("DomainPackageDetails.ReferencePath", nullValue())
                .body("DomainPackageDetails", hasKey("AssociationConfiguration"));
        update(account, id, "dict-domain", "second").statusCode(200);
        get(account, API + "/domain/pkg-domain/packages").statusCode(200)
                .body("DomainPackageDetailsList", hasSize(1))
                .body("DomainPackageDetailsList[0].DomainPackageStatus", equalTo("ACTIVE"))
                .body("DomainPackageDetailsList[0].PackageVersion", equalTo("v1"))
                .body("DomainPackageDetailsList[0].ReferencePath", equalTo("analyzers/" + id));
        delete(account, API + "/packages/" + id).statusCode(400)
                .body("__type", containsString("ValidationException"))
                .body("message", equalTo("Operation not allowed. Package is in use."));

        post(account, LEGACY + "/packages/associate/" + id + "/pkg-domain", "").statusCode(200)
                .body("DomainPackageDetails.PackageVersion", equalTo("v2"))
                .body("DomainPackageDetails", not(hasKey("AssociationConfiguration")));
        get(account, LEGACY + "/packages/" + id + "/domains").statusCode(200)
                .body("DomainPackageDetailsList.DomainName", contains("pkg-domain"));
        post(account, API + "/packages/dissociate/" + id + "/pkg-domain", "").statusCode(200)
                .body("DomainPackageDetails.DomainPackageStatus", equalTo("DISSOCIATING"))
                .body("DomainPackageDetails.ReferencePath", equalTo("analyzers/" + id));
        get(account, API + "/packages/" + id + "/domains").body("DomainPackageDetailsList", empty());
        multiple(account, "dissociate", "pkg-domain", "\"" + id + "\"").statusCode(400)
                .body("message", equalTo("Package is not associated to this domain."));

        String entry = "{\"PackageID\":\"" + id + "\"}";
        multiple(account, "associate", "pkg-domain", entry + "," + entry).statusCode(400)
                .body("message", equalTo("Operation not allowed. Duplicate packages found in the request."));
        multiple(account, "associate", "pkg-domain", entry + ",{\"PackageID\":\"pkg-0dead0\"}").statusCode(400)
                .body("message", equalTo("Operation not allowed. Package with id pkg-0dead0 not found."));
        get(account, API + "/domain/pkg-domain/packages").body("DomainPackageDetailsList", empty());
        multiple(account, "associate", "pkg-domain", entry).statusCode(200)
                .body("DomainPackageDetailsList.PackageID", contains(id));
        delete(account, API + "/opensearch/domain/pkg-domain").statusCode(200);
        get(account, API + "/packages/" + id + "/domains").body("DomainPackageDetailsList", empty());
        delete(account, LEGACY + "/packages/" + id).statusCode(200);
    }

    @Test
    void requestsThatNameNothingAreAnsweredAsAwsAnswersThem() {
        String account = "555500004003";
        get(account, API + "/packages/F00000000/domains").statusCode(200).body("DomainPackageDetailsList", empty());
        get(account, API + "/domain/pkg-absent/packages").statusCode(200).body("DomainPackageDetailsList", empty());
        post(account, API + "/packages/associate/F00000000/pkg-absent", "").statusCode(400)
                .body("message", equalTo("The domain pkg-absent does not exist."));
        post(account, API + "/packages/dissociate/F00000000/pkg-absent", "").statusCode(400)
                .body("message", equalTo("The domain is not on the latest software version. "
                        + "Upgrade the domain to start using this feature. "));
        multiple(account, "dissociate", "pkg-absent", "\"G00000000\"").statusCode(400)
                .body("message", equalTo("Package is not associated to this domain."));
        createDictionary(account, "dict-absent-bucket", "synonyms").statusCode(400)
                .body("message", equalTo("Package file not accessible. Please validate that you have access to the S3 "
                        + "object and S3 bucket is present in the same region."));
    }

    @Test
    void requestsThatAreNotValidAreRefused() {
        String account = "555500004004";
        for (String api : new String[] {API, LEGACY}) {
            get(account, api + "/packages/not-a-valid-id/history").statusCode(400)
                    .body("message", equalTo("1 validation error detected: Value 'not-a-valid-id' at 'packageID' "
                            + "failed to satisfy constraint: " + ID_RULE));
        }
        post(account, LEGACY + "/packages/describe", "{\"Filters\":[{\"Name\":\"PackageType\",\"Value\":[\"x\"]}]}")
                .statusCode(400).body("message", equalTo("1 validation error detected: Value 'PackageType' at "
                        + "'filters.1.member.name' failed to satisfy constraint: Member must satisfy enum value set: "
                        + "[PackageID, PackageName, PackageStatus]"));
        // AWS's message also names a length of 1 to 70, which its published model does not have.
        multiple(account, "dissociate", "pkg-absent", "\"f00000000\"").statusCode(400)
                .body("message", startsWith("1 validation error detected: Value '[f00000000]' at 'packageList' failed "
                        + "to satisfy constraint: Member must satisfy constraint: ["))
                .body("message", containsString(ID_RULE));
        post(account, API + "/packages/updateScope", "{\"PackageID\":\"F00000000\",\"Operation\":\"ADD\","
                + "\"PackageUserList\":[\"some-probe-user\"]}").statusCode(400)
                .body("message", equalTo("1 validation error detected: Value '[some-probe-user]' at 'packageUserList' "
                        + "failed to satisfy constraint: Member must satisfy constraint: [Member must have length less "
                        + "than or equal to 12, Member must have length greater than or equal to 6, Member must "
                        + "satisfy regular expression pattern: ^[0-9]{12}$|^GLOBAL$]"));
        putFile(account, "dict-invalid", "one.txt", new byte[] {1});
        post(account, API + "/packages", "{\"PackageName\":\"synonyms\",\"PackageType\":\"TXT-DICTIONARY\","
                + "\"PackageSource\":{\"S3BucketName\":\"dict-invalid\",\"S3Key\":\"one.txt\"},"
                + "\"PackageEncryptionOptions\":{\"EncryptionEnabled\":true}}").statusCode(400)
                .body("message", equalTo("Operation not allowed. Unsupported option [PackageEncryptionOptions] "
                        + "specified in the request."));
        String id = createDictionary(account, "dict-invalid", "synonyms").extract().path("PackageDetails.PackageID");
        post(account, API + "/packages/updateScope", "{\"PackageID\":\"" + id + "\",\"Operation\":\"ADD\","
                + "\"PackageUserList\":[\"555500004005\"]}").statusCode(400)
                .body("message", containsString("not authorized to perform this operation"));
    }

    /** From the Developer Guide; a failed plugin's details are as it shows them. */
    @Test
    void aPluginIsReadFromItsArchive() throws IOException {
        String account = "555500004006";
        createDomain(account, "pkg-plain", "OpenSearch_2.19", "");
        createDomain(account, "pkg-secure", "OpenSearch_2.19", SECURE);
        putFile(account, "plugin-files", "good.zip", plugin("2.19.0"));
        putFile(account, "plugin-files", "old.zip", plugin("2.17.0"));
        String good = createPlugin(account, "good").statusCode(200).extract().path("PackageDetails.PackageID");
        String old = createPlugin(account, "old").statusCode(200)
                .body("PackageDetails.PackageStatus", equalTo("COPYING")).extract().path("PackageDetails.PackageID");
        describe(account, "PackageID", good)
                .body("PackageDetailsList[0].AvailablePluginProperties.Name", equalTo("example"))
                .body("PackageDetailsList[0].AvailablePluginProperties.ClassName", equalTo("com.example.Plugin"))
                .body("PackageDetailsList[0].AvailablePluginProperties.UncompressedSizeInBytes", greaterThan(4))
                .body("PackageDetailsList[0].PackageOwner", equalTo(account));
        describe(account, "PackageStatus", "VALIDATION_FAILED").body("PackageDetailsList.PackageID", contains(old))
                .body("PackageDetailsList[0].ErrorDetails.ErrorMessage",
                        containsString("PluginValidationFailureReason"));

        post(account, API + "/packages/associate/" + good + "/pkg-plain", "").statusCode(400)
                .body("__type", containsString("ValidationException"));
        post(account, API + "/packages/associate/" + old + "/pkg-secure", "").statusCode(400);
        post(account, API + "/packages/associate/" + good + "/pkg-secure",
                "{\"PrerequisitePackageIDList\":[\"F00000000\"]}").statusCode(400);
        post(account, API + "/packages/associate/" + good + "/pkg-secure", "").statusCode(200);
        get(account, API + "/domain/pkg-secure/packages")
                .body("DomainPackageDetailsList[0].DomainPackageStatus", equalTo("ACTIVE"))
                .body("DomainPackageDetailsList[0].ReferencePath", nullValue());
    }

    /** From the Developer Guide's pages on custom and third-party plugins. */
    @Test
    void anUpgradeTakesThePluginsPackageForTheNewVersion() throws IOException {
        String account = "555500004007";
        createDomain(account, "pkg-upgrade", "OpenSearch_2.17", SECURE);
        putFile(account, "plugin-files-2", "v217.zip", plugin("2.17.0"));
        putFile(account, "plugin-files-2", "v219.zip", plugin("2.19.0"));
        putFile(account, "plugin-files-2", "one.txt", new byte[] {1});
        String before = createPlugin(account, "example", "OpenSearch_2.17", "plugin-files-2", "v217.zip")
                .statusCode(200).extract().path("PackageDetails.PackageID");
        createPlugin(account, "example", "OpenSearch_2.17", "plugin-files-2", "v217.zip").statusCode(400)
                .body("message", equalTo("Package is already in desired state"));
        String license = createDictionary(account, "plugin-files-2", "license").statusCode(200).extract()
                .path("PackageDetails.PackageID");
        multiple(account, "associate", "pkg-upgrade", "").statusCode(200).body("DomainPackageDetailsList", empty());
        multiple(account, "associate", "pkg-upgrade", "{\"PackageID\":\"" + before + "\"},{\"PackageID\":\""
                + license + "\",\"PrerequisitePackageIDList\":[\"" + before + "\"]}").statusCode(200);

        String config = API + "/opensearch/domain/pkg-upgrade/config";
        post(account, config, "{\"NodeToNodeEncryptionOptions\":{\"Enabled\":false}}").statusCode(400);
        post(account, config, "{\"DomainEndpointOptions\":{\"EnforceHTTPS\":false}}").statusCode(400);
        post(account, config, "{\"DomainEndpointOptions\":{\"TLSSecurityPolicy\":"
                + "\"Policy-Min-TLS-1-2-PFS-2023-10\"}}").statusCode(200)
                .body("DomainConfig.DomainEndpointOptions.Options.EnforceHTTPS", equalTo(true))
                .body("DomainConfig.DomainEndpointOptions.Options.TLSSecurityPolicy",
                        equalTo("Policy-Min-TLS-1-2-PFS-2023-10"));

        String upgrade = "{\"DomainName\":\"pkg-upgrade\",\"TargetVersion\":\"OpenSearch_2.19\"}";
        post(account, API + "/opensearch/upgradeDomain", upgrade).statusCode(400)
                .body("__type", containsString("ValidationException"));
        String after = createPlugin(account, "example", "OpenSearch_2.19", "plugin-files-2", "v219.zip")
                .statusCode(200).extract().path("PackageDetails.PackageID");
        post(account, API + "/opensearch/upgradeDomain", upgrade).statusCode(200);
        get(account, API + "/domain/pkg-upgrade/packages")
                .body("DomainPackageDetailsList.PackageID", containsInAnyOrder(after, license))
                .body("DomainPackageDetailsList.find { it.PackageID == '" + license
                        + "' }.PrerequisitePackageIDList", contains(after));

        multiple(account, "dissociate", "pkg-upgrade", "\"" + after + "\"").statusCode(200)
                .body("DomainPackageDetailsList.PackageID", contains(after));
        get(account, API + "/domain/pkg-upgrade/packages").body("DomainPackageDetailsList", empty());
    }

    private static byte[] plugin(String engineVersion) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("plugin-descriptor.properties"));
            zip.write(("name=example\nversion=1.0\nclassname=com.example.Plugin\nopensearch.version=" + engineVersion)
                    .getBytes(StandardCharsets.UTF_8));
            zip.putNextEntry(new ZipEntry("example.jar"));
            zip.write(new byte[4]);
        }
        return bytes.toByteArray();
    }

    private void createDomain(String account, String name, String version, String options) {
        accounts.add(account);
        post(account, API + "/opensearch/domain", "{\"DomainName\":\"" + name + "\",\"EngineVersion\":\""
                + version + "\"" + options + "}").statusCode(200);
    }

    private void putFile(String account, String bucket, String key, byte[] content) {
        accounts.add(account);
        files.add("/" + bucket + "/" + key);
        s3(account).put("/" + bucket).then().statusCode(200);
        s3(account).contentType("binary/octet-stream").body(content).put("/" + bucket + "/" + key).then()
                .statusCode(200);
    }

    private static RequestSpecification s3(String account) {
        return given().header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account
                + "/20260101/us-east-1/s3/aws4_request");
    }

    private static ValidatableResponse createDictionary(String account, String bucket, String name) {
        return post(account, API + "/packages", "{\"PackageName\":\"" + name + "\",\"PackageType\":"
                + "\"TXT-DICTIONARY\",\"PackageSource\":{\"S3BucketName\":\"" + bucket
                + "\",\"S3Key\":\"one.txt\"}}");
    }

    private static ValidatableResponse createPlugin(String account, String name) {
        return createPlugin(account, name, "OpenSearch_2.19", "plugin-files", name + ".zip");
    }

    private static ValidatableResponse createPlugin(String account, String name, String version, String bucket,
                                                    String key) {
        return post(account, API + "/packages", "{\"PackageName\":\"" + name + "\",\"PackageType\":\"ZIP-PLUGIN\","
                + "\"EngineVersion\":\"" + version + "\",\"PackageSource\":{\"S3BucketName\":\"" + bucket
                + "\",\"S3Key\":\"" + key + "\"}}");
    }

    private static ValidatableResponse update(String account, String id, String bucket, String commitMessage) {
        return post(account, API + "/packages/update", "{\"PackageID\":\"" + id + "\",\"CommitMessage\":\""
                + commitMessage + "\",\"PackageSource\":{\"S3BucketName\":\"" + bucket
                + "\",\"S3Key\":\"one.txt\"}}");
    }

    private static ValidatableResponse describe(String account, String filter, String value) {
        return post(account, API + "/packages/describe", "{\"Filters\":[{\"Name\":\"" + filter
                + "\",\"Value\":[\"" + value + "\"]}]}");
    }

    private static ValidatableResponse multiple(String account, String change, String domain, String entries) {
        return post(account, API + "/packages/" + change + "Multiple", "{\"DomainName\":\"" + domain
                + "\",\"PackageList\":[" + entries + "]}");
    }

    private static ValidatableResponse post(String account, String path, String body) {
        return signed(account).contentType("application/json").body(body).post(path).then();
    }

    private static ValidatableResponse get(String account, String path) {
        return signed(account).get(path).then();
    }

    private static ValidatableResponse delete(String account, String path) {
        return signed(account).delete(path).then();
    }

    private static RequestSpecification signed(String account) {
        return given().header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account
                + "/20260101/us-east-1/es/aws4_request");
    }
}
