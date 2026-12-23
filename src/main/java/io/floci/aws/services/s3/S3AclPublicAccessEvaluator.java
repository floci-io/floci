package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsCanonicalUserId;
import org.jboss.logging.Logger;

import java.util.function.Predicate;

final class S3AclPublicAccessEvaluator {

    static final String ALL_USERS_GROUP_URI = S3AclPolicy.ALL_USERS_GROUP_URI;

    private static final Logger LOG = Logger.getLogger(S3AclPublicAccessEvaluator.class);

    private S3AclPublicAccessEvaluator() {
    }

    /**
     * Whether this ACL, of a bucket ({@code onBucket}) or of an object, grants the AllUsers group a permission the S3
     * user guide's ACL overview maps to {@code action}: READ on a bucket admits listing it, READ_ACP on an object
     * reading its ACL.
     */
    static boolean aclAdmitsPublic(String acl, boolean onBucket, String action) {
        return aclAdmits(acl, onBucket, action, S3AclPolicy.Grantee::isAllUsersGroup);
    }

    /**
     * As {@link #aclAdmitsPublic}, for a grant to the canonical user {@code canonicalUserId}. Where
     * {@code ignorePublicAcls}, a public ACL ({@link #aclIsPublic}) is ignored whole, as {@link #aclAdmitsAccount}
     * ignores one.
     */
    static boolean aclAdmitsCanonicalUser(String acl, boolean onBucket, String action, String canonicalUserId,
                                          boolean ignorePublicAcls) {
        if (canonicalUserId == null || canonicalUserId.isBlank() || ignorePublicAcls && aclIsPublic(acl)) {
            return false;
        }
        return aclAdmits(acl, onBucket, action, grantee -> grantee.isCanonicalUser(canonicalUserId));
    }

    /**
     * As {@link #aclAdmitsCanonicalUser}, or, where {@code publicGroups}, for a grant to the AllUsers or
     * AuthenticatedUsers group, of which a signed caller is a member. Where not, Block Public Access ignores a public
     * ACL ({@link #aclIsPublic}) whole, its grants to a canonical user included: the S3 user guide says
     * {@code IgnorePublicAcls} "causes Amazon S3 to ignore all public ACLs on a bucket and any objects that it
     * contains".
     */
    static boolean aclAdmitsAccount(String acl, boolean onBucket, String action, String canonicalUserId,
                                    boolean publicGroups) {
        if (!publicGroups && aclIsPublic(acl)) {
            return false;
        }
        return aclAdmits(acl, onBucket, action,
                grantee -> grantee.isCanonicalUser(canonicalUserId) || publicGroups && grantee.isPublicGroup());
    }

    private static boolean aclAdmits(String acl, boolean onBucket, String action,
                                     Predicate<S3AclPolicy.Grantee> grantee) {
        if (acl == null || acl.isBlank()) {
            return false;
        }
        try {
            return S3AclPolicy.parse(acl).grants().stream()
                    .anyMatch(grant -> grantee.test(grant.grantee()) && grant.admits(onBucket, action));
        } catch (S3AclPolicy.AclParseException e) {
            LOG.debugv(e, "Failed to parse S3 ACL for {0}", action);
            return false;
        }
    }

    /**
     * Whether Block Public Access considers this ACL public: it grants any permission to the
     * AllUsers or AuthenticatedUsers predefined groups. {@code BlockPublicAcls} rejects a write
     * that submits such an ACL, and {@code IgnorePublicAcls} suppresses one already stored.
     */
    static boolean aclIsPublic(String acl) {
        if (acl == null || acl.isBlank()) {
            return false;
        }
        try {
            S3AclPolicy policy = S3AclPolicy.parse(acl);
            return policy.grants().stream().anyMatch(S3AclPolicy.Grant::grantsToPublicGroup);
        } catch (S3AclPolicy.AclParseException e) {
            LOG.debugv(e, "Failed to parse S3 ACL for public status evaluation");
            return false;
        }
    }

    /**
     * Whether an ACL grants anyone other than the owner account: every grant must name the
     * owner, whose canonical user ID is what generated ACLs carry and whose account ID is
     * accepted for ACLs written before Floci derived one. An ACL with no grants names nobody,
     * so ownership enforcement rejects it too.
     */
    static boolean aclGrantsNonOwner(String acl, String ownerAccount) {
        if (acl == null || acl.isBlank()) {
            return false;
        }
        try {
            S3AclPolicy policy = S3AclPolicy.parse(acl);
            if (policy.grants().isEmpty()) {
                return true;
            }
            String canonicalId = AwsCanonicalUserId.forAccount(ownerAccount);
            return policy.grants().stream()
                    .anyMatch(grant -> !grant.grantee().isCanonicalUser(canonicalId)
                            && !grant.grantee().isCanonicalUser(ownerAccount));
        } catch (S3AclPolicy.AclParseException e) {
            LOG.debugv(e, "Failed to parse S3 ACL for ownership enforcement");
            return true;
        }
    }
}
