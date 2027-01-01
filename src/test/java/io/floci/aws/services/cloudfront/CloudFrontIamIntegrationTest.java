package io.floci.aws.services.cloudfront;

import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.StreamingDistribution;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.floci.core.storage.StorageBackend;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.CreateFunctionResponse;
import software.amazon.awssdk.services.cloudfront.model.InvalidTaggingException;
import software.amazon.awssdk.services.cloudfront.model.Tag;
import tools.jackson.core.type.TypeReference;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.SignedRestRequests.denied;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * CloudFront requests are checked against the caller's policies through its generated routes and request
 * resources: as the action of the operation each route names, on the resource its path names
 * ({@code arn:aws:cloudfront::<account>:cache-policy/<id>} for a cache policy), before the handler changes anything.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class CloudFrontIamIntegrationTest {

    private static final String API = "/2020-05-31";
    private static final String CACHE_POLICY = """
            <CachePolicyConfig xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
              <Name>%s</Name>
              <MinTTL>1</MinTTL>
              <ParametersInCacheKeyAndForwardedToOrigin>
                <EnableAcceptEncodingGzip>false</EnableAcceptEncodingGzip>
                <HeadersConfig><HeaderBehavior>none</HeaderBehavior></HeadersConfig>
                <CookiesConfig><CookieBehavior>none</CookieBehavior></CookiesConfig>
                <QueryStringsConfig><QueryStringBehavior>none</QueryStringBehavior></QueryStringsConfig>
              </ParametersInCacheKeyAndForwardedToOrigin>
            </CachePolicyConfig>""";

    private final AwsRequestSigner admin = AwsRequestSigner.signedAs("test", "test", "cloudfront");

    @Inject
    CloudFrontService service;

    @Inject
    StorageFactory storageFactory;

    @TestHTTPResource("/")
    URI endpoint;

    @ParameterizedTest
    @ValueSource(strings = {"", "<Key/>"})
    void signedMalformedTagsRejectCreateAndUpdateBeforeMutation(String key) throws Exception {
        String name = "invalid-tags-" + UUID.randomUUID();
        String path = API + "/key-value-store/" + name;
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":[\"cloudfront:CreateKeyValueStore\",\"cloudfront:TagResource\"],\"Resource\":\"*\"}]}";
        String tags = "<Tags><Items><Tag><Key>team</Key><Value>blue</Value></Tag><Tag>"
                + key + "<Value>invalid</Value></Tag></Items></Tags>";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "cf-invalid-tags-", "access", policy)) {
            Response create = send(user.signer("cloudfront"), "POST", API + "/key-value-store",
                    "<CreateKeyValueStoreRequest><Name>" + name + "</Name>" + tags + "</CreateKeyValueStoreRequest>");
            create.then().statusCode(400).contentType("application/xml")
                    .body("ErrorResponse.Error.Code", equalTo("InvalidTagging"));
            send(admin, "GET", path, null).then().statusCode(404);
            String arn = send(admin, "POST", API + "/key-value-store",
                    "<CreateKeyValueStoreRequest><Name>" + name + "</Name><Tags><Items>"
                            + "<Tag><Key>optional</Key></Tag></Items></Tags></CreateKeyValueStoreRequest>")
                    .then().statusCode(201).extract().xmlPath().getString("KeyValueStore.ARN");
            assertEquals(Map.of("optional", ""), service.listTagsForResource(arn));
            send(user.signer("cloudfront"), "POST", API + "/tagging?Operation=Tag&Resource="
                    + URLEncoder.encode(arn, StandardCharsets.UTF_8), tags)
                    .then().statusCode(400).contentType("application/xml")
                    .body("ErrorResponse.Error.Code", equalTo("InvalidTagging"));
            assertEquals(Map.of("optional", ""), service.listTagsForResource(arn));
        } finally {
            Response stored = send(admin, "GET", path, null);
            if (stored.statusCode() == 200) {
                send(admin, "DELETE", path, null, Map.of("if-match", stored.header("ETag")))
                        .then().statusCode(204);
            }
            send(admin, "GET", path, null).then().statusCode(404);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void duplicateTagsAuthorizeTheFinalMapBeforeCreateAndUpdate(boolean allowedFinalValue) throws Exception {
        String name = "duplicate-tags-" + UUID.randomUUID();
        String path = API + "/key-value-store/" + name;
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["cloudfront:CreateKeyValueStore","cloudfront:TagResource"],
                   "Resource":"*","Condition":{"StringEquals":{
                     "aws:RequestTag/team":"blue","aws:RequestTag/project":"approved"}}}
                ]}
                """;
        String value = allowedFinalValue ? "blue" : "red";
        String tags = "<Tags><Items><Tag><Key>team</Key><Value>blue</Value></Tag>"
                + "<Tag><Key>team</Key><Value>red</Value></Tag>"
                + "<Tag><Key>team</Key><Value>" + value + "</Value></Tag>"
                + "<Tag><Key>project</Key><Value>approved</Value></Tag></Items></Tags>";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "cf-duplicate-tags-", "access", policy)) {
            Response created = send(user.signer("cloudfront"), "POST", API + "/key-value-store",
                    "<CreateKeyValueStoreRequest><Name>" + name + "</Name>" + tags
                            + "</CreateKeyValueStoreRequest>");
            created.then().statusCode(allowedFinalValue ? 201 : 403);
            if (!allowedFinalValue) {
                send(admin, "GET", path, null).then().statusCode(404);
                send(admin, "POST", API + "/key-value-store", "<CreateKeyValueStoreRequest><Name>"
                        + name + "</Name></CreateKeyValueStoreRequest>").then().statusCode(201);
            }
            String arn = send(admin, "GET", path, null).then().statusCode(200)
                    .extract().xmlPath().getString("KeyValueStore.ARN");
            Map<String, String> expected = allowedFinalValue
                    ? Map.of("team", "blue", "project", "approved") : Map.of();
            assertEquals(expected, service.listTagsForResource(arn));
            send(user.signer("cloudfront"), "POST", API + "/tagging?Operation=Tag&Resource="
                    + URLEncoder.encode(arn, StandardCharsets.UTF_8), tags)
                    .then().statusCode(allowedFinalValue ? 204 : 403);
            assertEquals(expected, service.listTagsForResource(arn));
        } finally {
            Response stored = send(admin, "GET", path, null);
            if (stored.statusCode() == 200) {
                send(admin, "DELETE", path, null, Map.of("if-match", stored.header("ETag")))
                        .then().statusCode(204);
            }
            send(admin, "GET", path, null).then().statusCode(404);
        }
    }

    @Test
    void sdkMalformedTagHasAModeledXmlErrorAndCreatesNoStore() throws Exception {
        String name = "sdk-invalid-tags-" + UUID.randomUUID();
        String path = API + "/key-value-store/" + name;
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":[\"cloudfront:CreateKeyValueStore\",\"cloudfront:TagResource\"],\"Resource\":\"*\"}]}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "cf-sdk-tag-error-", "access", policy);
             CloudFrontClient client = AwsTestClients.create(CloudFrontClient.builder(), user.accessKeyId(),
                     user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            InvalidTaggingException error = assertThrows(InvalidTaggingException.class,
                    () -> client.createKeyValueStore(request -> request.name(name)
                            .tags(tags -> tags.items(Tag.builder().key("").value("invalid").build()))));
            assertEquals(400, error.statusCode());
            assertEquals("InvalidTagging", error.awsErrorDetails().errorCode());
            send(admin, "GET", path, null).then().statusCode(404);
        } finally {
            Response stored = send(admin, "GET", path, null);
            if (stored.statusCode() == 200) {
                send(admin, "DELETE", path, null, Map.of("if-match", stored.header("ETag")))
                        .then().statusCode(204);
            }
            send(admin, "GET", path, null).then().statusCode(404);
        }
    }

    @Test
    void sdkFunctionCreateRetainsTagsRequiredByItsGrant() throws Exception {
        String name = "tagged-function-" + UUID.randomUUID();
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["cloudfront:CreateFunction","cloudfront:TagResource"],
                   "Resource":"*","Condition":{"StringEquals":{"aws:RequestTag/team":"blue"}}}
                ]}
                """;
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "cf-fn-tags-", "access", policy);
             CloudFrontClient client = AwsTestClients.create(CloudFrontClient.builder(), user.accessKeyId(),
                     user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            CreateFunctionResponse created = client.createFunction(request -> request.name(name)
                    .functionCode(SdkBytes.fromUtf8String("function handler(event) { return event.request; }"))
                    .functionConfig(config -> config.comment("tag admission").runtime("cloudfront-js-2.0"))
                    .tags(tags -> tags.items(Tag.builder().key("team").value("blue").build(),
                            Tag.builder().key("optional").build())));
            String arn = created.functionSummary().functionMetadata().functionARN();
            assertEquals(Map.of("team", "blue", "optional", ""), service.listTagsForResource(arn));
            send(admin, "GET", API + "/tagging?Resource=" + URLEncoder.encode(arn, StandardCharsets.UTF_8), null)
                    .then().statusCode(200).body(containsString("<Key>team</Key>"),
                            containsString("<Value>blue</Value>"), containsString("<Key>optional</Key>"));
        } finally {
            Response stored = send(admin, "GET", API + "/function/" + name + "/describe", null);
            if (stored.statusCode() == 200) {
                send(admin, "DELETE", API + "/function/" + name, null,
                        Map.of("if-match", stored.header("ETag"))).then().statusCode(204);
            }
            send(admin, "GET", API + "/function/" + name + "/describe", null).then().statusCode(404);
            assertEquals(Map.of(), service.listTagsForResource(service.functionArn(name)));
        }
    }

    @ParameterizedTest
    @CsvSource({"true,false", "true,true", "false,false"})
    void streamingCreateRetainsRequiredTagsOrRejectsBeforeMutation(boolean tagged, boolean deny) throws Exception {
        String reference = "streaming-tags-" + UUID.randomUUID();
        StorageBackend<String, StreamingDistribution> store = storageFactory.create("cloudfront",
                "cloudfront-streaming-distributions.json",
                new TypeReference<Map<String, StreamingDistribution>>() {});
        String statement = """
                {"Effect":"%s","Action":"cloudfront:CreateStreamingDistributionWithTags","Resource":"*",
                 "Condition":{"StringEquals":{"aws:RequestTag/team":"blue"}}}
                """;
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[" + statement.formatted("Allow")
                + (deny ? "," + statement.formatted("Deny") : "") + "]}";
        if (!tagged) {
            policy = """
                    {"Version":"2012-10-17","Statement":[
                      {"Effect":"Allow","Action":"cloudfront:CreateStreamingDistribution","Resource":"*"}
                    ]}
                    """;
        }
        String body = "<StreamingDistributionConfigWithTags><StreamingDistributionConfig><CallerReference>"
                + reference + "</CallerReference><Comment>tag admission</Comment><Enabled>false</Enabled>"
                + "<S3Origin><DomainName>example.com</DomainName><OriginAccessIdentity/></S3Origin>"
                + "</StreamingDistributionConfig><Tags><Items><Tag><Key>team</Key><Value>blue</Value></Tag>"
                + "<Tag><Key>optional</Key></Tag></Items></Tags></StreamingDistributionConfigWithTags>";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "cf-stream-tags-", "access", policy)) {
            Response response = send(user.signer("cloudfront"), "POST", API + "/streaming-distribution" + (tagged ? "?WithTags" : ""), body);
            response.then().statusCode(deny ? 403 : 201);
            if (deny) {
                denied(response, "cloudfront:CreateStreamingDistributionWithTags");
                assertEquals(0, store.scan(key -> true).stream()
                        .filter(item -> reference.equals(item.getCallerReference())).count());
            } else {
                String arn = response.xmlPath().getString("StreamingDistribution.ARN");
                Map<String, String> expected = tagged ? Map.of("team", "blue", "optional", "") : Map.of();
                assertEquals(expected, service.listTagsForResource(arn));
                Response readback = send(admin, "GET", API + "/tagging?Resource="
                        + URLEncoder.encode(arn, StandardCharsets.UTF_8), null);
                readback.then().statusCode(200);
                if (tagged) {
                    readback.then().body(containsString("<Key>team</Key>"),
                            containsString("<Value>blue</Value>"), containsString("<Key>optional</Key>"));
                } else {
                    readback.then().body(not(containsString("<Tag>")));
                }
            }
        } finally {
            for (StreamingDistribution stored
                    : store.scan(key -> true)) {
                if (reference.equals(stored.getCallerReference())) {
                    send(admin, "DELETE", API + "/streaming-distribution/" + stored.getId(), null,
                            Map.of("if-match", stored.getEtag())).then().statusCode(204);
                    send(admin, "GET", API + "/streaming-distribution/" + stored.getId(), null)
                            .then().statusCode(404);
                    assertEquals(Map.of(), service.listTagsForResource(stored.getArn()));
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"Tag,false", "Tag,true", "Untag,false", "Untag,true"})
    void directTagOperationsHonorConditionalGrantsAndDeniesBeforeMutation(String operation, boolean deny)
            throws Exception {
        String name = "direct-tags-" + UUID.randomUUID();
        String path = API + "/key-value-store/" + name;
        try {
            String arn = send(admin, "POST", API + "/key-value-store",
                    "<CreateKeyValueStoreRequest><Name>" + name + "</Name></CreateKeyValueStoreRequest>")
                    .then().statusCode(201).extract().xmlPath().getString("KeyValueStore.ARN");
            String taggingPath = API + "/tagging?Resource=" + URLEncoder.encode(arn, StandardCharsets.UTF_8);
            String tagBody = "<Tags><Items><Tag><Key>team</Key><Value>blue</Value></Tag></Items></Tags>";
            String body = "Tag".equals(operation) ? tagBody : "<TagKeys><Items><Key>team</Key></Items></TagKeys>";
            String action = "cloudfront:" + operation + "Resource";
            String condition = "Tag".equals(operation)
                    ? "\"StringEquals\":{\"aws:RequestTag/team\":\"blue\"}"
                    : "\"ForAnyValue:StringEquals\":{\"aws:TagKeys\":\"team\"}";
            String mutationPath = taggingPath + "&Operation=" + operation;
            if ("Untag".equals(operation)) {
                send(admin, "POST", taggingPath + "&Operation=Tag", tagBody).then().statusCode(204);
            }
            String effect = deny ? "Deny" : "Allow";
            String statement = """
                    {"Effect":"%s","Action":"%s","Resource":"%s","Condition":{%s}}
                    """.formatted(effect, action, arn, condition);
            if (deny) {
                statement = """
                        {"Effect":"Allow","Action":"%s","Resource":"%s"},
                        """.formatted(action, arn) + statement;
            }
            String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[" + statement + "]}";
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "cf-direct-", "access", policy)) {
                Response response = send(user.signer("cloudfront"), "POST", mutationPath, body);
                boolean retained = "Tag".equals(operation) != deny;
                Map<String, String> expectedTags = retained ? Map.of("team", "blue") : Map.of();
                int expectedStatus = deny ? 403 : 204;
                assertAll(() -> response.then().statusCode(expectedStatus),
                        () -> assertEquals(expectedTags, service.listTagsForResource(arn)));
                if (deny) {
                    denied(response, action);
                }
            }
        } finally {
            Response stored = send(admin, "GET", path, null);
            if (stored.statusCode() == 200) {
                send(admin, "DELETE", path, null, Map.of("if-match", stored.header("ETag"))).then().statusCode(204);
            }
            send(admin, "GET", path, null).then().statusCode(404);
        }
    }

    @Test
    void callerWithoutPermissionsIsRefusedBeforeAnythingIsCreated() throws Exception {
        String name = "iam-none-" + UUID.randomUUID().toString().substring(0, 8);
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "cf-iam-")) {
            denied(send(user.signer("cloudfront"), "POST", API + "/cache-policy", CACHE_POLICY.formatted(name)),
                    "cloudfront:CreateCachePolicy");
            denied(send(user.signer("cloudfront"), "GET", API + "/distribution", null), "cloudfront:ListDistributions");
            // CreateDistributionWithTags is no IAM action: AWS checks it as CreateDistribution.
            denied(send(user.signer("cloudfront"), "POST", API + "/distribution?WithTags", "<DistributionConfigWithTags/>"),
                    "cloudfront:CreateDistribution");
        }
        send(admin, "GET", API + "/cache-policy?Type=custom", null).then().statusCode(200)
                .body(not(containsString(name)));
    }

    @Test
    void cachePolicyScopedAllowReadsThatPolicyAndRefusesAnother() throws Exception {
        String allowed = createCachePolicy();
        String other = createCachePolicy();
        try (SignedIamUsers.User user = user("Allow", "[\"cloudfront:GetCachePolicy\",\"cloudfront:GetCachePolicyConfig\"]",
                cachePolicyArn(allowed))) {
            send(user.signer("cloudfront"), "GET", API + "/cache-policy/" + allowed, null).then().statusCode(200)
                    .body(containsString("<Id>" + allowed + "</Id>"));
            denied(send(user.signer("cloudfront"), "GET", API + "/cache-policy/" + other, null),
                    "cloudfront:GetCachePolicy");
            // A config read is checked on the policy its path names, as the policy's read is.
            send(user.signer("cloudfront"), "GET", API + "/cache-policy/" + allowed + "/config", null).then()
                    .statusCode(200).body(containsString("<CachePolicyConfig"));
            denied(send(user.signer("cloudfront"), "GET", API + "/cache-policy/" + other + "/config", null),
                    "cloudfront:GetCachePolicyConfig");
        } finally {
            deleteCachePolicy(allowed);
            deleteCachePolicy(other);
        }
    }

    @Test
    void explicitDenyKeepsACachePolicyFromBeingDeleted() throws Exception {
        String id = createCachePolicy();
        try (SignedIamUsers.User user = user("Deny", "cloudfront:DeleteCachePolicy", cachePolicyArn(id))) {
            String etag = send(admin, "GET", API + "/cache-policy/" + id, null).then().statusCode(200)
                    .extract().header("ETag");
            denied(send(user.signer("cloudfront"), "DELETE", API + "/cache-policy/" + id, null, Map.of("if-match", etag)),
                    "cloudfront:DeleteCachePolicy");
            send(admin, "GET", API + "/cache-policy/" + id, null).then().statusCode(200);
        } finally {
            deleteCachePolicy(id);
        }
    }

    @Test
    void listingNeedsTheListActionNotTheGetAction() throws Exception {
        try (SignedIamUsers.User user = user("Allow", "cloudfront:GetCachePolicy", "*")) {
            denied(send(user.signer("cloudfront"), "GET", API + "/cache-policy", null), "cloudfront:ListCachePolicies");
        }
        try (SignedIamUsers.User user = user("Allow", "cloudfront:ListCachePolicies", "*")) {
            send(user.signer("cloudfront"), "GET", API + "/cache-policy", null).then().statusCode(200)
                    .body(containsString("<CachePolicyList"));
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void distributionCreateUsesTheAuthorizedRoutesXmlShape(boolean taggedRoute, boolean taggedBody) throws Exception {
        String reference = "cf-route-tags-" + UUID.randomUUID();
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"cloudfront:CreateDistribution","Resource":"*"},
                  {"Effect":"Deny","Action":"cloudfront:TagResource","Resource":"*"}
                ]}
                """;
        String config = "<DistributionConfig><CallerReference>" + reference
                + "</CallerReference><Comment>route tag boundary</Comment><Enabled>false</Enabled>"
                + "</DistributionConfig>";
        String body = taggedBody ? "<DistributionConfigWithTags>" + config
                + "<Tags><Items><Tag><Key>team</Key><Value>blue</Value></Tag></Items></Tags>"
                + "</DistributionConfigWithTags>" : config;
        int expectedStatus = taggedRoute && taggedBody ? 403 : taggedRoute != taggedBody ? 400 : 201;
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "cf-route-tags-", "access", policy)) {
            Response response = send(user.signer("cloudfront"), "POST",
                    API + "/distribution" + (taggedRoute ? "?WithTags" : ""), body);
            List<Distribution> stored = distributionsWithReference(reference);
            assertAll(
                    () -> response.then().statusCode(expectedStatus),
                    () -> assertEquals(expectedStatus == 201 ? 1 : 0, stored.size()));
            if (expectedStatus == 403) {
                denied(response, "cloudfront:TagResource");
            } else if (expectedStatus == 400) {
                response.then().body(containsString("<Code>InvalidArgument</Code>"));
            } else {
                assertEquals(Map.of(), service.listTagsForResource(stored.getFirst().getArn()));
            }
        } finally {
            for (Distribution distribution : distributionsWithReference(reference)) {
                send(admin, "DELETE", API + "/distribution/" + distribution.getId(), null,
                        Map.of("if-match", distribution.getEtag())).then().statusCode(204);
                send(admin, "GET", API + "/distribution/" + distribution.getId(), null).then().statusCode(404);
                assertEquals(Map.of(), service.listTagsForResource(distribution.getArn()));
            }
            assertEquals(List.of(), distributionsWithReference(reference));
        }
    }

    @Test
    void taggedDistributionAcceptsAnAccountScopedTaggingGrant() throws Exception {
        taggedDistributionCreate("arn:aws:cloudfront::000000000000:distribution/*", false, 201);
    }

    @Test
    void taggedDistributionRejectsAnAccountScopedTaggingDenyBeforeMutation() throws Exception {
        taggedDistributionCreate("arn:aws:cloudfront::000000000000:distribution/*", true, 403);
    }

    @Test
    void taggedDistributionRejectsAnotherAccountsTaggingGrantBeforeMutation() throws Exception {
        taggedDistributionCreate("arn:aws:cloudfront::111111111111:distribution/*", false, 403);
    }

    private void taggedDistributionCreate(String taggingResource, boolean explicitDeny, int expectedStatus)
            throws Exception {
        String reference = "cf-scoped-tags-" + UUID.randomUUID();
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Action\":\"cloudfront:CreateDistribution\",\"Resource\":\"*\"},"
                + (explicitDeny ? "{\"Effect\":\"Allow\",\"Action\":\"cloudfront:TagResource\",\"Resource\":\"*\"}," : "")
                + "{\"Effect\":\"" + (explicitDeny ? "Deny" : "Allow") + "\",\"Action\":\"cloudfront:TagResource\","
                + "\"Resource\":\"" + taggingResource + "\"}]}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "cf-scoped-", "access", policy)) {
            Response response = send(user.signer("cloudfront"), "POST", API + "/distribution?WithTags",
                    "<DistributionConfigWithTags><DistributionConfig><CallerReference>" + reference
                            + "</CallerReference><Comment>scoped tagging</Comment><Enabled>false</Enabled>"
                            + "</DistributionConfig><Tags><Items><Tag><Key>team</Key><Value>blue</Value>"
                            + "</Tag></Items></Tags></DistributionConfigWithTags>");
            List<Distribution> stored = distributionsWithReference(reference);
            assertAll(
                    () -> response.then().statusCode(expectedStatus),
                    () -> assertEquals(expectedStatus == 201 ? 1 : 0, stored.size()));
            if (expectedStatus == 403) {
                denied(response, "cloudfront:TagResource");
            } else {
                send(admin, "GET", API + "/tagging?Resource="
                        + URLEncoder.encode(stored.getFirst().getArn(), StandardCharsets.UTF_8), null)
                        .then().statusCode(200)
                        .body(containsString("<Key>team</Key>"), containsString("<Value>blue</Value>"));
            }
        } finally {
            for (Distribution distribution : distributionsWithReference(reference)) {
                send(admin, "DELETE", API + "/distribution/" + distribution.getId(), null,
                        Map.of("if-match", distribution.getEtag())).then().statusCode(204);
                send(admin, "GET", API + "/distribution/" + distribution.getId(), null).then().statusCode(404);
            }
            assertEquals(List.of(), distributionsWithReference(reference));
        }
    }

    /**
     * Copying a distribution is checked as {@code cloudfront:GetDistribution} and {@code cloudfront:CreateDistribution}
     * too: botocore's documentation of CopyDistribution says "This API operation requires the following IAM
     * permissions" of GetDistribution, CreateDistribution and CopyDistribution. GetDistribution is checked on the
     * distribution it copies, and CreateDistribution on {@code *}, as the Service Reference gives it no resource type
     * and the create is itself checked, so a grant of it on the copied distribution alone does not allow the copy. A
     * caller missing either is refused before a copy is made.
     */
    @Test
    void copyingADistributionNeedsTheReadAndTheCreateItsDocumentationRequires() throws Exception {
        String reference = "cf-copy-" + UUID.randomUUID();
        Response created = send(admin, "POST", API + "/distribution", "<DistributionConfig><CallerReference>"
                + reference + "</CallerReference><Comment>copied</Comment><Enabled>false</Enabled>"
                + "</DistributionConfig>");
        created.then().statusCode(201);
        String primary = created.xmlPath().getString("Distribution.Id");
        String arn = "arn:aws:cloudfront::000000000000:distribution/" + primary;
        String copy = "<CopyDistributionRequest><CallerReference>" + reference
                + "-copy</CallerReference><Enabled>false</Enabled></CopyDistributionRequest>";
        Map<String, String> ifMatch = Map.of("if-match", created.header("ETag"));
        String path = API + "/distribution/" + primary + "/copy";
        String reading = "[\"cloudfront:CopyDistribution\",\"cloudfront:GetDistribution\"]";
        List<String> made = new ArrayList<>(List.of(primary));
        try {
            try (SignedIamUsers.User user = copier(arn, "[\"cloudfront:CopyDistribution\"]", "*")) {
                denied(send(user.signer("cloudfront"), "POST", path, copy, ifMatch), "cloudfront:GetDistribution");
            }
            try (SignedIamUsers.User user = copier(arn, reading, arn)) {
                denied(send(user.signer("cloudfront"), "POST", path, copy, ifMatch), "cloudfront:CreateDistribution");
            }
            assertEquals(List.of(), distributionsWithReference(reference + "-copy"));
            try (SignedIamUsers.User user = copier(arn, reading, "*")) {
                made.add(send(user.signer("cloudfront"), "POST", path, copy, ifMatch).then().statusCode(201).extract()
                        .xmlPath().getString("Distribution.Id"));
            }
            send(admin, "GET", API + "/distribution/" + made.getLast(), null).then().statusCode(200);
        } finally {
            for (String id : made) {
                Distribution distribution = service.getDistribution(id);
                send(admin, "DELETE", API + "/distribution/" + id, null,
                        Map.of("if-match", distribution.getEtag())).then().statusCode(204);
            }
        }
    }

    /**
     * A user allowed {@code actions} on the distribution {@code arn}, and cloudfront:CreateDistribution on
     * {@code created}.
     */
    private SignedIamUsers.User copier(String arn, String actions, String created) throws Exception {
        return SignedIamUsers.createUser(endpoint, "cf-copy-", "access", "{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Action\":" + actions + ",\"Resource\":\"" + arn + "\"},"
                + "{\"Effect\":\"Allow\",\"Action\":\"cloudfront:CreateDistribution\",\"Resource\":\"" + created
                + "\"}]}");
    }

    private List<Distribution> distributionsWithReference(String reference) {
        return service.listDistributions(null, Integer.MAX_VALUE).stream()
                .filter(distribution -> reference.equals(distribution.getConfig().getCallerReference())).toList();
    }

    @Test
    void taggedKeyValueStoreCreateRequiresTagPermissionBeforeMutation() throws Exception {
        keyValueStoreCreate("tag-denied", true, "cloudfront:TagResource", 403);
    }

    @Test
    void untaggedKeyValueStoreCreateDoesNotRequireTagPermission() throws Exception {
        keyValueStoreCreate("untagged", false, "cloudfront:TagResource", 201);
    }

    @Test
    void taggedKeyValueStoreCreateWithTagPermissionRetainsTags() throws Exception {
        keyValueStoreCreate("tag-allowed", true, "cloudfront:DeleteDistribution", 201);
    }

    private void keyValueStoreCreate(String prefix, boolean tagged, String deniedAction, int expectedStatus)
            throws Exception {
        keyValueStoreCreate(prefix, tagged, deniedAction, expectedStatus, "");
    }

    @Test
    void createActionSeesRequestTagsBeforeMutation() throws Exception {
        keyValueStoreCreate("create-condition", true, "cloudfront:CreateKeyValueStore", 403,
                ",\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"blue\"}}");
    }

    @Test
    void taggingActionSeesTagKeysBeforeMutation() throws Exception {
        keyValueStoreCreate("tag-condition", true, "cloudfront:TagResource", 403,
                ",\"Condition\":{\"ForAnyValue:StringEquals\":{\"aws:TagKeys\":\"team\"}}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTF-8", "ISO-8859-1"})
    void tagDenyUsesTheSameDecodedValueAsTheController(String charset) throws Exception {
        encodedKeyValueStoreCreate(charset, "UTF-8".equals(charset) ? "caf\u00e9" : "caf\ufffd", 403);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTF-8", "ISO-8859-1"})
    void tagAllowRetainsTheSameDecodedValueAsTheController(String charset) throws Exception {
        encodedKeyValueStoreCreate(charset, "other", 201);
    }

    @Test
    void utf16XmlIsRejectedBeforeMutation() throws Exception {
        encodedKeyValueStoreCreate("UTF-16", "other", 400);
    }

    private void encodedKeyValueStoreCreate(String charset, String deniedValue, int expectedStatus) throws Exception {
        String name = "encoded-" + UUID.randomUUID().toString().substring(0, 8);
        String path = API + "/key-value-store/" + name;
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"cloudfront:*\","
                        + "\"Resource\":\"*\"},{\"Effect\":\"Deny\",\"Action\":\"cloudfront:CreateKeyValueStore\","
                        + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\""
                        + deniedValue.replace("\ufffd", "\\ufffd") + "\"}}}]}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "cf-encoding-", "access", policy)) {
            String storedPolicy = SignedIamUsers.iam(endpoint, "GetUserPolicy",
                    Map.of("UserName", user.name(), "PolicyName", "access")).then().statusCode(200)
                    .extract().xmlPath().getString("GetUserPolicyResponse.GetUserPolicyResult.PolicyDocument");
            assertEquals(policy, storedPolicy, "The policy fixture must preserve the condition value");
            String xml = "<CreateKeyValueStoreRequest><Name>" + name + "</Name>"
                    + "<Tags><Items><Tag><Key>team</Key><Value>caf\u00e9</Value></Tag></Items></Tags>"
                    + "</CreateKeyValueStoreRequest>";
            Response response = given().filter(user.signer("cloudfront").signingContentType())
                    .contentType("application/xml;charset=" + charset).body(xml.getBytes(Charset.forName(charset)))
                    .post(endpoint.resolve(API + "/key-value-store"));
            Response stored = send(admin, "GET", path, null);
            assertAll(
                    () -> response.then().statusCode(expectedStatus),
                    () -> stored.then().statusCode(expectedStatus == 201 ? 200 : 404));
            if (expectedStatus == 403) {
                denied(response, "cloudfront:CreateKeyValueStore");
            } else if (expectedStatus == 201) {
                String arn = stored.xmlPath().getString("KeyValueStore.ARN");
                String expected = "UTF-8".equals(charset) ? "caf\u00e9" : "caf\ufffd";
                send(admin, "GET", API + "/tagging?Resource="
                        + URLEncoder.encode(arn, StandardCharsets.UTF_8), null).then().statusCode(200)
                        .body(containsString("<Value>" + expected + "</Value>"));
            } else {
                response.then().body(containsString("InvalidArgument"));
            }
        } finally {
            Response stored = send(admin, "GET", path, null);
            if (stored.statusCode() == 200) {
                send(admin, "DELETE", path, null, Map.of("if-match", stored.header("ETag")))
                        .then().statusCode(204);
            }
            send(admin, "GET", path, null).then().statusCode(404);
        }
    }

    private void keyValueStoreCreate(String prefix, boolean tagged, String deniedAction, int expectedStatus,
                                     String condition) throws Exception {
        String name = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        String path = API + "/key-value-store/" + name;
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "cf-tag-", "access",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"cloudfront:*\","
                        + "\"Resource\":\"*\"},{\"Effect\":\"Deny\",\"Action\":\"" + deniedAction
                        + "\",\"Resource\":\"*\"" + condition + "}]}")) {
            String tags = tagged ? "<Tags><Items><Tag><Key>team</Key><Value>blue</Value></Tag></Items></Tags>" : "";
            Response response = send(user.signer("cloudfront"), "POST", API + "/key-value-store",
                    "<CreateKeyValueStoreRequest><Name>" + name + "</Name>" + tags
                            + "</CreateKeyValueStoreRequest>");
            // Observe state before asserting the response, including when a broken source accepts the create.
            Response stored = send(admin, "GET", path, null);
            assertAll(
                    () -> response.then().statusCode(expectedStatus),
                    () -> stored.then().statusCode(expectedStatus == 201 ? 200 : 404));
            if (expectedStatus == 403) {
                denied(response, deniedAction);
            } else if (tagged) {
                String arn = stored.xmlPath().getString("KeyValueStore.ARN");
                send(admin, "GET", API + "/tagging?Resource="
                        + URLEncoder.encode(arn, StandardCharsets.UTF_8), null).then().statusCode(200)
                        .body(containsString("<Key>team</Key>"), containsString("<Value>blue</Value>"));
            }
        } finally {
            Response stored = send(admin, "GET", path, null);
            if (stored.statusCode() == 200) {
                send(admin, "DELETE", path, null, Map.of("if-match", stored.header("ETag")))
                        .then().statusCode(204);
            }
            send(admin, "GET", path, null).then().statusCode(404);
        }
    }

    private String createCachePolicy() throws Exception {
        String name = "iam-" + UUID.randomUUID().toString().substring(0, 8);
        return send(admin, "POST", API + "/cache-policy", CACHE_POLICY.formatted(name)).then().statusCode(201)
                .extract().xmlPath().getString("CachePolicy.Id");
    }

    private void deleteCachePolicy(String id) throws Exception {
        Response current = send(admin, "GET", API + "/cache-policy/" + id, null);
        if (current.statusCode() == 200) {
            send(admin, "DELETE", API + "/cache-policy/" + id, null, Map.of("if-match", current.header("ETag")))
                    .then().statusCode(204);
        }
    }

    private static String cachePolicyArn(String id) {
        return "arn:aws:cloudfront::000000000000:cache-policy/" + id;
    }

    private SignedIamUsers.User user(String effect, String action, String resource) throws Exception {
        String allow = "Deny".equals(effect) ? "{\"Effect\":\"Allow\",\"Action\":\"cloudfront:*\",\"Resource\":\"*\"}," : "";
        return SignedIamUsers.createUser(endpoint, "cf-iam-", "access",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + allow + "{\"Effect\":\"" + effect
                        + "\",\"Action\":" + (action.startsWith("[") ? action : "\"" + action + "\"")
                        + ",\"Resource\":\"" + resource + "\"}]}");
    }

    private Response send(AwsRequestSigner signer, String method, String path, String body) throws Exception {
        return send(signer, method, path, body, Map.of());
    }

    private Response send(AwsRequestSigner signer, String method, String path, String body, Map<String, String> headers)
            throws Exception {
        return SignedRestRequests.send(endpoint, signer, method, path, body, "application/xml", headers);
    }
}
