package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.SmithyValidationErrors.Violations;
import io.floci.aws.services.ses.model.MessageThreading;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * What SES checks on a configuration set's {@code MessageThreading}, probed 2026-12-25. Floci has no
 * Mail Manager, so it cannot tell whether the rule set exists, which SES also requires.
 */
final class SesMessageThreadingRules {

    private static final String ENABLED = "ENABLED";
    private static final List<String> STATUSES = List.of(ENABLED, "DISABLED");
    private static final int MAX_PREFIX_LENGTH = 16;
    private static final int MAX_DISPLAY_NAME_LENGTH = 64;
    private static final int MIN_ARN_LENGTH = 20;
    private static final int MAX_ARN_LENGTH = 1011;
    private static final Pattern PREFIX = Pattern.compile("\\A([A-Za-z0-9]([A-Za-z0-9_-]*[A-Za-z0-9])?)?\\z");
    private static final Pattern DISPLAY_NAME = Pattern.compile("\\A[^\\r\\n\"\\\\]*\\z");
    private static final Pattern RULE_SET_ARN = Pattern.compile(
            "arn:(aws|aws-[a-z-]+):ses:[a-z]{2,4}-[a-z-]+-[0-9]:[0-9]{1,20}:mailmanager-rule-set/rs-[a-z0-9]{24,62}"); // partition-literal: MailManagerRuleSetArn in the AWS model

    private SesMessageThreadingRules() {}

    /** The constraints of the model, reported together in the order SES lists them. */
    static void requireModelConstraints(MessageThreading threading) {
        List<String> violations = new ArrayList<>();
        addStringViolations(violations, "replyToDisplayName", threading.replyToDisplayName(), DISPLAY_NAME,
                0, MAX_DISPLAY_NAME_LENGTH);
        addStringViolations(violations, "replyToLocalPartPrefix", threading.replyToLocalPartPrefix(), PREFIX,
                0, MAX_PREFIX_LENGTH);
        addStringViolations(violations, "replyRuleSetArn", threading.replyRuleSetArn(), RULE_SET_ARN,
                MIN_ARN_LENGTH, MAX_ARN_LENGTH);
        if (threading.status() != null && !STATUSES.contains(threading.status())) {
            violations.add(Violations.WITHOUT_VALUES.notInEnum(threading.status(), path("status"), STATUSES));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.badRequest(violations);
        }
    }

    static void requireStatus(MessageThreading threading) {
        if (threading.status() == null) {
            throw badRequest("MessageThreading.Status must be specified.");
        }
    }

    static void requireRuleSetWhenEnabled(MessageThreading threading) {
        if (ENABLED.equals(threading.status()) && threading.replyRuleSetArn() == null) {
            throw badRequest("MessageThreading.ReplyRuleSetArn must be specified when "
                    + "MessageThreading.Status is ENABLED.");
        }
    }

    /** A rule set of the configuration set's own partition, Region and account; an unset one passes. */
    static void requireLocalRuleSet(MessageThreading threading, String partition, String region, String accountId) {
        if (threading.replyRuleSetArn() == null) {
            return;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(threading.replyRuleSetArn());
        if (!partition.equals(arn.partition())) {
            throw badRequest("Invalid MessageThreading ReplyRuleSetArn, expected aws partition <" + partition + ">.");
        }
        if (!region.equals(arn.region())) {
            throw badRequest("Invalid MessageThreading ReplyRuleSetArn, must be in region <" + region + ">.");
        }
        if (!accountId.equals(arn.accountId())) {
            throw badRequest("Invalid MessageThreading ReplyRuleSetArn, cross account is not supported");
        }
    }

    private static void addStringViolations(List<String> violations, String member, String value, Pattern pattern,
                                            int minLength, int maxLength) {
        if (value == null) {
            return;
        }
        if (!pattern.matcher(value).matches()) {
            violations.add(Violations.WITHOUT_VALUES.pattern(path(member), value, pattern.pattern()));
        }
        String length = Violations.WITHOUT_VALUES.lengthOutOfRange(path(member), value, minLength, maxLength);
        if (length != null) {
            violations.add(length);
        }
    }

    private static String path(String member) {
        return "trackingOptions.messageThreading." + member;
    }

    private static AwsException badRequest(String message) {
        return new AwsException("BadRequestException", message, 400);
    }
}
