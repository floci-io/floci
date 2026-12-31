package io.floci.aws.testing;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.Totp;
import io.floci.aws.testutil.ExecuteApiRequestSigner;
import io.restassured.filter.Filter;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static io.restassured.RestAssured.given;

/**
 * Takes an IAM user or an S3 bucket that a test created back out of the shared application, and
 * makes the users, roles and role sessions an enforcement test signs as ({@link #createUser},
 * {@link #createRole}, {@link #assumeRole}, {@link #auth}) and the SNS topics it publishes to
 * ({@link #createTopic}), registering each one's removal as it goes. A {@code @QuarkusTest} shares
 * one application with every other test class, so a fixture left behind outlives the class that
 * made it and is visible to the next class that lists users or buckets unscoped. Registered with
 * {@link PartitionCleanup} as each fixture is made.
 *
 * <p>Removal reads back what is attached and returns quietly when the resource is absent.
 * Register removal only after creation succeeds: a rejected create may refer to a resource
 * owned by another fixture. Once creation succeeds, cleanup also covers later setup failures.
 *
 * <p>The port is passed in because Quarkus points RestAssured at the application only for the
 * duration of a test method and resets the port afterwards, so a teardown has to say where the
 * application is. The test port is random, which leaves an injected {@code @TestHTTPResource}
 * URI as the only place to read it from.
 */
public final class EnforcementFixtures {

    /**
     * The name {@link #assumeRole} opens its session under, which a caller asserting on the
     * session's ARN or on {@code aws:userid} reads from here rather than spelling again. Two
     * characters because the model declares {@code roleSessionNameType} as 2 to 64.
     */
    public static final String SESSION_NAME = "sx";

    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private EnforcementFixtures() {
        // Utility class, prevent instantiation
    }

    /**
     * Deletes an IAM user, and first everything IAM wants gone before it will: inline policies,
     * access keys, group memberships, attached managed policies and any MFA device, which is
     * deactivated and then deleted as the virtual device it is. The IAM API reference lists all
     * five among the items to remove "before attempting to delete a user", and Floci answers
     * {@code DeleteConflict} for each of them.
     *
     * @param authorization an IAM-scoped header. Signing with an account id reaches that
     *                      account's namespace as its root stand-in, which is how a user outside
     *                      the default account is removed.
     */
    public static void removeUser(int port, String authorization, String userName) {
        if (iam(port, authorization, "GetUser", "UserName", userName).extract().statusCode() == 404) {
            return;
        }
        for (String policyName : iam(port, authorization, "ListUserPolicies", "UserName", userName)
                .statusCode(200).extract().xmlPath()
                .getList("ListUserPoliciesResponse.ListUserPoliciesResult.PolicyNames.member",
                        String.class)) {
            iam(port, authorization, "DeleteUserPolicy", "UserName", userName,
                    "PolicyName", policyName).statusCode(200);
        }
        for (String accessKeyId : iam(port, authorization, "ListAccessKeys", "UserName", userName)
                .statusCode(200).extract().xmlPath()
                .getList("ListAccessKeysResponse.ListAccessKeysResult.AccessKeyMetadata.member"
                        + ".AccessKeyId", String.class)) {
            iam(port, authorization, "DeleteAccessKey", "UserName", userName,
                    "AccessKeyId", accessKeyId).statusCode(200);
        }
        for (String groupName : iam(port, authorization, "ListGroupsForUser",
                "UserName", userName).statusCode(200).extract().xmlPath()
                .getList("ListGroupsForUserResponse.ListGroupsForUserResult.Groups.member"
                        + ".GroupName", String.class)) {
            iam(port, authorization, "RemoveUserFromGroup", "GroupName", groupName,
                    "UserName", userName).statusCode(200);
        }
        for (String policyArn : iam(port, authorization, "ListAttachedUserPolicies",
                "UserName", userName).statusCode(200).extract().xmlPath()
                .getList("ListAttachedUserPoliciesResponse.ListAttachedUserPoliciesResult"
                        + ".AttachedPolicies.member.PolicyArn", String.class)) {
            iam(port, authorization, "DetachUserPolicy", "UserName", userName,
                    "PolicyArn", policyArn).statusCode(200);
        }
        for (String serialNumber : iam(port, authorization, "ListMFADevices", "UserName", userName)
                .statusCode(200).extract().xmlPath()
                .getList("ListMFADevicesResponse.ListMFADevicesResult.MFADevices.member.SerialNumber",
                        String.class)) {
            iam(port, authorization, "DeactivateMFADevice", "UserName", userName,
                    "SerialNumber", serialNumber).statusCode(200);
            iam(port, authorization, "DeleteVirtualMFADevice", "SerialNumber", serialNumber).statusCode(200);
        }
        iam(port, authorization, "DeleteUser", "UserName", userName).statusCode(200);
    }

