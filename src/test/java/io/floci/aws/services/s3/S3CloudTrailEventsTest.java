package io.floci.aws.services.s3;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

class S3CloudTrailEventsTest {

    /** Request headers, looked up as HTTP looks them up, whatever their case. */
    private static Function<String, String> headers(String... namesAndValues) {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (int i = 0; i < namesAndValues.length; i += 2) {
            headers.put(namesAndValues[i], namesAndValues[i + 1]);
        }
        return headers::get;
    }

    private static List<String> names(ObjectNode node) {
        return node.properties().stream().map(Map.Entry::getKey).sorted().toList();
    }

    private static Set<String> query(String names) {
        return names.isEmpty() ? Set.of() : Arrays.stream(names.split("&")).collect(Collectors.toSet());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "GET||||ListBuckets|MANAGEMENT",
        "PUT|b|||CreateBucket|MANAGEMENT",
        "DELETE|b|||DeleteBucket|MANAGEMENT",
        "HEAD|b|||HeadBucket|DATA",
        "PUT|b||lifecycle|PutBucketLifecycle|MANAGEMENT",
        "GET|b||lifecycle|GetBucketLifecycle|MANAGEMENT",
        "PUT|b||object-lock|PutBucketObjectLockConfiguration|MANAGEMENT",
        "PUT|b||publicAccessBlock|PutBucketPublicAccessBlock|MANAGEMENT",
        "PUT|b||accelerate|PutAccelerateConfiguration|MANAGEMENT",
        "GET|b||metrics&id|GetBucketMetricsConfiguration|MANAGEMENT",
        "GET|b||versions|ListObjectVersions|DATA",
        "GET|b||list-type|ListObjects|DATA",
        "POST|b||delete|DeleteObjects|DATA",
        "PUT|b|k|retention|PutObjectLockRetention|DATA",
        "PUT|b|k|legal-hold|PutObjectLockLegalHold|DATA",
        "GET|b|k|legal-hold|GetObjectLockLegalHold|DATA",
        "GET|b|k|retention|GetObjectLockRetention|DATA",
        "PUT|b|k|partNumber&uploadId|UploadPart|DATA",
        "POST|b|k|uploads|CreateMultipartUpload|DATA",
        "POST|b|k|uploadId|CompleteMultipartUpload|DATA",
        "DELETE|b|k|uploadId|AbortMultipartUpload|DATA",
        "GET|b|k|uploadId|ListParts|DATA",
        "GET|b|k|attributes|GetObjectAttributes|DATA",
        "DELETE|b|k|tagging|DeleteObjectTagging|DATA",
        "GET|b|k|annotation|ListObjectAnnotations|DATA",
        "GET|b|k|annotation&annotationName|GetObjectAnnotation|DATA",
        "PUT|b|k||PutObject|DATA"})
    void eventsAreNamedAsTheS3UserGuideNamesThem(String method, String bucket, String key, String query,
                                                  String name, S3CloudTrailEvents.Category category) {
        S3CloudTrailEvents.Event event = S3CloudTrailEvents.of(method, bucket, key, query(query == null ? "" : query),
                null);
        assertThat(event.name(), equalTo(name));
        assertThat(event.category(), equalTo(category));
    }

    @Test
    void aCopyIsCopyObjectAndAPartCopyUploadPartCopy() {
        assertThat(S3CloudTrailEvents.of("PUT", "b", "k", Set.of(), "src/k").name(), equalTo("CopyObject"));
        assertThat(S3CloudTrailEvents.of("PUT", "b", "k", Set.of("partNumber", "uploadId"), "src/k").name(),
                equalTo("UploadPartCopy"));
        assertThat(S3CloudTrailEvents.of("PUT", "b", "k", Set.of(), "").name(), equalTo("PutObject"));
    }

    @Test
    void requestsTheGuideListsNoEventForHaveNone() {
        assertThat(S3CloudTrailEvents.of("GET", "b", null, Set.of("uploads"), null), nullValue());
        assertThat(S3CloudTrailEvents.of("GET", "b", null, Set.of("metrics"), null), nullValue());
        assertThat(S3CloudTrailEvents.of("PUT", "b", null, Set.of("location"), null), nullValue());
        assertThat(S3CloudTrailEvents.of("PUT", "b", null, Set.of("abac"), null), nullValue());
        assertThat(S3CloudTrailEvents.of("GET", "b", null, Set.of("abac"), null), nullValue());
        assertThat(S3CloudTrailEvents.of("DELETE", "b", null, Set.of("versions"), null), nullValue());
    }

    @Test
    void anXmlBodysBooleansAndModeledNumbersAreTypedAndATagStaysText() {
        ObjectNode body = S3CloudTrailEvents.xmlBody(("""
                <LifecycleConfiguration><Rule><ID>7</ID><Filter><Prefix>1</Prefix></Filter><Status>Enabled</Status>
                  <Expiration><Days>1</Days><ExpiredObjectDeleteMarker>false</ExpiredObjectDeleteMarker></Expiration>
                  <Tag><Key>true</Key><Value>2</Value></Tag>
                </Rule></LifecycleConfiguration>""").getBytes(StandardCharsets.UTF_8));
        ObjectNode rule = (ObjectNode) body.path("LifecycleConfiguration").path("Rule");
        assertThat(rule.path("Expiration").path("Days").isNumber(), equalTo(true));
        assertThat(rule.path("Expiration").path("ExpiredObjectDeleteMarker").isBoolean(), equalTo(true));
        assertThat(rule.path("ID").isString(), equalTo(true));
        assertThat(rule.path("Filter").path("Prefix").isString(), equalTo(true));
        assertThat(rule.path("Tag").path("Key").isString(), equalTo(true));
        assertThat(rule.path("Tag").path("Value").isString(), equalTo(true));
    }

    @Test
    void aTagIsRecordedWithTheSpacesItWasSentWith() {
        ObjectNode body = S3CloudTrailEvents.xmlBody(
                "<Tagging><TagSet><Tag><Key> owner </Key><Value>  production  </Value></Tag></TagSet></Tagging>"
                        .getBytes(StandardCharsets.UTF_8));
        ObjectNode tag = (ObjectNode) body.path("Tagging").path("TagSet").path("Tag");
        assertThat(tag.path("Key").asString(), equalTo(" owner "));
        assertThat(tag.path("Value").asString(), equalTo("  production  "));
    }

    @Test
    void aNumberBeyondALongIsStillRecordedAsANumber() {
        ObjectNode body = S3CloudTrailEvents.xmlBody(
                "<LifecycleConfiguration><Rule><Expiration><Days>99999999999999999999</Days></Expiration></Rule>"
                        .concat("</LifecycleConfiguration>").getBytes(StandardCharsets.UTF_8));
        JsonNode days = body.path("LifecycleConfiguration").path("Rule").path("Expiration").path("Days");
        assertThat(days.isNumber(), equalTo(true));
        assertThat(days.bigIntegerValue(), equalTo(new BigInteger("99999999999999999999")));
    }

    @Test
    void aBodyNestedDeeperThanAnyConfigurationIsLeftOut() {
        int depth = 200_000;
        byte[] deep = ("<a>".repeat(depth) + "</a>".repeat(depth)).getBytes(StandardCharsets.UTF_8);
        assertThat(S3CloudTrailEvents.xmlBody(deep), nullValue());
        byte[] nested = ("<a>".repeat(20) + "</a>".repeat(20)).getBytes(StandardCharsets.UTF_8);
        assertThat(S3CloudTrailEvents.xmlBody(nested).has("a"), equalTo(true));
    }

    @Test
    void aBodyWithContentAfterItsDocumentElementIsLeftOut() {
        assertThat(S3CloudTrailEvents.xmlBody(
                "<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration><Second/>"
                        .getBytes(StandardCharsets.UTF_8)), nullValue());
        assertThat(S3CloudTrailEvents.xmlBody(
                "<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration><"
                        .getBytes(StandardCharsets.UTF_8)), nullValue());
    }

    @Test
    void aBucketPolicyIsRecordedAsItsDocument() {
        ObjectNode body = S3CloudTrailEvents.policyBody(
                "{\"Version\":\"2012-10-17\",\"Statement\":[]}".getBytes(StandardCharsets.UTF_8));
        assertThat(body.path("bucketPolicy").path("Version").asString(), equalTo("2012-10-17"));
        assertThat(S3CloudTrailEvents.policyBody("not json".getBytes(StandardCharsets.UTF_8)), nullValue());
    }

    @Test
    void anXmlBodyIsWrittenAsTheGuidesPutBucketAclRecordWritesOne() {
        ObjectNode body = S3CloudTrailEvents.xmlBody(("""
                <AccessControlPolicy xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                  <Owner><ID>owner-id</ID></Owner>
                  <AccessControlList><Grant>
                    <Grantee xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:type="CanonicalUser">
                      <ID>owner-id</ID></Grantee>
                    <Permission>FULL_CONTROL</Permission>
                  </Grant></AccessControlList>
                </AccessControlPolicy>""").getBytes(StandardCharsets.UTF_8));
        ObjectNode policy = (ObjectNode) body.path("AccessControlPolicy");
        assertThat(policy.path("xmlns").asString(), equalTo("http://s3.amazonaws.com/doc/2006-03-01/"));
        assertThat(policy.path("Owner").path("ID").asString(), equalTo("owner-id"));
        assertThat(policy.path("AccessControlList").path("Grant").path("Grantee").path("xsi:type").asString(),
                equalTo("CanonicalUser"));
        assertThat(policy.path("AccessControlList").path("Grant").path("Permission").asString(),
                equalTo("FULL_CONTROL"));
        assertThat(S3CloudTrailEvents.xmlBody("{\"Version\":\"2012-10-17\"}".getBytes(StandardCharsets.UTF_8)),
                nullValue());
    }

    @Test
    void aWriteRecordsTheVersionAndEncryptionHeadersItAnsweredWithAndNoOther() {
        Map<String, String> headers = Map.of("x-amz-version-id", "v2", "x-amz-delete-marker", "true",
                "x-amz-server-side-encryption", "AES256", "ETag", "\"etag\"", "x-amz-storage-class", "STANDARD");
        ObjectNode delete = S3CloudTrailEvents.responseElements("DeleteObject", headers::get, Map.of());
        assertThat(delete.properties().stream().map(Map.Entry::getKey).sorted().toList(),
                equalTo(List.of("x-amz-delete-marker", "x-amz-server-side-encryption", "x-amz-version-id")));
        assertThat(delete.path("x-amz-delete-marker").asString(), equalTo("true"));
        assertThat(S3CloudTrailEvents.responseElements("DeleteObject", name -> null, Map.of()), nullValue());
    }

    @Test
    void aReadOrAWriteThatAnswersNoVersionRecordsNoResponseElements() {
        Map<String, String> headers = Map.of("x-amz-version-id", "v2", "x-amz-server-side-encryption", "AES256");
        for (String read : List.of("GetObject", "HeadObject", "GetObjectTagging", "ListObjects")) {
            assertThat(S3CloudTrailEvents.responseElements(read, headers::get, Map.of("versionId", "v2")),
                    nullValue());
        }
        assertThat(S3CloudTrailEvents.responseElements("PutObjectAcl", headers::get, Map.of()), nullValue());
    }

    @Test
    void anObjectLockWriteRecordsTheVersionItsRequestNamed() {
        ObjectNode named = S3CloudTrailEvents.responseElements("PutObjectLockRetention", name -> null,
                Map.of("retention", "", "versionId", "v1"));
        assertThat(named.path("x-amz-version-id").asString(), equalTo("v1"));
        assertThat(S3CloudTrailEvents.responseElements("PutObjectLockLegalHold", name -> null,
                Map.of("legal-hold", "")), nullValue());
    }

    @Test
    void theQueryParametersAreRecordedWithoutAPresignedUrlsSignature() {
        Map<String, String> query = S3CloudTrailEvents.recordedQueryParameters(Map.of("versionId", List.of("v1"),
                "acl", List.of(""), "X-Amz-Signature", List.of("sig"), "x-amz-credential", List.of("cred")));
        assertThat(query, equalTo(Map.of("versionId", "v1", "acl", "")));
    }

    @Test
    void aWriteRecordsTheEncryptionAclStorageClassAndConditionItSentAndNoOtherHeader() {
        ObjectNode put = S3CloudTrailEvents.recordedRequestHeaders("PutObject", headers(
                "X-Amz-Server-Side-Encryption", "aws:kms",
                "x-amz-server-side-encryption-aws-kms-key-id", "arn:aws:kms:us-east-1:000000000000:key/k1",
                "x-amz-server-side-encryption-context", "e30=", "x-amz-acl", "bucket-owner-full-control",
                "if-match", "\"0123\"", "x-amz-storage-class", "STANDARD",
                "x-amz-grant-full-control", "id=\"owner\"", "x-amz-grant-read", "id=\"reader\"",
                "x-amz-expected-bucket-owner", "000000000000", "x-amz-sdk-checksum-algorithm", "CRC32",
                "x-amz-checksum-crc32", "AAAAAA==", "x-amz-tagging", "k=v", "x-amz-meta-note", "n",
                "If-None-Match", "*", "x-amz-object-lock-mode", "GOVERNANCE", "Content-Type", "text/plain"));
        assertThat(names(put), equalTo(List.of("If-Match", "accessControlList", "x-amz-acl",
                "x-amz-server-side-encryption", "x-amz-server-side-encryption-aws-kms-key-id",
                "x-amz-server-side-encryption-context", "x-amz-storage-class")));
        assertThat(put.path("If-Match").asString(), equalTo("\"0123\""));
        assertThat(put.path("x-amz-server-side-encryption").asString(), equalTo("aws:kms"));
        assertThat(names((ObjectNode) put.path("accessControlList")), equalTo(List.of("x-amz-grant-full-control")));
        assertThat(put.path("accessControlList").path("x-amz-grant-full-control").asString(),
                equalTo("id=\"owner\""));

        ObjectNode customerKey = S3CloudTrailEvents.recordedRequestHeaders("PutObject", headers(
                "x-amz-server-side-encryption-customer-algorithm", "AES256",
                "x-amz-server-side-encryption-customer-key", "a2V5",
                "x-amz-server-side-encryption-customer-key-MD5", "bWQ1"));
        assertThat(names(customerKey), equalTo(List.of("x-amz-server-side-encryption-customer-algorithm")));
    }

    @Test
    void aCopyRecordsItsSourceAsSentAndItsConditionsAndAPartCopyItsSource() {
        ObjectNode copy = S3CloudTrailEvents.recordedRequestHeaders("CopyObject", headers(
                "x-amz-copy-source", "src/a%20b.txt?versionId=v1", "x-amz-copy-source-if-match", "\"0123\"",
                "If-None-Match", "*", "x-amz-metadata-directive", "REPLACE", "x-amz-tagging-directive", "COPY",
                "x-amz-tagging", "k=v", "x-amz-server-side-encryption", "AES256"));
        assertThat(names(copy), equalTo(List.of("If-None-Match", "x-amz-copy-source",
                "x-amz-copy-source-if-match")));
        assertThat(copy.path("x-amz-copy-source").asString(), equalTo("src/a%20b.txt?versionId=v1"));
        ObjectNode part = S3CloudTrailEvents.recordedRequestHeaders("UploadPartCopy", headers(
                "x-amz-copy-source", "/src/a.txt", "x-amz-copy-source-if-match", "\"0123\""));
        assertThat(names(part), equalTo(List.of("x-amz-copy-source")));
        assertThat(part.path("x-amz-copy-source").asString(), equalTo("/src/a.txt"));
    }

    @Test
    void aBucketCreationRecordsItsAclOwnershipAndGrantsAndARequesterPaysReadItsPayer() {
        ObjectNode create = S3CloudTrailEvents.recordedRequestHeaders("CreateBucket", headers(
                "x-amz-acl", "private", "x-amz-object-ownership", "ObjectWriter",
                "x-amz-grant-read", "id=\"reader\"", "x-amz-grant-write",
                "uri=\"http://acs.amazonaws.com/groups/s3/LogDelivery\"",
                "x-amz-bucket-object-lock-enabled", "true", "x-amz-expected-bucket-owner", "000000000000"));
        assertThat(names(create), equalTo(List.of("accessControlList", "x-amz-acl", "x-amz-object-ownership")));
        assertThat(names((ObjectNode) create.path("accessControlList")),
                equalTo(List.of("x-amz-grant-read", "x-amz-grant-write")));
        for (String event : List.of("GetBucketAcl", "GetBucketVersioning", "PutBucketTagging")) {
            ObjectNode payer = S3CloudTrailEvents.recordedRequestHeaders(event, headers(
                    "x-amz-request-payer", "requester", "x-amz-expected-bucket-owner", "000000000000"));
            assertThat(names(payer), equalTo(List.of("x-amz-request-payer")));
        }
    }

    @Test
    void aHeaderIsRecordedOnlyForTheEventsWhoseRecordsCarryIt() {
        Function<String, String> sent = headers("If-Match", "\"0123\"", "x-amz-acl", "private",
                "x-amz-server-side-encryption-customer-algorithm", "AES256", "x-amz-request-payer", "requester",
                "x-amz-copy-source", "src/a.txt");
        assertThat(names(S3CloudTrailEvents.recordedRequestHeaders("GetObject", sent)),
                equalTo(List.of("x-amz-server-side-encryption-customer-algorithm")));
        assertThat(names(S3CloudTrailEvents.recordedRequestHeaders("PutObjectAcl", sent)),
                equalTo(List.of("x-amz-acl")));
        for (String none : List.of("HeadObject", "DeleteObject", "CreateMultipartUpload", "UploadPart",
                "PutObjectTagging", "PutBucketPolicy", "ListObjects")) {
            assertThat(none, S3CloudTrailEvents.recordedRequestHeaders(none, sent).isEmpty(), equalTo(true));
        }
        assertThat(S3CloudTrailEvents.recordedRequestHeaders("PutObject", name -> null).isEmpty(), equalTo(true));
    }
}
