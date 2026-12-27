package io.floci.aws.services.iam;

import io.floci.aws.core.common.ServicePrincipals;

import java.util.Set;

/**
 * Who a request comes from, as a resource policy's {@code Principal} element sees it. Each kind is
 * matched only by the principal types that can name it (IAM User Guide, "AWS JSON policy elements:
 * Principal"): an IAM identity by {@code AWS}, a service by {@code Service}, and anyone by
 * {@code "*"}.
 *
 * @param type             the kind of caller
 * @param arn              an IAM caller's own ARN: the user's, or a role session's assumed-role
 *                         session ARN; null for the other kinds
 * @param roleArn          for a role session, the ARN of the role that was assumed, path included,
 *                         which a {@code Principal} naming the role identifies; null otherwise
 * @param servicePrincipal a service caller's principal name, such as {@code sns.amazonaws.com};
 *                         null for the other kinds
 * @param permissionsBoundary whether an IAM caller has a permissions boundary attached, which a
 *                         Deny's {@code NotPrincipal} never spares
 * @param regionSpecific   the principals a guide requires of a service caller in its opt-in Regions for this request
 *                         ({@link IamAuthorizedActions#optInServicePrincipals}), each of which names that Region's
 *                         callers alone; empty for a service no guide requires any of, and for the other kinds
 */
public record RequestPrincipal(Type type, String arn, String roleArn, String servicePrincipal,
                               boolean permissionsBoundary, Set<String> regionSpecific) {

    public RequestPrincipal(Type type, String arn, String roleArn, String servicePrincipal,
                            boolean permissionsBoundary) {
        this(type, arn, roleArn, servicePrincipal, permissionsBoundary, Set.of());
    }

    public enum Type { IAM, SERVICE, ANONYMOUS }

    /** An IAM user, account root or federated user, or a role session without its role's ARN. */
    public static RequestPrincipal iam(String arn) {
        return new RequestPrincipal(Type.IAM, arn, null, null, false);
    }

    /** A role session, matched by its session ARN and by the ARN of the role that was assumed. */
    public static RequestPrincipal roleSession(String sessionArn, String roleArn) {
        return new RequestPrincipal(Type.IAM, sessionArn, roleArn, null, false);
    }

    /**
     * The caller an access key resolved to: a role session when its caller ARN and principal ARN
     * differ, otherwise the IAM identity itself, and anonymous when nothing was resolved. A role
     * session carries the ARN of the role it assumed, path included, because the session ARN alone
     * names the role without its path.
     */
    public static RequestPrincipal caller(IamService.CallerArns callerArns) {
        if (callerArns == null) {
            return anonymous();
        }
        return new RequestPrincipal(Type.IAM, callerArns.callerArn(),
                callerArns.callerArn().equals(callerArns.principalArn()) ? null : callerArns.principalArn(),
                null, callerArns.permissionsBoundary());
    }

    /** An AWS service acting on its own behalf, such as SNS delivering to a queue. */
    public static RequestPrincipal service(String servicePrincipal) {
        return new RequestPrincipal(Type.SERVICE, null, null, servicePrincipal, false);
    }

    /** As {@link #service(String)}, for a request the service makes as a {@code regionSpecific} one in some Regions. */
    public static RequestPrincipal service(String servicePrincipal, Set<String> regionSpecific) {
        return new RequestPrincipal(Type.SERVICE, null, null, servicePrincipal, false, regionSpecific);
    }

    /**
     * Whether {@code named}, an entry of a policy's {@code Service} principals, names this service caller. The regional
     * and partition forms of a name are one ({@link ServicePrincipals#canonical}), except a {@link #regionSpecific}
     * one, which names only the caller of its own Region.
     */
    boolean isService(String named) {
        String name = named.trim();
        if (regionSpecific.contains(servicePrincipal) || regionSpecific.contains(name)) {
            return name.equals(servicePrincipal);
        }
        return ServicePrincipals.canonical(name).equals(ServicePrincipals.canonical(servicePrincipal));
    }

    /** A caller with no credentials. */
    public static RequestPrincipal anonymous() {
        return new RequestPrincipal(Type.ANONYMOUS, null, null, null, false);
    }

}
