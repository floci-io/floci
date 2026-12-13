package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.nullValue;

class StsCloudTrailEventsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static MultivaluedMap<String, String> params(String... pairs) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            params.putSingle(pairs[i], pairs[i + 1]);
        }
        return params;
    }

    @ParameterizedTest
    @CsvSource({"AssumeRole,true,true", "AssumeRoleWithSAML,true,true", "AssumeRoleWithWebIdentity,true,true",
            "AssumeRoot,false,true", "GetFederationToken,false,true", "GetSessionToken,false,true",
            "GetCallerIdentity,true,false", "GetAccessKeyInfo,true,false", "DecodeAuthorizationMessage,true,false",
            "GetWebIdentityToken,false,false"})
    void readOnlyAndTheResultFollowTheUserGuidesTable(String action, boolean readOnly, boolean recordsResult) {
        assertThat(StsCloudTrailEvents.isReadOnly(action), equalTo(readOnly));
        assertThat(StsCloudTrailEvents.recordsResult(action), equalTo(recordsResult));
    }

    @Test
    void theMfaCodeIsLeftOutAndTheDeviceKept() {
        ObjectNode read = StsCloudTrailEvents.requestParameters("AssumeRole", params("Action", "AssumeRole",
                "RoleArn", "arn:aws:iam::111122223333:role/ops", "RoleSessionName", "night",
                "SerialNumber", "arn:aws:iam::111122223333:mfa/alice", "TokenCode", "123456",
                "DurationSeconds", "1800"), null);
        assertThat(read.path("serialNumber").asString(), equalTo("arn:aws:iam::111122223333:mfa/alice"));
        assertThat(read.has("tokenCode"), equalTo(false));
        assertThat(read.path("durationSeconds").isIntegralNumber(), equalTo(true));
    }

    @Test
    void theFederatedCallsLeaveTheirTokenAndAssertionOut() {
        ObjectNode web = StsCloudTrailEvents.requestParameters("AssumeRoleWithWebIdentity",
                params("RoleArn", "arn:aws:iam::111122223333:role/web", "RoleSessionName", "app",
                        "WebIdentityToken", "eyJhbGciOiJSUzI1NiJ9.e30.c2ln"), null);
        assertThat(web.has("webIdentityToken"), equalTo(false));
        assertThat(web.path("roleSessionName").asString(), equalTo("app"));
        ObjectNode saml = StsCloudTrailEvents.requestParameters("AssumeRoleWithSAML",
                params("RoleArn", "arn:aws:iam::111122223333:role/saml",
                        "PrincipalArn", "arn:aws:iam::111122223333:saml-provider/idp", "SAMLAssertion", "PHNhbWw+"),
                null);
        assertThat(saml.has("sAMLAssertion"), equalTo(false));
        assertThat(saml.path("principalArn").asString(), equalTo("arn:aws:iam::111122223333:saml-provider/idp"));
    }

    @Test
    void theResultIsTypedAsTheModelTypesItWithoutTheSecret() {
        String xml = """
                <AssumeRoleResponse xmlns="https://sts.amazonaws.com/doc/2011-06-15/"><AssumeRoleResult>
                  <Credentials><AccessKeyId>ASIAIOSFODNN7EXAMPLE</AccessKeyId>
                    <SecretAccessKey>wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY</SecretAccessKey>
                    <SessionToken>FwoGZXIvYXdzEXAMPLE</SessionToken>
                    <Expiration>2025-02-12T23:16:48Z</Expiration></Credentials>
                  <AssumedRoleUser><Arn>arn:aws:sts::111122223333:assumed-role/ops/night</Arn>
                    <AssumedRoleId>AROA123456789EXAMPLE:night</AssumedRoleId></AssumedRoleUser>
                  <PackedPolicySize>26</PackedPolicySize>
                  <SessionTokenUtilization>26</SessionTokenUtilization>
                  <SessionTokenSize>1096</SessionTokenSize>
                </AssumeRoleResult></AssumeRoleResponse>""";
        ObjectNode result = StsCloudTrailEvents.result("AssumeRole", xml);
        assertThat(result.path("credentials").path("expiration").asString(), equalTo("Feb 12, 2025, 11:16:48 PM"));
        assertThat(result.path("credentials").has("secretAccessKey"), equalTo(false));
        assertThat(result.path("credentials").path("sessionToken").asString(), equalTo("FwoGZXIvYXdzEXAMPLE"));
        assertThat(result.path("assumedRoleUser").path("assumedRoleId").asString(),
                equalTo("AROA123456789EXAMPLE:night"));
        assertThat(result.path("sessionTokenSize").isIntegralNumber(), equalTo(true));
        assertThat(result.path("sessionTokenSize").asInt(), equalTo(1096));
        assertThat(result.path("sessionTokenUtilization").asInt(), equalTo(26));
        assertThat(result.path("packedPolicySize").asInt(), equalTo(26));
    }

    @Test
    void anAuthorizationRefusalHasNoRequestParameters() {
        assertThat(StsCloudTrailEvents.requestParameters("AssumeRole",
                params("RoleArn", "arn:aws:iam::111122223333:role/ops", "RoleSessionName", "night"), "AccessDenied"),
                nullValue());
    }

    @Test
    void aSamlRoleSessionNamesTheRoleAndTheProvider() {
        ArrayNode resources = StsCloudTrailEvents.resources("AssumeRoleWithSAML",
                params("RoleArn", "arn:aws:iam::111122223333:role/saml",
                        "PrincipalArn", "arn:aws:iam::111122223333:saml-provider/idp"));
        assertThat(resources.size(), equalTo(2));
        assertThat(resources.get(0).path("type").asString(), equalTo("AWS::IAM::Role"));
        assertThat(resources.get(0).path("accountId").asString(), equalTo("111122223333"));
        assertThat(resources.get(1).path("type").asString(), equalTo("AWS::IAM::SAMLProvider"));
        assertThat(resources.get(1).path("ARN").asString(), equalTo("arn:aws:iam::111122223333:saml-provider/idp"));
        assertThat(StsCloudTrailEvents.resources("GetSessionToken", params()), nullValue());
    }

    @Test
    void aWebIdentityCallerIsNamedUnderItsProviderAndAudience() {
        ObjectNode result = MAPPER.createObjectNode()
                .put("provider", "https://issuer.example.com/tenant")
                .put("audience", "sts.amazonaws.com")
                .put("subjectFromWebIdentityToken", "user-42");
        String provider = "arn:aws:iam::111122223333:oidc-provider/issuer.example.com/tenant";
        ObjectNode caller = StsCloudTrailEvents.federatedCaller("AssumeRoleWithWebIdentity", result, provider);
        assertThat(caller.path("type").asString(), equalTo("WebIdentityUser"));
        assertThat(caller.path("identityProvider").asString(), equalTo(provider));
        assertThat(caller.path("principalId").asString(), equalTo(provider + ":sts.amazonaws.com:user-42"));
        assertThat(caller.path("userName").asString(), equalTo("user-42"));
    }

    @Test
    void aWebIdentityCallerOfAnIssuerIamDoesNotHoldIsNamedUnderTheIssuersName() {
        ObjectNode result = MAPPER.createObjectNode()
                .put("provider", "accounts.google.com")
                .put("audience", "app-id.apps.googleusercontent.com")
                .put("subjectFromWebIdentityToken", "user-42");
        ObjectNode caller = StsCloudTrailEvents.federatedCaller("AssumeRoleWithWebIdentity", result,
                "accounts.google.com");
        assertThat(caller.path("identityProvider").asString(), equalTo("accounts.google.com"));
        assertThat(caller.path("principalId").asString(),
                equalTo("accounts.google.com:app-id.apps.googleusercontent.com:user-42"));
    }

    @Test
    void aWebIdentityCallerWithoutAKnownProviderIsNotNamed() {
        ObjectNode result = MAPPER.createObjectNode()
                .put("provider", "accounts.google.com")
                .put("audience", "sts.amazonaws.com")
                .put("subjectFromWebIdentityToken", "user-42");
        assertThat(StsCloudTrailEvents.federatedCaller("AssumeRoleWithWebIdentity", result, null), nullValue());
    }

    @Test
    void aSamlCallerIsNamedUnderItsNameQualifier() {
        ObjectNode result = MAPPER.createObjectNode().put("subject", "alice").put("nameQualifier", "bdGOnTe=");
        ObjectNode caller = StsCloudTrailEvents.federatedCaller("AssumeRoleWithSAML", result, null);
        assertThat(caller.path("type").asString(), equalTo("SAMLUser"));
        assertThat(caller.path("principalId").asString(), equalTo("bdGOnTe=:alice"));
        assertThat(caller.path("userName").asString(), equalTo("alice"));
        assertThat(caller.path("identityProvider").asString(), equalTo("bdGOnTe="));
    }

    @Test
    void requestDetailsNameTheEndpointThatServedTheCall() {
        ObjectNode regional = StsCloudTrailEvents.additionalEventData("GetCallerIdentity",
                "sts.eu-west-3.amazonaws.com:443", "eu-west-3", 1789155634441L);
        assertThat(regional.path("RequestDetails").path("endpointType").asString(), equalTo("regional"));
        assertThat(regional.path("RequestDetails").path("awsServingRegion").asString(), equalTo("eu-west-3"));
        ObjectNode global = StsCloudTrailEvents.additionalEventData("AssumeRole", "sts.amazonaws.com", "us-east-1",
                1789155634441L);
        assertThat(global.path("RequestDetails").path("endpointType").asString(), equalTo("global"));
        assertThat(global.has("identityProviderConnectionVerificationMethod"), equalTo(false));
        assertThat(new String(Base64.getDecoder().decode(regional.path("ExtendedRequestId").asString()),
                StandardCharsets.UTF_8), matchesPattern("1:eu-west-3:S:1789155634441:R:[A-Za-z0-9]{8}"));
        assertThat(new String(Base64.getDecoder().decode(global.path("ExtendedRequestId").asString()),
                StandardCharsets.UTF_8), matchesPattern("1:us-east-1:S:1789155634441:G:[A-Za-z0-9]{8}"));
        assertThat(StsCloudTrailEvents.additionalEventData("AssumeRoleWithWebIdentity", null, "us-east-1", 0L)
                .path("identityProviderConnectionVerificationMethod").asString(), equalTo("IAMTrustStore"));
    }

    @Test
    void aSamlCallRecordsTheAssertionIdAndTheSessionName() {
        String assertion = Base64.getEncoder().encodeToString(
                ("<saml2:Assertion xmlns:saml2=\"urn:oasis:names:tc:SAML:2.0:assertion\" ID=\"_c0046cEXAMPLE\""
                        + " Version=\"2.0\"/>").getBytes(StandardCharsets.UTF_8));
        ObjectNode result = MAPPER.createObjectNode();
        result.putObject("assumedRoleUser").put("arn", "arn:aws:sts::111122223333:assumed-role/saml/alice");
        ObjectNode read = StsCloudTrailEvents.samlRequestParameters(
                StsCloudTrailEvents.requestParameters("AssumeRoleWithSAML",
                        params("RoleArn", "arn:aws:iam::111122223333:role/saml", "SAMLAssertion", assertion), null),
                params("SAMLAssertion", assertion), result);
        assertThat(read.path("sAMLAssertionID").asString(), equalTo("_c0046cEXAMPLE"));
        assertThat(read.path("roleSessionName").asString(), equalTo("alice"));
        assertThat(read.has("sAMLAssertion"), equalTo(false));
    }
}
