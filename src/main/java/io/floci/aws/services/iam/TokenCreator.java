package io.floci.aws.services.iam;

import io.floci.aws.services.iam.model.SessionCredential;

/**
 * The caller who signed the request a token was issued for, as the token's later uses are checked for. A token
 * outlives the session it was issued in ("If calling get-authorization-token while assuming a role the token lifetime
 * is independent of the maximum session duration of the role"), so its uses are decided on the policies IAM holds now
 * for the identity the caller acted as ({@link IamService#tokenCreatorNow}) rather than on its credential, and
 * revoked as the CodeArtifact user guide says they are: "If you used long-term IAM user credentials to create the
 * access token, you must modify the user's policy to deny access, or delete the IAM user". A session's own policy goes
 * on limiting what a token issued in it is used for. A token a credential the enforcement filter lets act unchecked
 * signed for names no caller ({@link #unchecked()}).
 *
 * @param caller    the caller's ARNs, the principal keys a use is checked with; null for an unchecked caller
 * @param accountId the account the caller's request ran as, which its identity's policies are read in
 * @param session   the session the caller's credentials belonged to, or null for a long-term key
 */
public record TokenCreator(IamService.CallerArns caller, String accountId, SessionCredential session) {

    private static final TokenCreator UNCHECKED = new TokenCreator(null, null, null);

    /** A token signed for by a credential whose requests are not checked, whose uses are not checked either. */
    public static TokenCreator unchecked() {
        return UNCHECKED;
    }

    /** Whether the token's uses are let through unchecked. */
    public boolean isUnchecked() {
        return caller == null;
    }
}
