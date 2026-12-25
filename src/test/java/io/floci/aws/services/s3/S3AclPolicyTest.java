package io.floci.aws.services.s3;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class S3AclPolicyTest {

    /** The URI the ACL overview represents the All Users group by, which the other ACL tests share. */
    static final String ALL_USERS_GROUP_URI = "http://acs.amazonaws.com/groups/global/AllUsers";
    private static final String AUTHENTICATED_USERS_GROUP_URI =
            "http://acs.amazonaws.com/groups/global/AuthenticatedUsers";

    @Test
    void parsesGrantFromAccessControlList() {
        S3AclPolicy policy = parse(acl(groupGrant(ALL_USERS_GROUP_URI, "READ")));

        assertEquals(1, policy.grants().size());
        S3AclPolicy.Grant grant = policy.grants().getFirst();
        assertEquals(ALL_USERS_GROUP_URI, grant.grantee().uri());
        assertEquals(S3AclPolicy.Permission.READ, grant.permission());
        assertTrue(grant.admits(false, "s3:GetObject"));
    }

    @Test
    void parsesNamespacedAcl() {
        String grant = groupGrant(ALL_USERS_GROUP_URI, "FULL_CONTROL");
        S3AclPolicy policy = parse("""
                <AccessControlPolicy xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                  <AccessControlList>
                    %s
                  </AccessControlList>
                </AccessControlPolicy>
                """.formatted(grant));

        assertEquals(1, policy.grants().size());
        assertEquals(S3AclPolicy.Permission.FULL_CONTROL, policy.grants().getFirst().permission());
        assertTrue(policy.grants().getFirst().admits(false, "s3:GetObject"));
    }

    @Test
    void parsesCanonicalUserReadGrant() {
        S3AclPolicy policy = parse(acl("""
                <Grant>
                  <Grantee xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                           xsi:type="CanonicalUser">
                    <ID>cloudfront-canonical-id</ID>
                  </Grantee>
                  <Permission>READ</Permission>
                </Grant>
                """));

        S3AclPolicy.Grant grant = policy.grants().getFirst();
        assertEquals("cloudfront-canonical-id", grant.grantee().id());
        assertTrue(grant.grantee().isCanonicalUser("cloudfront-canonical-id"));
        assertTrue(grant.admits(false, "s3:GetObject"));
    }

    @Test
    void ignoresGrantOutsideAccessControlList() {
        String grant = groupGrant(ALL_USERS_GROUP_URI, "READ");
        S3AclPolicy policy = parse("""
                <AccessControlPolicy>
                  <AccessControlList/>
                  <Metadata>
                    %s
                  </Metadata>
                </AccessControlPolicy>
                """.formatted(grant));

        assertTrue(policy.grants().isEmpty());
    }

    @Test
    void returnsEmptyPolicyForUnsupportedShape() {
        assertTrue(parse("<NotAnAcl/>").grants().isEmpty());
        assertTrue(parse("<AccessControlPolicy/>").grants().isEmpty());
    }

    @Test
    void mapsUnknownPermission() {
        S3AclPolicy policy = parse(acl(groupGrant(ALL_USERS_GROUP_URI, "DELETE")));

        assertEquals(S3AclPolicy.Permission.UNKNOWN, policy.grants().getFirst().permission());
    }

    @Test
    void rejectsMalformedAcl() {
        assertInvalidAcl("<AccessControlPolicy>");
    }

    @Test
    void rejectsDoctype() {
        assertInvalidAcl("""
                <!DOCTYPE AccessControlPolicy [
                  <!ENTITY external SYSTEM "file:///etc/passwd">
                ]>
                <AccessControlPolicy>
                  <AccessControlList/>
                </AccessControlPolicy>
                """);
    }

    private static void assertInvalidAcl(String acl) {
        assertThrows(S3AclPolicy.AclParseException.class, () -> S3AclPolicy.parse(acl));
    }

    private static S3AclPolicy parse(String acl) {
        try {
            return S3AclPolicy.parse(acl);
        } catch (S3AclPolicy.AclParseException e) {
            throw new AssertionError(e);
        }
    }

    /** S3 answers the ACL it enforces while it ignores public ACLs: the grants to the public groups left out. */
    @Test
    void theGrantsToThePublicGroupsAreLeftOutOfTheEnforcedAcl() {
        String owner = canonicalUserGrant("owner-id", "FULL_CONTROL");
        String acl = acl(owner, groupGrant(ALL_USERS_GROUP_URI, "READ"),
                groupGrant(AUTHENTICATED_USERS_GROUP_URI, "WRITE"));

        S3AclPolicy enforced = parse(S3AclPolicy.withoutPublicGroupGrants(acl));

        assertEquals(1, enforced.grants().size());
        assertTrue(enforced.grants().getFirst().grantee().isCanonicalUser("owner-id"));
        assertEquals(acl(owner), S3AclPolicy.withoutPublicGroupGrants(acl(owner)));
    }

    @Test
    void aPredefinedGroupTheGuideDoesNotCallPublicKeepsItsGrant() {
        String logDelivery = groupGrant("http://acs.amazonaws.com/groups/s3/LogDelivery", "WRITE");
        String acl = acl(logDelivery, groupGrant(AUTHENTICATED_USERS_GROUP_URI, "READ"));

        S3AclPolicy enforced = parse(S3AclPolicy.withoutPublicGroupGrants(acl));

        assertEquals(1, enforced.grants().size());
        assertEquals("http://acs.amazonaws.com/groups/s3/LogDelivery", enforced.grants().getFirst().grantee().uri());
    }

    @Test
    void aPublicGroupWrittenWithACharacterReferenceIsLeftOutToo() {
        String owner = canonicalUserGrant("owner-id", "FULL_CONTROL");
        String acl = acl(owner, groupGrant("http://acs.amazonaws.com/groups/global/All&#85;sers", "READ"));

        S3AclPolicy enforced = parse(S3AclPolicy.withoutPublicGroupGrants(acl));

        assertEquals(1, enforced.grants().size());
        assertTrue(enforced.grants().getFirst().grantee().isCanonicalUser("owner-id"));
    }

    @Test
    void theEnforcedAclKeepsItsNamespaceOwnerAndTheOtherGrants() {
        String acl = """
                <s3:AccessControlPolicy xmlns:s3="http://s3.amazonaws.com/doc/2006-03-01/">
                  <s3:Owner><s3:ID>owner-id</s3:ID><s3:DisplayName>owner</s3:DisplayName></s3:Owner>
                  <s3:AccessControlList>
                    <s3:Grant>
                      <s3:Grantee xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                          xsi:type="AmazonCustomerByEmail">
                        <s3:EmailAddress>user@example.com</s3:EmailAddress>
                      </s3:Grantee>
                      <s3:Permission>READ_ACP</s3:Permission>
                    </s3:Grant>
                    <s3:Grant>
                      <s3:Grantee xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:type="Group">
                        <s3:URI>http://acs.amazonaws.com/groups/global/AuthenticatedUsers</s3:URI>
                      </s3:Grantee>
                      <s3:Permission>READ</s3:Permission>
                    </s3:Grant>
                  </s3:AccessControlList>
                </s3:AccessControlPolicy>
                """;

        assertEquals("<AccessControlPolicy xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                + "<Owner><ID>owner-id</ID><DisplayName>owner</DisplayName></Owner><AccessControlList><Grant>"
                + "<Grantee xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xsi:type=\"AmazonCustomerByEmail\">"
                + "<EmailAddress>user@example.com</EmailAddress></Grantee><Permission>READ_ACP</Permission></Grant>"
                + "</AccessControlList></AccessControlPolicy>", S3AclPolicy.withoutPublicGroupGrants(acl));
    }

    @Test
    void anAclThatDoesNotParseIsReturnedAsStored() {
        String unreadable = "<AccessControlPolicy><AccessControlList>";

        assertEquals(unreadable, S3AclPolicy.withoutPublicGroupGrants(unreadable));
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
}
