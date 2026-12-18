package io.floci.aws.core.common;

import java.util.Optional;
import java.util.regex.Pattern;

/** Resource shapes shared by services; account, partition and API error rules stay with callers. */
public final class AwsArnShapes {

    private static final Pattern SQS_QUEUE_NAME = Pattern.compile("[A-Za-z0-9_-]{1,80}|[A-Za-z0-9_-]{1,75}\\.fifo");

    private static final String ASSUMED_ROLE = "assumed-role/";
    private static final String FEDERATED_USER = "federated-user/";

    private AwsArnShapes() {
    }

    public static boolean isIamRole(AwsArnUtils.Arn arn) {
        return "iam".equals(arn.service()) && arn.region().isEmpty()
                && !arn.accountId().isBlank() && arn.resource().startsWith("role/")
                && !arn.resource().substring(5).isBlank();
    }

    /** An IAM user, {@code arn:<partition>:iam::<account>:user/<path/><name>}. */
    public static boolean isIamUser(AwsArnUtils.Arn arn) {
        return isIamIdentity(arn) && arn.resource().startsWith("user/")
                && !arn.resource().substring(5).isBlank();
    }

    /**
     * A session principal, which the IAM User Guide says "include IAM role sessions or an AWS STS federated user
     * principals": {@code arn:<partition>:sts::<account>:assumed-role/<role>/<session>} or
     * {@code arn:<partition>:sts::<account>:federated-user/<name>}.
     */
    public static boolean isSessionPrincipal(AwsArnUtils.Arn arn) {
        if (!"sts".equals(arn.service()) || !arn.region().isEmpty() || arn.accountId().isBlank()) {
            return false;
        }
        String resource = arn.resource();
        if (resource.startsWith(ASSUMED_ROLE)) {
            int sessionSlash = resource.indexOf('/', ASSUMED_ROLE.length());
            return sessionSlash > ASSUMED_ROLE.length() && sessionSlash < resource.length() - 1;
        }
        return resource.startsWith(FEDERATED_USER) && resource.length() > FEDERATED_USER.length();
    }

    /** An account's root principal, {@code arn:<partition>:iam::<account>:root}. */
    public static boolean isAccountRoot(AwsArnUtils.Arn arn) {
        return isIamIdentity(arn) && "root".equals(arn.resource());
    }

    /** {@link #isAccountRoot(AwsArnUtils.Arn)} for a value that may be null or no ARN at all, which is not a root. */
    public static boolean isAccountRoot(String value) {
        return AwsArnUtils.isArn(value) && isAccountRoot(AwsArnUtils.parse(value));
    }

    /**
     * The name of the role an IAM role ARN names, without its path: {@code application} of
     * {@code role/service-role/application}. Empty when {@code arn} is not {@link #isIamRole}.
     */
    public static Optional<String> roleName(AwsArnUtils.Arn arn) {
        return isIamRole(arn) ? Optional.of(arn.resourceId()).filter(name -> !name.isBlank()) : Optional.empty();
    }

    /**
     * The role an assumed-role session ARN was minted from, in the session's own partition:
     * {@code arn:aws-cn:sts::1:assumed-role/r/s} names {@code arn:aws-cn:iam::1:role/r}. A session ARN carries
     * no path, so the role ARN has none either. Empty when {@code sessionArn} is not an STS assumed-role ARN.
     */
    public static Optional<String> assumedRoleToRoleArn(String sessionArn) {
        if (!AwsArnUtils.isArnFor(sessionArn, "sts")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(sessionArn);
        if (!parsed.resource().startsWith(ASSUMED_ROLE)) {
            return Optional.empty();
        }
        String sessionPath = parsed.resource().substring(ASSUMED_ROLE.length());
        int nextSlash = sessionPath.indexOf('/');
        String roleName = nextSlash > 0 ? sessionPath.substring(0, nextSlash) : sessionPath;
        return Optional.of(
                AwsArnUtils.Arn.global(parsed.partition(), "iam", parsed.accountId(), "role/" + roleName).toString());
    }

    private static boolean isIamIdentity(AwsArnUtils.Arn arn) {
        return "iam".equals(arn.service()) && arn.region().isEmpty() && !arn.accountId().isBlank();
    }

    public static boolean isSqsQueueName(String name) {
        return name != null && SQS_QUEUE_NAME.matcher(name).matches();
    }
}
