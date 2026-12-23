package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsCanonicalUserId;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class S3AclPublicAccessEvaluatorTest {

    private static final String AUTHENTICATED_USERS_GROUP_URI =
            "http://acs.amazonaws.com/groups/global/AuthenticatedUsers";

    @Test
    void allUsersReadAclAllowsPublicRead() {
        assertTrue(publicRead(acl(
                groupGrant(S3AclPublicAccessEvaluator.ALL_USERS_GROUP_URI, "READ"))));
    }

    @Test
    void allUsersFullControlAclAllowsPublicRead() {
        assertTrue(publicRead(acl(
                groupGrant(S3AclPublicAccessEvaluator.ALL_USERS_GROUP_URI, "FULL_CONTROL"))));
    }

    @Test
    void allUsersWriteAclDoesNotAllowPublicRead() {
        assertFalse(publicRead(acl(
                groupGrant(S3AclPublicAccessEvaluator.ALL_USERS_GROUP_URI, "WRITE"))));
    }

    @Test
    void authenticatedUsersReadAclDoesNotAllowPublicRead() {
        assertFalse(publicRead(acl(
                groupGrant(AUTHENTICATED_USERS_GROUP_URI, "READ"))));
    }

    @Test
    void grantsDoNotCombineAcrossAclEntries() {
        String acl = acl(
                groupGrant(S3AclPublicAccessEvaluator.ALL_USERS_GROUP_URI, "WRITE"),
                groupGrant(AUTHENTICATED_USERS_GROUP_URI, "READ"));

        assertFalse(publicRead(acl));
    }

    @Test
    void grantsOutsideAccessControlListDoNotAllowPublicRead() {
        String acl = """
                <AccessControlPolicy>
                  <AccessControlList>
                  </AccessControlList>
                  <Metadata>
                    %s
                  </Metadata>
                </AccessControlPolicy>
                """.formatted(groupGrant(S3AclPublicAccessEvaluator.ALL_USERS_GROUP_URI, "READ"));

        assertFalse(publicRead(acl));
    }

    @Test
    void namespaceAttributesDoNotBlockPublicReadAcl() {
        String acl = """
                <AccessControlPolicy xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                  <AccessControlList>
                    <Grant>
                      <Grantee xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:type="Group">
                        <URI>%s</URI>
                      </Grantee>
                      <Permission>READ</Permission>
                    </Grant>
                  </AccessControlList>
                </AccessControlPolicy>
                """.formatted(S3AclPublicAccessEvaluator.ALL_USERS_GROUP_URI);

        assertTrue(publicRead(acl));
    }

    @Test
    void invalidAclDoesNotAllowPublicRead() {
        assertFalse(publicRead(null));
        assertFalse(publicRead(""));
        assertFalse(publicRead("<AccessControlPolicy>"));
    }

    /**
     * A grant admits what the S3 user guide's ACL overview maps its permission to, where it is granted: READ on a
     * bucket lists its objects and their versions and uploads, but reads none, and READ_ACP reads the ACL it is on.
     */
    @Test
    void aGrantAdmitsTheActionsItsPermissionMapsToWhereItIsGranted() {
        String read = acl(groupGrant(S3AclPublicAccessEvaluator.ALL_USERS_GROUP_URI, "READ"));
        String readAcp = acl(groupGrant(S3AclPublicAccessEvaluator.ALL_USERS_GROUP_URI, "READ_ACP"));
        String write = acl(groupGrant(S3AclPublicAccessEvaluator.ALL_USERS_GROUP_URI, "WRITE"));

        for (String listing : List.of("s3:ListBucket", "s3:ListBucketVersions", "s3:ListBucketMultipartUploads")) {
            assertTrue(S3AclPublicAccessEvaluator.aclAdmitsPublic(read, true, listing), listing);
        }
        assertFalse(S3AclPublicAccessEvaluator.aclAdmitsPublic(read, true, "s3:GetObject"));
        assertTrue(S3AclPublicAccessEvaluator.aclAdmitsPublic(readAcp, true, "s3:GetBucketAcl"));
        assertTrue(S3AclPublicAccessEvaluator.aclAdmitsPublic(readAcp, false, "s3:GetObjectAcl"));
        assertFalse(S3AclPublicAccessEvaluator.aclAdmitsPublic(readAcp, false, "s3:GetObject"));
        assertTrue(S3AclPublicAccessEvaluator.aclAdmitsPublic(write, true, "s3:PutObject"));
        assertFalse(S3AclPublicAccessEvaluator.aclAdmitsPublic(write, true, "s3:PutObjectTagging"));
        assertFalse(S3AclPublicAccessEvaluator.aclAdmitsPublic(write, false, "s3:PutObject"));
    }

    @Test
    void aCanonicalUsersGrantAdmitsThatUserAlone() {
        String acl = acl(canonicalUserGrant("cloudfront-canonical-id", "READ"));

        assertTrue(S3AclPublicAccessEvaluator.aclAdmitsCanonicalUser(acl, false, "s3:GetObject",
                "cloudfront-canonical-id", true));
        assertFalse(S3AclPublicAccessEvaluator.aclAdmitsCanonicalUser(acl, false, "s3:GetObject", "someone-else",
                false));
        assertFalse(S3AclPublicAccessEvaluator.aclAdmitsPublic(acl, false, "s3:GetObject"));
    }

    @Test
    void aCanonicalUsersGrantInAnIgnoredPublicAclAdmitsNothing() {
        String mixed = acl(canonicalUserGrant("cloudfront-canonical-id", "READ"),
                groupGrant(S3AclPublicAccessEvaluator.ALL_USERS_GROUP_URI, "READ"));

        assertFalse(S3AclPublicAccessEvaluator.aclAdmitsCanonicalUser(mixed, false, "s3:GetObject",
                "cloudfront-canonical-id", true));
        assertTrue(S3AclPublicAccessEvaluator.aclAdmitsCanonicalUser(mixed, false, "s3:GetObject",
                "cloudfront-canonical-id", false));
    }

    /**
     * A signed caller's account is granted what its canonical user is, and what the AllUsers and AuthenticatedUsers
     * groups are unless their grants are ignored.
     */
    @Test
    void anAccountIsGrantedWhatItsCanonicalUserAndThePublicGroupsAre() {
        String own = acl(canonicalUserGrant("account-canonical-id", "READ"));
        String everyone = acl(groupGrant(S3AclPublicAccessEvaluator.ALL_USERS_GROUP_URI, "READ"));
        String authenticated = acl(groupGrant(AUTHENTICATED_USERS_GROUP_URI, "READ"));

        assertTrue(S3AclPublicAccessEvaluator.aclAdmitsAccount(own, false, "s3:GetObject", "account-canonical-id",
                false));
        assertFalse(S3AclPublicAccessEvaluator.aclAdmitsAccount(own, false, "s3:GetObject", "someone-else", true));
        assertFalse(S3AclPublicAccessEvaluator.aclAdmitsAccount(own, false, "s3:PutObjectAcl",
                "account-canonical-id", true));
        assertTrue(S3AclPublicAccessEvaluator.aclAdmitsAccount(everyone, false, "s3:GetObject", "someone-else", true));
        assertTrue(S3AclPublicAccessEvaluator.aclAdmitsAccount(authenticated, true, "s3:ListBucket", "someone-else",
                true));
        assertFalse(S3AclPublicAccessEvaluator.aclAdmitsAccount(everyone, false, "s3:GetObject", "someone-else",
                false));
        assertFalse(S3AclPublicAccessEvaluator.aclAdmitsAccount(authenticated, true, "s3:ListBucket", "someone-else",
                false));
    }

    /**
     * Where Block Public Access ignores public ACLs, it ignores a public one whole: a canonical user's grant beside a
     * grant to either group admits nothing, and one in an ACL with no public grant still admits its account.
     */
    @Test
    void anIgnoredPublicAclGrantsItsCanonicalUsersNothingEither() {
        String mixed = acl(canonicalUserGrant("account-canonical-id", "READ"),
                groupGrant(AUTHENTICATED_USERS_GROUP_URI, "READ_ACP"));

        assertFalse(S3AclPublicAccessEvaluator.aclAdmitsAccount(mixed, false, "s3:GetObject", "account-canonical-id",
                false));
        assertTrue(S3AclPublicAccessEvaluator.aclAdmitsAccount(mixed, false, "s3:GetObject", "account-canonical-id",
                true));
        assertTrue(S3AclPublicAccessEvaluator.aclAdmitsAccount(acl(canonicalUserGrant("account-canonical-id", "READ")),
                false, "s3:GetObject", "account-canonical-id", false));
    }

    // Block Public Access asks a broader question than grant evaluation does: an ACL counts as
    // public when it grants ANY permission to AllUsers or to AuthenticatedUsers, so a
    // WRITE_ACP grant and an AuthenticatedUsers grant are both public here while neither
    // grants an anonymous caller a read.

    @Test
    void allUsersReadAclIsPublic() {
        assertTrue(S3AclPublicAccessEvaluator.aclIsPublic(acl(
                groupGrant(S3AclPublicAccessEvaluator.ALL_USERS_GROUP_URI, "READ"))));
    }

    @Test
    void authenticatedUsersAclIsPublic() {
        assertTrue(S3AclPublicAccessEvaluator.aclIsPublic(acl(
                groupGrant(AUTHENTICATED_USERS_GROUP_URI, "READ"))));
    }

    @Test
    void anyPermissionToAPublicGroupIsPublic() {
        assertTrue(S3AclPublicAccessEvaluator.aclIsPublic(acl(
                groupGrant(S3AclPublicAccessEvaluator.ALL_USERS_GROUP_URI, "WRITE_ACP"))));
        assertTrue(S3AclPublicAccessEvaluator.aclIsPublic(acl(
                groupGrant(S3AclPublicAccessEvaluator.ALL_USERS_GROUP_URI, "READ_ACP"))));
    }

    @Test
    void logDeliveryGroupAclIsNotPublic() {
        assertFalse(S3AclPublicAccessEvaluator.aclIsPublic(acl(groupGrant(
                "http://acs.amazonaws.com/groups/s3/LogDelivery", "WRITE"))));
    }

    @Test
    void ownerCanonicalUserGrantIsNotANonOwnerGrant() {
        String ownerAccount = "000000000000";
        String canonicalId = AwsCanonicalUserId.forAccount(ownerAccount);

        assertFalse(S3AclPublicAccessEvaluator.aclGrantsNonOwner(acl(
                canonicalUserGrant(canonicalId, "FULL_CONTROL")), ownerAccount));
    }

    @Test
    void ownerAccountGrantStillMatchesForAclsWrittenBeforeCanonicalIds() {
        String ownerAccount = "000000000000";

        assertFalse(S3AclPublicAccessEvaluator.aclGrantsNonOwner(acl(
                canonicalUserGrant(ownerAccount, "FULL_CONTROL")), ownerAccount));
    }

    @Test
    void anotherCanonicalUserGrantIsANonOwnerGrant() {
        String ownerAccount = "000000000000";

        assertTrue(S3AclPublicAccessEvaluator.aclGrantsNonOwner(acl(
                canonicalUserGrant(AwsCanonicalUserId.forAccount("111111111111"), "READ")),
                ownerAccount));
    }

    @Test
    void grantlessAclGrantsNonOwner() {
        assertTrue(S3AclPublicAccessEvaluator.aclGrantsNonOwner(
                "<AccessControlPolicy><AccessControlList/></AccessControlPolicy>",
                "000000000000"));
    }

    @Test
    void canonicalUserOnlyAclIsNotPublic() {
        String acl = """
                <AccessControlPolicy>
                  <AccessControlList>
                    <Grant>
                      <Grantee xsi:type="CanonicalUser"
                               xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
                        <ID>000000000000</ID>
                      </Grantee>
                      <Permission>FULL_CONTROL</Permission>
                    </Grant>
                  </AccessControlList>
                </AccessControlPolicy>
                """;

        assertFalse(S3AclPublicAccessEvaluator.aclIsPublic(acl));
    }

    @Test
    void invalidAclIsNotPublic() {
        assertFalse(S3AclPublicAccessEvaluator.aclIsPublic(null));
        assertFalse(S3AclPublicAccessEvaluator.aclIsPublic(""));
        assertFalse(S3AclPublicAccessEvaluator.aclIsPublic("<AccessControlPolicy>"));
    }

    private static boolean publicRead(String acl) {
        return S3AclPublicAccessEvaluator.aclAdmitsPublic(acl, false, "s3:GetObject");
    }

    private static String acl(String... grants) {
        return """
                <AccessControlPolicy>
                  <AccessControlList>
                    %s
                  </AccessControlList>
                </AccessControlPolicy>
                """.formatted(String.join("\n", grants));
    }

    private static String groupGrant(String groupUri, String permission) {
        return """
                <Grant>
                  <Grantee xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:type="Group">
                    <URI>%s</URI>
                  </Grantee>
                  <Permission>%s</Permission>
                </Grant>
                """.formatted(groupUri, permission);
    }

    private static String canonicalUserGrant(String id, String permission) {
        return """
                <Grant>
                  <Grantee xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:type="CanonicalUser">
                    <ID>%s</ID>
                  </Grantee>
                  <Permission>%s</Permission>
                </Grant>
                """.formatted(id, permission);
    }
}