    /**
     * A virtual MFA device enabled for a user, holding the seed its codes come from so a caller
     * can present one.
     */
    public record MfaDevice(String serialNumber, String seed) {

        /** A code for the current time step, which authenticates once and is then spent. */
        public String codeNow() {
            return Totp.codeAt(seed, Totp.stepAt(Instant.now()));
        }
    }

    /**
     * Creates a virtual MFA device for {@code userName} and enables it with the two consecutive
     * codes {@code EnableMFADevice} requires, which is how a client sets one up, and returns it
     * with the seed to produce further codes from. {@link #removeUser} deactivates and deletes it
     * with the user.
     *
     * <p>The seed arrives base64-encoded, as AWS returns {@code Base32StringSeed}, and the codes
     * are computed over the base32 text inside it.
     *
     * @param authorization an IAM-scoped header for the account the user belongs to
     */
    public static MfaDevice enableMfaDevice(int port, String authorization, String userName) {
        String member = "CreateVirtualMFADeviceResponse.CreateVirtualMFADeviceResult.VirtualMFADevice.";
        XmlPath created = iam(port, authorization, "CreateVirtualMFADevice",
                "VirtualMFADeviceName", userName + "-device").statusCode(200).extract().xmlPath();
        String seed = new String(Base64.getDecoder().decode(
                created.getString(member + "Base32StringSeed").trim()), StandardCharsets.UTF_8);
        String serialNumber = created.getString(member + "SerialNumber");
        long step = Totp.stepAt(Instant.now());
        iam(port, authorization, "EnableMFADevice", "UserName", userName, "SerialNumber", serialNumber,
                "AuthenticationCode1", Totp.codeAt(seed, step - 1),
                "AuthenticationCode2", Totp.codeAt(seed, step)).statusCode(200);
        return new MfaDevice(serialNumber, seed);
    }

    /** The access key {@link #createUser} issued, with the secret a request signer needs. */
    public record UserCredentials(String accessKeyId, String secretAccessKey) {
    }

    /**
     * Creates an IAM user holding one access key, registering its {@link #removeUser} with
     * {@code cleanup} after user creation succeeds, so a later key-creation failure still removes
     * the owned user without deleting a pre-existing user after a rejected create.
     *
     * @param authorization an IAM-scoped header for the account the user belongs to, as for
     *                      {@link #removeUser}, which is handed the same one
     */
    public static UserCredentials createUser(PartitionCleanup cleanup, int port, String authorization,
                                             String userName) {
        iam(port, authorization, "CreateUser", "UserName", userName).statusCode(200);
        cleanup.register(() -> removeUser(port, authorization, userName));
        XmlPath key = iam(port, authorization, "CreateAccessKey", "UserName", userName)
                .statusCode(200).extract().xmlPath();
        return new UserCredentials(
                key.getString("CreateAccessKeyResponse.CreateAccessKeyResult.AccessKey.AccessKeyId"),
                key.getString("CreateAccessKeyResponse.CreateAccessKeyResult.AccessKey.SecretAccessKey"));
    }

    /**
     * Creates a symmetric KMS key named {@code alias} and returns the key's ARN.
     *
     * @param authorization a KMS-scoped header for the account and Region the key belongs to
     */
    public static String createKmsKeyNamed(int port, String authorization, String alias) {
        String arn = kms(port, authorization, "CreateKey", "{}").extract().jsonPath().getString("KeyMetadata.Arn");
        kms(port, authorization, "CreateAlias", JsonNodeFactory.instance.objectNode().put("AliasName", alias)
                .put("TargetKeyId", arn.substring(arn.lastIndexOf('/') + 1)).toString());
        return arn;
    }

