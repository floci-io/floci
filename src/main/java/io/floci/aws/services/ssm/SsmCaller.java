package io.floci.aws.services.ssm;

/**
 * Who a Parameter Store read is made as, whose permissions the requests the read has Parameter Store make need: the
 * signer of a request, as its {@code authorization} header names it, or the role {@code roleArn} an integration calls
 * Parameter Store as. A caller naming neither is checked for nothing.
 */
record SsmCaller(String authorization, String roleArn) {

    /** The signer of the request whose {@code Authorization} header is {@code authorization}, or nobody for null. */
    static SsmCaller signer(String authorization) {
        return new SsmCaller(authorization, null);
    }

    /** The role {@code roleArn}, which an integration calls Parameter Store as. */
    static SsmCaller role(String roleArn) {
        return new SsmCaller(null, roleArn);
    }

    /** Whether the caller names no one, so nothing is checked for it. */
    boolean nobody() {
        return authorization == null && roleArn == null;
    }
}
