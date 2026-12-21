package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.InstanceProfileCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudtrail.CloudTrailClient;
import software.amazon.awssdk.services.cloudtrail.model.Event;
import software.amazon.awssdk.services.cloudtrail.model.LookupAttributeKey;
import software.amazon.awssdk.services.iam.IamClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpResponse;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/**
 * The calls an instance makes with its role's credentials are recorded with the version of the
 * instance metadata service that delivered them, in {@code sessionContext.ec2RoleDelivery}: "The
 * value is 1.0 if the credentials were provided by Amazon EC2 Instance Metadata Service Version 1
 * (IMDSv1). The value is 2.0 if the credentials were provided using the new IMDS scheme"
 * (https://docs.aws.amazon.com/awscloudtrail/latest/userguide/cloudtrail-event-reference-user-identity.html).
 */
@QuarkusTest
class Ec2RoleDeliveryIntegrationTest {

    private static final String ACCOUNT = "246813579034";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @TestHTTPResource("/")
    URI baseUri;

    @Inject
    IamService iam;

    /**
     * The SDK's instance profile provider fetches a session token first, so its credentials come
     * through IMDSv2; a request without a token, such as a plain {@code curl} of the credentials
     * path, gets them through IMDSv1. The two are different credentials, since "API calls made with
     * EC2 Role credentials obtained from IMDSv1" are the ones an {@code ec2:RoleDelivery} condition of
     * 2.0 refuses
     * (https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/instance-metadata-transition-to-version-2.html).
     */
    @Test
    void roleCredentialsAreRecordedWithTheMetadataServiceVersionThatDeliveredThem() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String role = "delivery-" + suffix;
        String profile = "delivery-profile-" + suffix;
        iamCall("CreateRole", "RoleName", role, "AssumeRolePolicyDocument", "{\"Version\":\"2012-10-17\","
                + "\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"ec2.amazonaws.com\"},"
                + "\"Action\":\"sts:AssumeRole\"}]}");
        iamCall("CreateInstanceProfile", "InstanceProfileName", profile);
        iamCall("AddRoleToInstanceProfile", "InstanceProfileName", profile, "RoleName", role);
        Instance instance = Ec2MetadataTestFixture.instance("i-delivery" + suffix);
        instance.setIamInstanceProfileArn("arn:aws:iam::" + ACCOUNT + ":instance-profile/" + profile);

        try (Ec2MetadataTestFixture fixture = new Ec2MetadataTestFixture()) {
            fixture.start(iam, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), instance);

            AwsSessionCredentials v2;
            try (InstanceProfileCredentialsProvider provider = InstanceProfileCredentialsProvider.builder()
                    .endpoint(fixture.endpoint()).asyncCredentialUpdateEnabled(false).build()) {
                v2 = (AwsSessionCredentials) provider.resolveCredentials();
            }
            HttpResponse<String> v1Response = fixture.get("/latest/meta-data/iam/security-credentials/" + role, null);
            assertThat(v1Response.statusCode(), equalTo(200));
            JsonObject v1Json = new JsonObject(v1Response.body());
            AwsSessionCredentials v1 = AwsSessionCredentials.create(v1Json.getString("AccessKeyId"),
                    v1Json.getString("SecretAccessKey"), v1Json.getString("Token"));
            assertThat(v1.accessKeyId(), not(equalTo(v2.accessKeyId())));

            assertThat(recordedSessionContext(v2).path("ec2RoleDelivery").asString(), equalTo("2.0"));
            assertThat(recordedSessionContext(v1).path("ec2RoleDelivery").asString(), equalTo("1.0"));
        }
    }

    /** The {@code sessionContext} of a {@code ListRoles} call made with {@code credentials}, as event history records it. */
    private JsonNode recordedSessionContext(AwsCredentials credentials) {
        try (IamClient client = AwsTestClients.create(IamClient.builder(), credentials, Region.US_EAST_1, baseUri)) {
            client.listRoles();
        }
        try (CloudTrailClient cloudTrail = AwsTestClients.create(CloudTrailClient.builder(), ACCOUNT,
                Region.US_EAST_1, baseUri)) {
            for (Event event : cloudTrail.lookupEvents(request -> request.lookupAttributes(attribute -> attribute
                    .attributeKey(LookupAttributeKey.ACCESS_KEY_ID).attributeValue(credentials.accessKeyId())))
                    .events()) {
                if ("ListRoles".equals(event.eventName())) {
                    return MAPPER.readTree(event.cloudTrailEvent()).path("userIdentity").path("sessionContext");
                }
            }
        }
        throw new AssertionError("no ListRoles recorded for " + credentials.accessKeyId());
    }

    private void iamCall(String action, String... params) {
        String auth = "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                + "/20260916/us-east-1/iam/aws4_request, SignedHeaders=host, Signature=abc";
        RequestSpecification request = given().port(baseUri.getPort())
                .header("Authorization", auth).contentType("application/x-www-form-urlencoded")
                .formParam("Action", action);
        for (int i = 0; i < params.length; i += 2) {
            request = request.formParam(params[i], params[i + 1]);
        }
        request.post("/").then().statusCode(200);
    }
}
