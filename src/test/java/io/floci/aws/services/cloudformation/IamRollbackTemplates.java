package io.floci.aws.services.cloudformation;

/** The managed policies and template properties the role and the user rollback tests share. */
final class IamRollbackTemplates {

    static final String READ_ONLY = "arn:aws:iam::aws:policy/ReadOnlyAccess";
    static final String POWER_USER = "arn:aws:iam::aws:policy/PowerUserAccess";
    static final String ADMIN = "arn:aws:iam::aws:policy/AdministratorAccess";
    /** Attached by the tests themselves, not by the stack. */
    static final String OUTSIDE = "arn:aws:iam::aws:policy/SecurityAudit";

    private IamRollbackTemplates() {
    }

    static String managed(String... arns) {
        return "\"ManagedPolicyArns\": [\"" + String.join("\", \"", arns) + "\"]";
    }

    static String inline(String... policies) {
        return "\"Policies\": [" + String.join(", ", policies) + "]";
    }

    static String policy(String name, String action) {
        return """
                {"PolicyName": "%s", "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Action": "%s", "Resource": "*"}]}}""".formatted(name, action);
    }

    static String boundary(String arn) {
        return "\"PermissionsBoundary\": \"" + arn + "\"";
    }
}