    /**
     * The ARN of the KMS key {@code keyId} names (a key ID, key ARN, alias name or alias ARN), as DescribeKey answers.
     *
     * @param authorization a KMS-scoped header for the account and Region the key belongs to
     */
    public static String kmsKeyArn(int port, String authorization, String keyId) {
        return kms(port, authorization, "DescribeKey", JsonNodeFactory.instance.objectNode().put("KeyId", keyId)
                .toString()).extract().jsonPath().getString("KeyMetadata.Arn");
    }

    private static ValidatableResponse kms(int port, String authorization, String action, String body) {
        return given().port(port)
                .header("Authorization", authorization)
                .header("X-Amz-Target", "TrentService." + action)
                .contentType("application/x-amz-json-1.1")
                .body(body.getBytes(StandardCharsets.UTF_8))
                .when().post("/")
                .then().statusCode(200);
    }

    /**
     * Puts {@code policyDocument} inline on a user, as {@code policyName}, replacing any policy of that
     * name. The user's removal deletes it with the user.
     *
     * @param authorization an IAM-scoped header for the account the user belongs to
     */
    public static void putUserPolicy(int port, String authorization, String userName, String policyName,
                                     String policyDocument) {
        iam(port, authorization, "PutUserPolicy", "UserName", userName, "PolicyName", policyName,
                "PolicyDocument", policyDocument).statusCode(200);
    }

