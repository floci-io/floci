package io.floci.aws.testing;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.testutil.AwsRequestSigner;
import io.restassured.response.Response;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;

/**
 * IAM calls with real SigV4 signatures, for classes that run with signature validation on (such as
 * {@link SignedIamEnforcementProfile}), where {@link EnforcementFixtures}' placeholder signatures
 * are refused. Every call is signed as the root {@code test} key.
 *
 * <p>{@link #createUser} makes an IAM user with an access key and an optional inline policy; closing the
 * returned {@link User} deletes the key, the policy and the user, so a test can hold it in a
 * try-with-resources block. {@link #createUser(IamService, PartitionCleanup, String, String, String, String)} makes
 * one in an account of the test's own, which the root {@code test} key, signing for the default account, cannot.
 */
public final class SignedIamUsers {

    private SignedIamUsers() {
    }

    /** Sends one IAM Query action, signed as the root {@code test} key, to {@code endpoint}. */
    public static Response iam(URI endpoint, String action, Map<String, String> parameters) throws Exception {
        String body = "Action=" + action + "&Version=2010-05-08&" + parameters.entrySet().stream()
                .map(entry -> URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        return given().headers(AwsRequestSigner.signedAs("test", "test", "iam")
                        .headersFor("POST", endpoint, Map.of(), body.getBytes(StandardCharsets.UTF_8)))
                .contentType("application/x-www-form-urlencoded; charset=UTF-8").body(body).post(endpoint);
    }

    /** Creates a user with one access key and no inline policy. */
    public static User createUser(URI endpoint, String namePrefix) throws Exception {
        return createUser(endpoint, namePrefix, null, null);
    }

    /**
     * Creates a user named {@code namePrefix} plus a random suffix, with one access key and the
     * inline policy {@code policyName} holding {@code policyDocument}. If a later step fails, the
     * parts already made are removed before the failure is rethrown.
     *
     * <p>The suffix is eight characters of a UUID rather than a whole one, which keeps the name
     * inside the 64 characters {@code userNameType} declares: the constraints read ahead of the
     * operation hold it to the bound AWS holds it to, where a prefix plus a whole UUID reaches 66
     * and is refused before the user is made.
     */
    public static User createUser(URI endpoint, String namePrefix, String policyName, String policyDocument)
            throws Exception {
        String name = namePrefix + UUID.randomUUID().toString().substring(0, 8);
        iam(endpoint, "CreateUser", Map.of("UserName", name)).then().statusCode(200);
        User user = new User(endpoint, name, policyName, null, null);
        try {
            Response credentials = iam(endpoint, "CreateAccessKey", Map.of("UserName", name));
            credentials.then().statusCode(200);
            user = new User(endpoint, name, policyName,
                    credentials.xmlPath().getString("CreateAccessKeyResponse.CreateAccessKeyResult.AccessKey.AccessKeyId"),
                    credentials.xmlPath().getString("CreateAccessKeyResponse.CreateAccessKeyResult.AccessKey.SecretAccessKey"));
            if (policyName != null) {
                iam(endpoint, "PutUserPolicy", Map.of("UserName", name, "PolicyName", policyName,
                        "PolicyDocument", policyDocument)).then().statusCode(200);
            }
            return user;
        } catch (Exception | AssertionError e) {
            try {
                user.close();
            } catch (Exception | AssertionError cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    /**
     * Creates the user {@code name} of {@code account} through {@code iam}, with one access key and the inline policy
     * {@code policyName} holding {@code policyDocument}; {@code cleanup} removes the key, the policy and the user
     * after the test.
     */
    public static AccessKey createUser(IamService iam, PartitionCleanup cleanup, String account, String name,
                                       String policyName, String policyDocument) {
        RequestScopes.runAs(account, () -> iam.createUser(name, "/"));
        cleanup.register(() -> RequestScopes.runAs(account, () -> iam.deleteUser(name)));
        RequestScopes.runAs(account, () -> iam.putUserPolicy(name, policyName, policyDocument));
        cleanup.register(() -> RequestScopes.runAs(account, () -> iam.deleteUserPolicy(name, policyName)));
        AccessKey key = RequestScopes.callAs(account, () -> iam.createAccessKey(name));
        cleanup.register(() -> RequestScopes.runAs(account, () -> iam.deleteAccessKey(name, key.getAccessKeyId())));
        return key;
    }

    /**
     * An IAM user made by {@link #createUser(URI, String, String, String)}; {@link #close} removes it with its key
     * and policy.
     */
    public record User(URI endpoint, String name, String policyName, String accessKeyId, String secretAccessKey)
            implements AutoCloseable {

        /** A signer for {@code service} with this user's access key, in us-east-1. */
        public AwsRequestSigner signer(String service) {
            return AwsRequestSigner.signedAs(accessKeyId, secretAccessKey, service);
        }

        @Override
        public void close() throws Exception {
            if (accessKeyId != null) {
                iam(endpoint, "DeleteAccessKey", Map.of("UserName", name, "AccessKeyId", accessKeyId))
                        .then().statusCode(200);
            }
            if (policyName != null) {
                iam(endpoint, "DeleteUserPolicy", Map.of("UserName", name, "PolicyName", policyName));
            }
            iam(endpoint, "DeleteUser", Map.of("UserName", name)).then().statusCode(200);
        }
    }
}
