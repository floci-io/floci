package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;

import java.util.Map;
import java.util.regex.Pattern;

/** What CreateSchedule and UpdateSchedule check of the ARN of a templated target, in the order AWS does. */
final class TemplatedTargetArn {

    private static final String NAME = "[A-Za-z0-9_-]+";
    private static final String DOTTED_NAME = "[A-Za-z0-9_.-]+";
    private static final Pattern PARTITION = Pattern.compile(AwsArnUtils.PARTITION_REGEX);
    private static final Pattern ACCOUNT = Pattern.compile("[0-9]{12}");

    private static final Map<String, Pattern> RESOURCES = Map.of(
            "codepipeline", Pattern.compile("[A-Za-z0-9_.@-]+"),
            "ecs", Pattern.compile("cluster/" + NAME),
            "events", Pattern.compile("event-bus/" + DOTTED_NAME + "|event-busv2/" + DOTTED_NAME + "/[a-z0-9]{25}"),
            "firehose", Pattern.compile("deliverystream/" + DOTTED_NAME),
            "kinesis", Pattern.compile("stream/" + DOTTED_NAME),
            "lambda", Pattern.compile("function:" + DOTTED_NAME + "(:(\\$LATEST|" + NAME + "))?"),
            "sagemaker", Pattern.compile("pipeline/.+"),
            "sns", Pattern.compile(NAME + "(\\.fifo)?"),
            "sqs", Pattern.compile(NAME + "(\\.fifo)?"),
            "states", Pattern.compile("stateMachine:" + DOTTED_NAME + "(:" + DOTTED_NAME + ")?"));

    private TemplatedTargetArn() {
    }

    static void requireValid(String targetArn, String region) {
        if (!AwsArnUtils.isArn(targetArn)) {
            throw wrongFormat(targetArn);
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(targetArn);
        if (!UniversalTargetServices.hasTemplatedTarget(arn.service())) {
            throw validation(arn.service() + " is not a supported service for a target.");
        }
        if (!region.equals(arn.region())) {
            throw validation("The target ARN provided does not match the current region " + region + ".");
        }
        Pattern resource = RESOURCES.get(arn.service());
        if (resource == null || !resource.matcher(arn.resource()).matches()
                || !ACCOUNT.matcher(arn.accountId()).matches() || !PARTITION.matcher(arn.partition()).matches()) {
            throw wrongFormat(targetArn);
        }
        if ("sns".equals(arn.service()) && arn.resource().endsWith(".fifo")) {
            throw validation("SNS FIFO is not a supported service for a target.");
        }
    }

    private static AwsException wrongFormat(String targetArn) {
        return validation("Parameter " + targetArn + " is not valid. Reason: Provided Arn is not in correct format.");
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