    /**
     * Creates a role under {@code path} that the root of its own {@code account} may assume, with
     * {@code policy} inline, registering its {@link #removeRole} with {@code cleanup} after role
     * creation succeeds and before attaching the policy, and returns the role's ARN.
     */
    public static String createRole(PartitionCleanup cleanup, int port, String account, String path,
                                    String roleName, String policy) {
        return createRole(cleanup, port, account, path, roleName, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"sts:AssumeRole"}]}"""
                .formatted(account), policy);
    }

    /**
     * Creates a role as {@link #createRole(PartitionCleanup, int, String, String, String, String)}
     * does, trusting whatever {@code trustPolicy} allows instead of its own account's root.
     */
    public static String createRole(PartitionCleanup cleanup, int port, String account, String path,
                                    String roleName, String trustPolicy, String policy) {
        String authorization = auth(account, "iam");
        iam(port, authorization, "CreateRole", "RoleName", roleName, "Path", path,
                "AssumeRolePolicyDocument", trustPolicy).statusCode(200);
        cleanup.register(() -> removeRole(port, authorization, roleName));
        iam(port, authorization, "PutRolePolicy", "RoleName", roleName, "PolicyName", "p",
                "PolicyDocument", policy).statusCode(200);
        return "arn:aws:iam::" + account + ":role" + path + roleName;
    }

    /** The temporary credentials of a role session, which a request signs with and sends as its token. */
    public record Session(String accessKeyId, String sessionToken) {
    }

    /**
     * Assumes {@code roleArn} as {@code callerAccessKeyId}, in a session named
     * {@link #SESSION_NAME}, and returns the session's credentials. The role's trust policy has to
     * admit the caller.
     */
    public static Session assumeRole(int port, String callerAccessKeyId, String roleArn) {
        SignedSession session = assumeRoleForSigning(port, callerAccessKeyId, roleArn, SESSION_NAME);
        return new Session(session.accessKeyId(), session.sessionToken());
    }

    /** A role session's credentials with their secret, for a request that has to carry a real signature. */
    public record SignedSession(String accessKeyId, String secretAccessKey, String sessionToken) {
    }

    /**
     * Assumes {@code roleArn} as {@link #assumeRole} does, in a session named {@code sessionName}, keeping the secret
     * the session signs with.
     */
    public static SignedSession assumeRoleForSigning(int port, String callerAccessKeyId, String roleArn,
                                                     String sessionName) {
        XmlPath credentials = query(port, auth(callerAccessKeyId, "sts"), "AssumeRole",
                "RoleArn", roleArn, "RoleSessionName", sessionName)
                .statusCode(200).extract().xmlPath();
        String prefix = "AssumeRoleResponse.AssumeRoleResult.Credentials.";
        return new SignedSession(credentials.getString(prefix + "AccessKeyId"),
                credentials.getString(prefix + "SecretAccessKey"), credentials.getString(prefix + "SessionToken"));
    }

    /** As above, assumed by the root of the role's own account. */
    public static SignedSession assumeRoleForSigning(int port, String roleArn, String sessionName) {
        return assumeRoleForSigning(port, AwsArnUtils.parse(roleArn).accountId(), roleArn, sessionName);
    }

    /**
     * The execute-api ARN of {@code path} of the API {@code apiId}, as {@code execute-api:Invoke} and a Lambda
     * permission's {@code SourceArn} are matched against it.
     */
    public static String executeApiArn(String region, String account, String apiId, String path) {
        return "arn:aws:execute-api:" + region + ":" + account + ":" + apiId + "/" + path;
    }

    /** A policy allowing {@code execute-api:Invoke} on {@code resource} alone. */
    public static String executeApiInvokePolicy(String resource) {
        return """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"execute-api:Invoke","Resource":"%s"}]}""".formatted(resource);
    }

    /**
     * A GET of {@code path} on an API Gateway execute endpoint, signed for {@code execute-api} in {@code region} by
     * {@code session} for real, with its session token.
     */
    public static ValidatableResponse executeApiGet(int port, String path, SignedSession session, String region)
            throws Exception {
        return given().headers(executeApiHeaders("GET", "localhost:" + port, path, null, session, region))
                .when().get(path).then();
    }

    /** As above, on the execute-api host {@code host}, which the request names in its {@code Host} header. */
    public static ValidatableResponse executeApiGetOnHost(String host, String path, SignedSession session,
                                                          String region) throws Exception {
        return given().headers(executeApiHeaders("GET", host, path, null, session, region)).header("Host", host)
                .when().get(path).then();
    }

    /**
     * As {@link #executeApiGet}, a HEAD whose signature is computed over a {@code signedVerb} request: {@code HEAD} for
     * one signed as what it is.
     */
    public static ValidatableResponse executeApiHead(int port, String path, String signedVerb, SignedSession session,
                                                     String region) throws Exception {
        return given().headers(executeApiHeaders(signedVerb, "localhost:" + port, path, null, session, region))
                .when().head(path).then();
    }

    /** As {@link #executeApiGet}, a POST of the JSON {@code body}. */
    public static ValidatableResponse executeApiPost(int port, String path, byte[] body, SignedSession session,
                                                     String region) throws Exception {
        return given().headers(executeApiHeaders("POST", "localhost:" + port, path, body, session, region))
                .contentType("application/json").body(body).when().post(path).then();
    }

    /** The headers a {@code method} of {@code path} sent to {@code host} carries, signed by {@code session} for real. */
    private static Map<String, String> executeApiHeaders(String method, String host, String path, byte[] body,
                                                         SignedSession session, String region) throws Exception {
        Map<String, String> headers = new LinkedHashMap<>(ExecuteApiRequestSigner.signedHeaders(method, path,
                Map.of(), host, body, session.accessKeyId(), session.secretAccessKey(), region, Instant.now()));
        headers.put("X-Amz-Security-Token", session.sessionToken());
        return headers;
    }

    /**
     * A SigV4 {@code Authorization} header naming {@code accessKeyId}, scoped to {@code service} in
     * {@code us-east-1}. The signature is a placeholder, so under a profile that verifies signatures
     * the request has to be signed for real instead.
     */
    public static String auth(String accessKeyId, String service) {
        return auth(accessKeyId, "us-east-1", service);
    }

    /** A placeholder signature scoped to the caller's selected region and service. */
    public static String auth(String accessKeyId, String region, String service) {
        return auth(accessKeyId, "20260629", region, service);
    }

    /** A placeholder signature retaining the date selected by an existing request fixture. */
    public static String auth(String accessKeyId, String date, String region, String service) {
        return "AWS4-HMAC-SHA256 Credential=" + accessKeyId + "/" + date + "/" + region + "/" + service
                + "/aws4_request, SignedHeaders=host, Signature=abc";
    }

    /**
     * The {@code X-Amz-*} query parameters of a SigV4 presigned request naming {@code accessKeyId},
     * scoped to {@code service} in {@code us-east-1}, to append to a path after {@code ?} or
     * {@code &}. They are dated now, so the URL has not expired, and the signature is a placeholder,
     * as {@link #auth}'s is.
     */
    public static String presignedQuery(String accessKeyId, String service) {
        return presignedQuery(accessKeyId, service, "us-east-1");
    }

    /** A presigned query scoped to the named Region, for a request signed for a regional endpoint. */
    public static String presignedQuery(String accessKeyId, String service, String region) {
        String amzDate = AMZ_DATE.format(Instant.now());
        String credential = URLEncoder.encode(
                accessKeyId + "/" + amzDate.substring(0, 8) + "/" + region + "/" + service + "/aws4_request",
                StandardCharsets.UTF_8);
        return "X-Amz-Algorithm=AWS4-HMAC-SHA256"
                + "&X-Amz-Credential=" + credential
                + "&X-Amz-Date=" + amzDate
                + "&X-Amz-Expires=3600"
                + "&X-Amz-SignedHeaders=host"
                + "&X-Amz-Signature=fakesig";
    }

    /**
     * Deletes a managed policy, and first the versions and attachments IAM wants gone before it
     * will. Returns quietly when the policy is already absent. Register removal only after
     * successfully creating the policy.
     */
    public static void removePolicy(int port, String authorization, String policyArn) {
        if (iam(port, authorization, "GetPolicy", "PolicyArn", policyArn)
                .extract().statusCode() == 404) {
            return;
        }
        iam(port, authorization, "DeletePolicy", "PolicyArn", policyArn).statusCode(200);
    }

    /**
     * Deletes a role, and first what IAM wants gone before it will: any instance profile holding
     * it, then its managed attachments and its inline policies. Each of those is refused with its
     * own {@code DeleteConflict} sentence, and the profile is reported ahead of the policies, so a
     * teardown that left one in place would be told to remedy something else.
     */
    public static void removeRole(int port, String authorization, String roleName) {
        if (iam(port, authorization, "GetRole", "RoleName", roleName)
                .extract().statusCode() == 404) {
            return;
        }
        for (String profileName : iam(port, authorization, "ListInstanceProfilesForRole",
                "RoleName", roleName).statusCode(200).extract().xmlPath()
                .getList("ListInstanceProfilesForRoleResponse.ListInstanceProfilesForRoleResult"
                        + ".InstanceProfiles.member.InstanceProfileName", String.class)) {
            iam(port, authorization, "RemoveRoleFromInstanceProfile",
                    "InstanceProfileName", profileName, "RoleName", roleName).statusCode(200);
        }
        for (String policyName : iam(port, authorization, "ListRolePolicies", "RoleName", roleName)
                .statusCode(200).extract().xmlPath()
                .getList("ListRolePoliciesResponse.ListRolePoliciesResult.PolicyNames.member",
                        String.class)) {
            iam(port, authorization, "DeleteRolePolicy", "RoleName", roleName,
                    "PolicyName", policyName).statusCode(200);
        }
        for (String policyArn : iam(port, authorization, "ListAttachedRolePolicies",
                "RoleName", roleName).statusCode(200).extract().xmlPath()
                .getList("ListAttachedRolePoliciesResponse.ListAttachedRolePoliciesResult"
                        + ".AttachedPolicies.member.PolicyArn", String.class)) {
            iam(port, authorization, "DetachRolePolicy", "RoleName", roleName,
                    "PolicyArn", policyArn).statusCode(200);
        }
        iam(port, authorization, "DeleteRole", "RoleName", roleName).statusCode(200);
    }

    /**
     * Deletes an instance profile, taking any role out of it first: AWS requires the profile to
     * hold no role before it can go, and the role is a separate resource with its own removal.
     */
    public static void removeInstanceProfile(int port, String authorization, String profileName) {
        if (iam(port, authorization, "GetInstanceProfile", "InstanceProfileName", profileName)
                .extract().statusCode() == 404) {
            return;
        }
        for (String roleName : iam(port, authorization, "GetInstanceProfile",
                "InstanceProfileName", profileName).statusCode(200).extract().xmlPath()
                .getList("GetInstanceProfileResponse.GetInstanceProfileResult.InstanceProfile"
                        + ".Roles.member.RoleName", String.class)) {
            iam(port, authorization, "RemoveRoleFromInstanceProfile",
                    "InstanceProfileName", profileName, "RoleName", roleName).statusCode(200);
        }
        iam(port, authorization, "DeleteInstanceProfile",
                "InstanceProfileName", profileName).statusCode(200);
    }

    /** Deletes a group after removing its users, inline policies and managed policy attachments. */
    public static void removeGroup(int port, String authorization, String groupName) {
        if (iam(port, authorization, "GetGroup", "GroupName", groupName)
                .extract().statusCode() == 404) {
            return;
        }
        for (String userName : iam(port, authorization, "GetGroup", "GroupName", groupName)
                .statusCode(200).extract().xmlPath()
                .getList("GetGroupResponse.GetGroupResult.Users.member.UserName", String.class)) {
            iam(port, authorization, "RemoveUserFromGroup",
                    "GroupName", groupName, "UserName", userName).statusCode(200);
        }
        for (String policyName : iam(port, authorization, "ListGroupPolicies",
                "GroupName", groupName).statusCode(200).extract().xmlPath()
                .getList("ListGroupPoliciesResponse.ListGroupPoliciesResult.PolicyNames.member",
                        String.class)) {
            iam(port, authorization, "DeleteGroupPolicy", "GroupName", groupName,
                    "PolicyName", policyName).statusCode(200);
        }
        for (String policyArn : iam(port, authorization, "ListAttachedGroupPolicies",
                "GroupName", groupName).statusCode(200).extract().xmlPath()
                .getList("ListAttachedGroupPoliciesResponse.ListAttachedGroupPoliciesResult"
                        + ".AttachedPolicies.member.PolicyArn", String.class)) {
            iam(port, authorization, "DetachGroupPolicy", "GroupName", groupName,
                    "PolicyArn", policyArn).statusCode(200);
        }
        iam(port, authorization, "DeleteGroup", "GroupName", groupName).statusCode(200);
    }

    /**
     * Deletes a virtual MFA device, a SAML provider or an OIDC provider, each named by the ARN it
     * was created with. One method because the three take the same shape: an ARN parameter, a
     * delete that needs nothing removed first, and no read that distinguishes absent from denied,
     * so a delete of something already gone is accepted rather than asserted on.
     */
    public static void removeByArn(int port, String authorization, String action,
                                   String parameter, String arn) {
        iam(port, authorization, action, parameter, arn);
    }

    /**
     * Deletes an S3 bucket after all its object versions and delete markers. Repeatedly removes
     * the first page so deleting a page cannot invalidate a continuation marker. Retained or
     * locked versions are left for the caller's cleanup to report as a failure.
     *
     * @param authorization an S3-scoped header for an identity allowed to list bucket versions,
     *                      delete object versions, and delete the bucket
     */
    public static void removeBucket(int port, String authorization, String bucket) {
        removeBucket(() -> s3(port, authorization), bucket);
    }

    /**
     * {@link #removeBucket(int, String, String)} under a profile that turns on
     * {@code floci.services.s3.enforce-auth}, where S3 verifies every header signature and a
     * fixed {@code Authorization} header is refused. Each request is signed by {@code signer}.
     *
     * @param signer a request signer, such as {@code S3RequestSigner}, for an identity allowed to
     *               list bucket versions, delete object versions, and delete the bucket
     */
    public static void removeBucket(int port, Filter signer, String bucket) {
        removeBucket(() -> given().port(port).filter(signer), bucket);
    }

    private static void removeBucket(Supplier<RequestSpecification> s3, String bucket) {
        if (s3.get().when().head("/" + bucket)
                .then().extract().statusCode() == 404) {
            return;
        }
        List<ObjectVersion> previousPage = List.of();
        while (true) {
            XmlPath listing = s3.get().queryParam("versions", "")
                    .queryParam("max-keys", 10)
                    .when().get("/" + bucket)
                    .then().statusCode(200).extract().xmlPath();
            List<ObjectVersion> page = new ArrayList<>();
            addVersions(page, listing, "Version");
            addVersions(page, listing, "DeleteMarker");
            if (page.isEmpty()) {
                break;
            }
            if (page.equals(previousPage)) {
                throw new IllegalStateException("S3 fixture purge made no progress for bucket " + bucket);
            }
            for (ObjectVersion version : page) {
                String encodedKey = URLEncoder.encode(version.key(), StandardCharsets.UTF_8)
                        .replace("+", "%20").replace("%2F", "/");
                s3.get().urlEncodingEnabled(false)
                        .queryParam("versionId", version.versionId())
                        .when().delete("/" + bucket + "/" + encodedKey)
                        .then().statusCode(204);
            }
            previousPage = page;
        }
        s3.get().when().delete("/" + bucket).then().statusCode(204);
    }

    /**
     * Replaces {@code bucket}'s policy with a single statement for {@code principalArn} covering
     * the bucket and its objects.
     */
    public static void putBucketPolicy(int port, Filter signer, String bucket, String effect,
                                       String action, String principalArn) {
        String body = policyOf("{\"Effect\":\"" + effect + "\",\"Principal\":{\"AWS\":\"" + principalArn
                + "\"},\"Action\":\"" + action + "\",\"Resource\":[\"arn:aws:s3:::" + bucket
                + "\",\"arn:aws:s3:::" + bucket + "/*\"]}");
        given().port(port).filter(signer).body(body)
                .when().put("/" + bucket + "?policy").then().statusCode(200);
    }

    /**
     * Creates a versioned bucket holding {@code present.txt}, and {@code deleted.txt} under a delete
     * marker, registering its removal with {@code cleanup} as soon as it exists, and returns its name.
     * Both objects hold a two-line CSV body, so SelectObjectContent can read {@code present.txt}.
     *
     * @param signer a request signer, such as {@code S3RequestSigner}, for an identity allowed to
     *               create, version, write to and remove the bucket
     */
    public static String createBucketWithDeleteMarker(PartitionCleanup cleanup, int port, Filter signer) {
        String bucket = "missing-list-" + UUID.randomUUID().toString().substring(0, 8);
        given().port(port).filter(signer).when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> removeBucket(port, signer, bucket));
        given().port(port).filter(signer).contentType("application/xml")
                .body("<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration>")
                .when().put("/" + bucket + "?versioning").then().statusCode(200);
        for (String key : new String[] {"present.txt", "deleted.txt"}) {
            given().port(port).filter(signer).contentType("text/plain").body("a,b\n1,2\n")
                    .when().put("/" + bucket + "/" + key).then().statusCode(200);
        }
        given().port(port).filter(signer).when().delete("/" + bucket + "/deleted.txt").then().statusCode(204);
        return bucket;
    }

    /**
     * Creates an SNS topic in the account {@code authorization} signs for, registering its deletion
     * with {@code cleanup} as soon as it exists, and returns its ARN.
     *
     * @param authorization an SNS-scoped header for the account the topic belongs to
     */
    public static String createTopic(PartitionCleanup cleanup, int port, String authorization, String name) {
        String topicArn = query(port, authorization, "CreateTopic", "Name", name)
                .statusCode(200).extract().path("CreateTopicResponse.CreateTopicResult.TopicArn");
        cleanup.register(() -> query(port, authorization, "DeleteTopic", "TopicArn", topicArn).statusCode(200));
        return topicArn;
    }

    /**
     * Replaces a topic's access policy.
     *
     * @param authorization an SNS-scoped header for the topic's owner
     */
    public static void setTopicPolicy(int port, String authorization, String topicArn, String policy) {
        query(port, authorization, "SetTopicAttributes", "TopicArn", topicArn,
                "AttributeName", "Policy", "AttributeValue", policy).statusCode(200);
    }

    /**
     * Creates an SQS queue in the account {@code authorization} signs for, registering its deletion
     * with {@code cleanup} as soon as it exists, and returns its URL.
     *
     * @param authorization an SQS-scoped header for the account the queue belongs to
     */
    public static String createQueue(PartitionCleanup cleanup, int port, String authorization, String name) {
        String queueUrl = query(port, authorization, "CreateQueue", "QueueName", name)
                .statusCode(200).extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
        cleanup.register(() -> query(port, authorization, "DeleteQueue", "QueueUrl", queueUrl).statusCode(200));
        return queueUrl;
    }

    /**
     * Replaces a queue's access policy.
     *
     * @param authorization an SQS-scoped header for the queue's owner
     */
    public static void setQueuePolicy(int port, String authorization, String queueUrl, String policy) {
        query(port, authorization, "SetQueueAttributes", "QueueUrl", queueUrl,
                "Attribute.1.Name", "Policy", "Attribute.1.Value", policy).statusCode(200);
    }

    /**
     * A queue policy that lets SNS send {@code topicArn}'s notifications, which AWS requires of every queue a topic
     * delivers to, and IAM enforcement checks.
     */
    public static String snsDeliveryPolicy(String topicArn) {
        return queueSendPolicy("{\"Service\":\"sns.amazonaws.com\"}",
                condition("ArnEquals", "aws:SourceArn", topicArn));
    }

    /**
     * A queue policy allowing {@code principal}, a statement's Principal as JSON, to send to the queue under
     * {@code condition}, a Condition block as JSON, or unconditionally when it is null.
     */
    public static String queueSendPolicy(String principal, String condition) {
        return policyOf("{\"Effect\":\"Allow\",\"Principal\":" + principal + ",\"Action\":\"sqs:SendMessage\","
                + "\"Resource\":\"*\"" + (condition == null ? "" : ",\"Condition\":" + condition) + "}");
    }

    /** A policy Condition block in which {@code operator} tests {@code key} against {@code value}. */
    public static String condition(String operator, String key, String value) {
        return "{\"" + operator + "\":{\"" + key + "\":\"" + value + "\"}}";
    }

    /** The ARN of the queue {@code queueUrl} names in {@code region}: its path ends with the account and the name. */
    public static String queueArn(String region, String queueUrl) {
        String[] path = URI.create(queueUrl).getPath().split("/");
        return AwsArnUtils.Arn.of("sqs", region, path[path.length - 2], path[path.length - 1]).toString();
    }

    /**
     * Receives one message from a queue, waiting up to {@code waitSeconds} for it, and returns its
     * body, or an empty string when none arrives.
     *
     * @param authorization an SQS-scoped header for the queue's owner
     */
    public static String receiveMessageBody(int port, String authorization, String queueUrl, int waitSeconds) {
        return query(port, authorization, "ReceiveMessage", "QueueUrl", queueUrl,
                "WaitTimeSeconds", String.valueOf(waitSeconds))
                .statusCode(200).extract().xmlPath()
                .getString("ReceiveMessageResponse.ReceiveMessageResult.Message.Body");
    }

    private static void addVersions(List<ObjectVersion> page, XmlPath listing, String element) {
        List<String> keys = listing.getList("ListVersionsResult." + element + ".Key", String.class);
        List<String> versionIds = listing.getList("ListVersionsResult." + element + ".VersionId", String.class);
        for (int i = 0; i < keys.size(); i++) {
            page.add(new ObjectVersion(keys.get(i), versionIds.get(i)));
        }
    }

    private record ObjectVersion(String key, String versionId) {
    }

    static ValidatableResponse iam(int port, String authorization, String action,
                                           String... params) {
        return query(port, authorization, action, params);
    }

    /** A Query-protocol request: the action and its parameters as form fields. */
    public static ValidatableResponse query(int port, String authorization, String action,
                                             String... params) {
        RequestSpecification request = given().port(port)
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", authorization)
                .formParam("Action", action);
        for (int i = 0; i < params.length; i += 2) {
            request = request.formParam(params[i], params[i + 1]);
        }
        return request.when().post("/").then();
    }

    /** A name for one test's resource or user: {@code prefix} and eight characters of a random UUID. */
    public static String uniqueName(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** An assume-role trust policy allowing {@code principal} (a statement's Principal as JSON) to call {@code sts:AssumeRole}. */
    public static String trustPolicy(String principal) {
        return policyOf("{\"Effect\":\"Allow\",\"Principal\":" + principal + ",\"Action\":\"sts:AssumeRole\"}");
    }

    /** An IAM policy document of {@code statements}, each as {@link #statement} gives one, joined by commas. */
    public static String policyOf(String statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}";
    }

    /** A trust policy that lets the service principal {@code service} assume the role. */
    public static String serviceTrust(String service) {
        return policyOf("{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"" + service
                + "\"},\"Action\":\"sts:AssumeRole\"}");
    }

    /** A single-action, single-resource IAM statement, ready to place in a policy's Statement array. */
    public static String statement(String effect, String action, String resource) {
        return JsonNodeFactory.instance.objectNode().put("Effect", effect).put("Action", action)
                .put("Resource", resource).toPrettyString();
    }

    /** A single-resource IAM statement of several actions, ready to place in a policy's Statement array. */
    public static String statement(String effect, List<String> actions, String resource) {
        ObjectNode statement = JsonNodeFactory.instance.objectNode().put("Effect", effect);
        actions.forEach(statement.putArray("Action")::add);
        return statement.put("Resource", resource).toPrettyString();
    }

    /** {@code action} as its service's refusal writes it: SQS in lower case, SNS with its namespace in upper case. */
    public static String written(String action) {
        return action.startsWith("sqs:") ? action.toLowerCase(Locale.ROOT) : action.replace("sns:", "SNS:");
    }

    private static RequestSpecification s3(int port, String authorization) {
        return given().port(port).header("Authorization", authorization);
    }
}
