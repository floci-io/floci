package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsCanonicalUserId;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * Under IAM enforcement alone, which decides a signed request before S3 sees it, the operations botocore's S3 model
 * says only an identity in the bucket owner's account may call: "the calling identity must both have the
 * GetBucketPolicy permissions on the specified bucket and belong to the bucket owner's account", and "If you have the
 * correct permissions, but you're not using an identity that belongs to the bucket owner's account, Amazon S3 returns
 * a 405 Method Not Allowed error".
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class S3BucketPolicyOwnerAccountIamIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER_ACCOUNT = "333344445555";
    private static final String OTHER_ACCOUNT = "444455556666";
    private static final DateTimeFormatter AMZ_DATE_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI endpoint;

    /**
     * A caller from another account is refused the bucket policy with 403 while IAM refuses it, and with 405 Method
     * Not Allowed once the owner's bucket policy grants it what its own policy allows, while the owner's root reads it.
     */
    @Test
    void aCallerFromAnotherAccountThatIamAllowsIsToldMethodNotAllowed() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "policy-owner-iam-" + suffix;
        String userName = "policy-owner-iam-user-" + suffix;
        String actions = "[\"s3:GetBucketPolicy\",\"s3:PutBucketPolicy\",\"s3:DeleteBucketPolicy\"]";
        createBucketAsRoot(bucket, OWNER_ACCOUNT);
        String userAuthorization = EnforcementFixtures.auth(OTHER_ACCOUNT, "iam");
        String accessKeyId = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), userAuthorization, userName)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), userAuthorization, userName, "BucketPolicyAccess", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":%s,"Resource":"arn:aws:s3:::%s"}
                ]}""".formatted(actions, bucket));

        given()
                .header("Authorization", auth(accessKeyId, "s3"))
        .when()
                .get("/" + bucket + "?policy")
        .then()
                .statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"));

        String grant = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:user/%s"},"Action":%s,
                   "Resource":"arn:aws:s3:::%s"}
                ]}""".formatted(OTHER_ACCOUNT, userName, actions, bucket);
        putBucketPolicy(bucket, grant, OWNER_ACCOUNT);

        given()
                .header("Authorization", auth(accessKeyId, "s3"))
        .when()
                .get("/" + bucket + "?policy")
        .then()
                .statusCode(405)
                .body("Error.Code", equalTo("MethodNotAllowed"));
        given()
                .header("Authorization", auth(accessKeyId, "s3"))
                .contentType("application/json")
                .body(grant)
        .when()
                .put("/" + bucket + "?policy")
        .then()
                .statusCode(405)
                .body("Error.Code", equalTo("MethodNotAllowed"));
        given()
                .header("Authorization", auth(accessKeyId, "s3"))
        .when()
                .delete("/" + bucket + "?policy")
        .then()
                .statusCode(405)
                .body("Error.Code", equalTo("MethodNotAllowed"));
        given()
                .header("Authorization", auth(OWNER_ACCOUNT, "s3"))
        .when()
                .get("/" + bucket + "?policy")
        .then()
                .statusCode(200)
                .body(containsString("s3:DeleteBucketPolicy"));
    }

    /**
     * Another account's root, which no policy of its own limits, still needs the bucket's policy to grant it, as any
     * principal of another account does: it is refused listing, reading, writing and copying from a bucket whose
     * policy names it nowhere, and served once the policy grants its account.
     */
    @Test
    void anotherAccountsRootIsServedOnlyWhatTheBucketPolicyGrantsIt() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "root-owner-" + suffix;
        String ownBucket = "root-other-" + suffix;
        createBucketAsRoot(bucket, OWNER_ACCOUNT);
        createBucketAsRoot(ownBucket, OTHER_ACCOUNT);
        removeObjectAfter(bucket, "owned.txt", OWNER_ACCOUNT);
        removeObjectAfter(bucket, "other.txt", OWNER_ACCOUNT);
        removeObjectAfter(ownBucket, "copied.txt", OTHER_ACCOUNT);
        given().header("Authorization", auth(OWNER_ACCOUNT, "s3")).body("owner")
                .put("/" + bucket + "/owned.txt").then().statusCode(200);

        assertOtherRootServed(bucket, ownBucket, 403);

        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%1$s:root"},
                   "Action":["s3:ListBucket","s3:GetObject","s3:PutObject"],
                   "Resource":["arn:aws:s3:::%2$s","arn:aws:s3:::%2$s/*"]}
                ]}""".formatted(OTHER_ACCOUNT, bucket), OWNER_ACCOUNT);

        assertOtherRootServed(bucket, ownBucket, 200);
    }

    /**
     * An ACL grants accounts as a bucket policy naming them does: another account's root reads an object whose ACL
     * grants AllUsers READ, and copies it into a bucket of its own, and an IAM user of that account reads it only once
     * a policy of its own allows it. Block Public Access ignoring the bucket's public ACLs, or a bucket policy denying
     * the read, refuses the root again.
     */
    @Test
    void aPublicReadAclServesAnotherAccountAsAPolicyNamingItsAccountDoes() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "acl-public-" + suffix;
        String userName = "acl-public-user-" + suffix;
        String ownBucket = "acl-public-own-" + suffix;
        createBucketWithAcls(bucket);
        createBucketAsRoot(ownBucket, OTHER_ACCOUNT);
        removeObjectAfter(ownBucket, "copied.txt", OTHER_ACCOUNT);
        removeObjectAfter(bucket, "public.txt", OWNER_ACCOUNT);
        removeObjectAfter(bucket, "private.txt", OWNER_ACCOUNT);
        String owner = auth(OWNER_ACCOUNT, "s3");
        given().header("Authorization", owner).header("x-amz-acl", "public-read").body("public")
                .put("/" + bucket + "/public.txt").then().statusCode(200);
        given().header("Authorization", owner).body("private").put("/" + bucket + "/private.txt")
                .then().statusCode(200);
        String other = auth(OTHER_ACCOUNT, "s3");

        given().header("Authorization", other).get("/" + bucket + "/public.txt").then().statusCode(200);
        given().header("Authorization", other).get("/" + bucket + "/private.txt").then().statusCode(403);
        given().header("Authorization", other).get("/" + bucket).then().statusCode(403);
        given().header("Authorization", other).header("x-amz-copy-source", "/" + bucket + "/public.txt")
                .put("/" + ownBucket + "/copied.txt").then().statusCode(200);
        given().header("Authorization", other).header("x-amz-copy-source", "/" + bucket + "/private.txt")
                .put("/" + ownBucket + "/copied.txt").then().statusCode(403);

        String userAuthorization = EnforcementFixtures.auth(OTHER_ACCOUNT, "iam");
        String user = auth(EnforcementFixtures.createUser(cleanup, endpoint.getPort(), userAuthorization, userName)
                .accessKeyId(), "s3");
        given().header("Authorization", user).get("/" + bucket + "/public.txt").then().statusCode(403);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), userAuthorization, userName, "Read", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*"}
                ]}""".formatted(bucket));
        given().header("Authorization", user).get("/" + bucket + "/public.txt").then().statusCode(200);

        given().header("Authorization", owner)
                .body("<PublicAccessBlockConfiguration><IgnorePublicAcls>true</IgnorePublicAcls>"
                        + "</PublicAccessBlockConfiguration>")
                .put("/" + bucket + "?publicAccessBlock").then().statusCode(200);
        given().header("Authorization", other).get("/" + bucket + "/public.txt").then().statusCode(403);
        given().header("Authorization", owner).delete("/" + bucket + "?publicAccessBlock").then().statusCode(204);
        given().header("Authorization", other).get("/" + bucket + "/public.txt").then().statusCode(200);

        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Deny","Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/public.txt"}
                ]}""".formatted(bucket), OWNER_ACCOUNT);
        given().header("Authorization", other).get("/" + bucket + "/public.txt").then().statusCode(403);
    }

    /**
     * {@code RestrictPublicBuckets} on a bucket whose policy is public "blocks all cross-account access" to it and
     * "also rejects all anonymous (or unsigned) calls", so an object's public READ grant serves neither another
     * account's root nor an anonymous caller, while the owner still reads it. The setting "only applies to buckets that
     * have public policies": once the policy is gone, the grant serves both again.
     */
    @Test
    void restrictPublicBucketsWithholdsAPublicReadAclFromOtherAccountsAndAnonymousCallers() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "acl-restricted-" + suffix;
        createBucketWithAcls(bucket);
        removeObjectAfter(bucket, "public.txt", OWNER_ACCOUNT);
        String owner = auth(OWNER_ACCOUNT, "s3");
        given().header("Authorization", owner).header("x-amz-acl", "public-read").body("public")
                .put("/" + bucket + "/public.txt").then().statusCode(200);
        String other = auth(OTHER_ACCOUNT, "s3");
        given().header("Authorization", other).get("/" + bucket + "/public.txt").then().statusCode(200);
        given().get("/" + bucket + "/public.txt").then().statusCode(200);

        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":"*","Action":"s3:ListBucket","Resource":"arn:aws:s3:::%s"}
                ]}""".formatted(bucket), OWNER_ACCOUNT);
        given().header("Authorization", owner)
                .body("<PublicAccessBlockConfiguration><RestrictPublicBuckets>true</RestrictPublicBuckets>"
                        + "</PublicAccessBlockConfiguration>")
                .put("/" + bucket + "?publicAccessBlock").then().statusCode(200);

        given().header("Authorization", other).get("/" + bucket + "/public.txt").then().statusCode(403);
        given().get("/" + bucket + "/public.txt").then().statusCode(403);
        given().header("Authorization", owner).get("/" + bucket + "/public.txt").then().statusCode(200);

        given().header("Authorization", owner).delete("/" + bucket + "?policy").then().statusCode(204);
        given().header("Authorization", other).get("/" + bucket + "/public.txt").then().statusCode(200);
        given().get("/" + bucket + "/public.txt").then().statusCode(200);
    }

    /**
     * The user guide's example of a bucket policy holding both public and non-public grants: with a statement granting
     * another account and one granting the public, {@code RestrictPublicBuckets} "disables access by" that account,
     * "even though the policy delegates access to a specific account", and "any denial resulting from the
     * RestrictPublicBuckets setting is explicit". The account is outside the owner's organization, so the refusal
     * is the generic {@code Access Denied}. Without the public statement the policy "doesn't qualify as public" and
     * the account "regains access to the bucket, even if you leave RestrictPublicBuckets enabled".
     */
    @Test
    void restrictPublicBucketsRefusesAnAccountAPublicPolicyDelegatesTo() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "policy-restricted-" + suffix;
        createBucketWithAcls(bucket);
        removeObjectAfter(bucket, "shared.txt", OWNER_ACCOUNT);
        String owner = auth(OWNER_ACCOUNT, "s3");
        given().header("Authorization", owner).body("shared").put("/" + bucket + "/shared.txt").then().statusCode(200);
        String delegated = """
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"s3:GetObject",
                   "Resource":"arn:aws:s3:::%s/*"}""".formatted(OTHER_ACCOUNT, bucket);
        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[%s,
                  {"Effect":"Allow","Principal":"*","Action":"s3:ListBucket","Resource":"arn:aws:s3:::%s"}
                ]}""".formatted(delegated, bucket), OWNER_ACCOUNT);
        given().header("Authorization", owner)
                .body("<PublicAccessBlockConfiguration><RestrictPublicBuckets>true</RestrictPublicBuckets>"
                        + "</PublicAccessBlockConfiguration>")
                .put("/" + bucket + "?publicAccessBlock").then().statusCode(200);
        String other = auth(OTHER_ACCOUNT, "s3");

        given().header("Authorization", other).get("/" + bucket + "/shared.txt").then().statusCode(403);
        given().header("Authorization", owner).get("/" + bucket + "/shared.txt").then().statusCode(200);

        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[%s]}""".formatted(delegated), OWNER_ACCOUNT);
        given().header("Authorization", other).get("/" + bucket + "/shared.txt").then().statusCode(200);
    }

    /**
     * {@code RestrictPublicBuckets} "blocks all cross-account access to the access point or bucket (except by AWS
     * service principals)" whose policy is public: an access point whose policy grants another account beside a public
     * statement refuses that account, its owner still reading through it, and the account reads once the public
     * statement goes. The bucket delegates to its account's access points, so only the access point's own setting and
     * policy decide.
     */
    @Test
    void restrictPublicBucketsOnAnAccessPointRefusesAnAccountItsPublicPolicyDelegatesTo() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "ap-restricted-" + suffix;
        String name = "ap-restricted-" + suffix;
        createBucketWithAcls(bucket);
        removeObjectAfter(bucket, "shared.txt", OWNER_ACCOUNT);
        String owner = auth(OWNER_ACCOUNT, "s3");
        given().header("Authorization", owner).body("shared").put("/" + bucket + "/shared.txt").then().statusCode(200);
        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"*"},"Action":"*",
                  "Resource":["arn:aws:s3:::%1$s","arn:aws:s3:::%1$s/*"],
                  "Condition":{"StringEquals":{"s3:DataAccessPointAccount":"%2$s"}}}]}"""
                .formatted(bucket, OWNER_ACCOUNT), OWNER_ACCOUNT);
        String alias = createAccessPoint(name, bucket, "<PublicAccessBlockConfiguration>"
                + "<BlockPublicPolicy>false</BlockPublicPolicy><RestrictPublicBuckets>true</RestrictPublicBuckets>"
                + "</PublicAccessBlockConfiguration>");
        String arn = "arn:aws:s3:" + REGION + ":" + OWNER_ACCOUNT + ":accesspoint/" + name;
        String delegated = """
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"s3:GetObject",
                   "Resource":"%s/object/*"}""".formatted(OTHER_ACCOUNT, arn);
        putAccessPointPolicy(name, """
                {"Version":"2012-10-17","Statement":[%s,
                  {"Effect":"Allow","Principal":"*","Action":"s3:ListBucket","Resource":"%s"}
                ]}""".formatted(delegated, arn));
        String other = auth(OTHER_ACCOUNT, "s3");

        given().header("Authorization", other).get("/" + alias + "/shared.txt").then().statusCode(403);
        given().header("Authorization", owner).get("/" + alias + "/shared.txt").then().statusCode(200);

        putAccessPointPolicy(name, """
                {"Version":"2012-10-17","Statement":[%s]}""".formatted(delegated));
        given().header("Authorization", other).get("/" + alias + "/shared.txt").then().statusCode(200);
    }

    /**
     * A bucket ACL granting another account's canonical user READ and WRITE lets that account's root list the bucket
     * and create objects in it, and overwrite and delete the ones it created, but not the owner's: the ACL overview
     * lets WRITE delete or overwrite only "for the bucket and object owners of existing objects". A DeleteObjects
     * naming both deletes the account's own and answers the owner's with AccessDenied.
     */
    @Test
    void aBucketAclGrantingAnotherAccountLetsItsRootListCreateAndDeleteItsOwnObjects() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "acl-account-" + suffix;
        createBucketWithAcls(bucket);
        removeObjectAfter(bucket, "owned.txt", OWNER_ACCOUNT);
        removeObjectAfter(bucket, "fresh.txt", OWNER_ACCOUNT);
        String owner = auth(OWNER_ACCOUNT, "s3");
        given().header("Authorization", owner).body("owner").put("/" + bucket + "/owned.txt").then().statusCode(200);
        String other = auth(OTHER_ACCOUNT, "s3");

        given().header("Authorization", other).get("/" + bucket).then().statusCode(403);
        given().header("Authorization", other).body("other").put("/" + bucket + "/fresh.txt").then().statusCode(403);

        String grantee = "id=\"" + AwsCanonicalUserId.forAccount(OTHER_ACCOUNT) + "\"";
        given().header("Authorization", owner).header("x-amz-grant-read", grantee).header("x-amz-grant-write", grantee)
                .put("/" + bucket + "?acl").then().statusCode(200);

        given().header("Authorization", other).get("/" + bucket).then().statusCode(200);
        given().header("Authorization", other).body("other").put("/" + bucket + "/fresh.txt").then().statusCode(200);
        given().header("Authorization", other).body("again").put("/" + bucket + "/fresh.txt").then().statusCode(200);
        given().header("Authorization", other).body("other").put("/" + bucket + "/owned.txt").then().statusCode(403);

        given().header("Authorization", other).delete("/" + bucket + "/owned.txt").then().statusCode(403);
        given().header("Authorization", other).delete("/" + bucket + "/fresh.txt").then().statusCode(204);
        given().header("Authorization", owner).get("/" + bucket + "/owned.txt").then().statusCode(200);
        given().header("Authorization", owner).get("/" + bucket + "/fresh.txt").then().statusCode(404);

        given().header("Authorization", other).body("other").put("/" + bucket + "/fresh.txt").then().statusCode(200);
        given().header("Authorization", other).contentType("application/xml")
                .body("<Delete><Object><Key>fresh.txt</Key></Object><Object><Key>owned.txt</Key></Object></Delete>")
                .post("/" + bucket + "?delete").then().statusCode(200)
                .body(containsString("<Deleted><Key>fresh.txt</Key>"))
                .body(containsString("<Key>owned.txt</Key><Code>AccessDenied</Code>"));
        given().header("Authorization", owner).get("/" + bucket + "/owned.txt").then().statusCode(200);
    }

    /**
     * A deletion a bucket policy allows on its own does not rest on the WRITE grant beside it, so nothing checks the
     * grant again when it runs: a DeleteObjects naming the account's own object twice deletes it on both entries.
     */
    @Test
    void aDeletionTheBucketPolicyAllowsDoesNotRestOnTheWriteGrant() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "acl-policy-" + suffix;
        createBucketWithAcls(bucket);
        removeObjectAfter(bucket, "twice.txt", OWNER_ACCOUNT);
        String owner = auth(OWNER_ACCOUNT, "s3");
        String other = auth(OTHER_ACCOUNT, "s3");
        String grantee = "id=\"" + AwsCanonicalUserId.forAccount(OTHER_ACCOUNT) + "\"";
        given().header("Authorization", owner).header("x-amz-grant-write", grantee)
                .put("/" + bucket + "?acl").then().statusCode(200);
        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%1$s:root"},
                   "Action":"s3:DeleteObject","Resource":"arn:aws:s3:::%2$s/*"}
                ]}""".formatted(OTHER_ACCOUNT, bucket), OWNER_ACCOUNT);
        given().header("Authorization", other).body("other").put("/" + bucket + "/twice.txt").then().statusCode(200);

        given().header("Authorization", other).contentType("application/xml")
                .body("<Delete><Object><Key>twice.txt</Key></Object><Object><Key>twice.txt</Key></Object></Delete>")
                .post("/" + bucket + "?delete").then().statusCode(200)
                .body(not(containsString("<Error>")))
                .body(containsString("<Deleted><Key>twice.txt</Key>"));
        given().header("Authorization", owner).get("/" + bucket + "/twice.txt").then().statusCode(404);
    }

    /** Creates the bucket as the owner's root with ACLs enabled and no Block Public Access, removing it as it ends. */
    private void createBucketWithAcls(String bucket) {
        createBucketAsRoot(bucket, OWNER_ACCOUNT);
        String owner = auth(OWNER_ACCOUNT, "s3");
        given().header("Authorization", owner).delete("/" + bucket + "?publicAccessBlock").then().statusCode(204);
        given().header("Authorization", owner)
                .body("<OwnershipControls><Rule><ObjectOwnership>ObjectWriter</ObjectOwnership></Rule>"
                        + "</OwnershipControls>")
                .put("/" + bucket + "?ownershipControls").then().statusCode(200);
    }

    private static void assertOtherRootServed(String bucket, String ownBucket, int status) {
        String other = auth(OTHER_ACCOUNT, "s3");
        given().header("Authorization", other).get("/" + bucket).then().statusCode(status);
        given().header("Authorization", other).get("/" + bucket + "/owned.txt").then().statusCode(status);
        given().header("Authorization", other).body("other").put("/" + bucket + "/other.txt")
                .then().statusCode(status);
        given().header("Authorization", other).header("x-amz-copy-source", "/" + bucket + "/owned.txt")
                .put("/" + ownBucket + "/copied.txt").then().statusCode(status);
    }

    /** Deletes {@code key} from {@code bucket} as root in {@code accountId} as the test ends, before its bucket. */
    private void removeObjectAfter(String bucket, String key, String accountId) {
        cleanup.register(() -> given().header("Authorization", auth(accountId, "s3")).delete("/" + bucket + "/" + key));
    }

    /** Creates the bucket as root in {@code accountId}, removing it as the test ends. */
    private void createBucketAsRoot(String bucket, String accountId) {
        given()
                .header("Authorization", auth(accountId, "s3"))
        .when()
                .put("/" + bucket)
        .then()
                .statusCode(200);
        cleanup.register(() -> given().header("Authorization", auth(accountId, "s3")).delete("/" + bucket));
    }

    /**
     * Creates the access point {@code name} on {@code bucket} as the owner's root with the given members, removing it
     * as the test ends, before its bucket, and answers its alias.
     */
    private String createAccessPoint(String name, String bucket, String members) {
        String created = given().header("Authorization", auth(OWNER_ACCOUNT, "s3"))
                .header("x-amz-account-id", OWNER_ACCOUNT).contentType("application/xml")
                .body("""
                        <CreateAccessPointRequest xmlns="http://awss3control.amazonaws.com/doc/2018-08-20/">
                          <Bucket>%s</Bucket>%s
                        </CreateAccessPointRequest>""".formatted(bucket, members))
                .put("/v20180820/accesspoint/" + name).then().statusCode(200).extract().asString();
        cleanup.register(() -> given().header("Authorization", auth(OWNER_ACCOUNT, "s3"))
                .header("x-amz-account-id", OWNER_ACCOUNT).delete("/v20180820/accesspoint/" + name));
        return XmlParser.extractFirst(created, "Alias", null);
    }

    private static void putAccessPointPolicy(String name, String policyDocument) {
        given().header("Authorization", auth(OWNER_ACCOUNT, "s3")).header("x-amz-account-id", OWNER_ACCOUNT)
                .contentType("application/xml")
                .body("""
                        <PutAccessPointPolicyRequest xmlns="http://awss3control.amazonaws.com/doc/2018-08-20/">
                          <Policy>%s</Policy>
                        </PutAccessPointPolicyRequest>""".formatted(policyDocument))
                .put("/v20180820/accesspoint/" + name + "/policy").then().statusCode(200);
    }

    private static void putBucketPolicy(String bucket, String policyDocument, String accountId) {
        given()
                .header("Authorization", auth(accountId, "s3"))
                .contentType("application/json")
                .body(policyDocument)
        .when()
                .put("/" + bucket + "?policy")
        .then()
                .statusCode(200);
    }

    private static String auth(String accessKeyId, String service) {
        String amzDate = AMZ_DATE_FMT.format(Instant.now()).substring(0, 8);
        return "AWS4-HMAC-SHA256 Credential=" + accessKeyId + "/" + amzDate + "/" + REGION + "/" + service
                + "/aws4_request, SignedHeaders=host, Signature=abc";
    }
}
