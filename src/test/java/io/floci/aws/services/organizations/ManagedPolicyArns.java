package io.floci.aws.services.organizations;

/** The ARNs of the policies AWS manages in every organization, as AWS writes them. */
public final class ManagedPolicyArns {

    public static final String SERVICE_CONTROL_POLICIES = "arn:aws:organizations::aws:policy/service_control_policy/";
    public static final String FULL_AWS_ACCESS = SERVICE_CONTROL_POLICIES + "p-FullAWSAccess";
    public static final String RCP_FULL_AWS_ACCESS =
            "arn:aws:organizations::aws:policy/resource_control_policy/p-RCPFullAWSAccess";

    private ManagedPolicyArns() {
    }
}
