package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.scheduler.model.SqsParameters;
import io.floci.aws.services.scheduler.model.Target;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** What CreateSchedule and UpdateSchedule check of the parameters of a target, in the order AWS does. */
final class TemplatedTargetParameters {

    private static final Pattern TASK_DEFINITION = Pattern.compile("task-definition/[A-Za-z0-9_-]+(:[0-9]+)?");

    private TemplatedTargetParameters() {
    }

    static void requireValid(Target target) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(target.getArn());
        if ("ecs".equals(arn.service()) && target.getEcsParameters() == null) {
            throw missing("EcsParameters");
        }
        if ("sagemaker".equals(arn.service()) && target.getSageMakerPipelineParameters() == null) {
            throw missing("SageMakerPipelineParameters");
        }
        boolean eventBridgeV2 = ScheduleInvoker.isEventBridgeV2BusArn(target.getArn());
        requireOnly(target, UniversalTargetServices.templatedParameters(arn.service(), eventBridgeV2));
        if (eventBridgeV2) {
            requireOneEventBridgeV2Kind(target);
        }
        boolean fifo = arn.resource().endsWith(".fifo");
        switch (arn.service()) {
            case "sns" -> {
                if (fifo) {
                    throw TargetErrors.unsupportedService("SNS FIFO");
                }
            }
            case "sqs" -> requireGroupIdOfAFifoQueueOnly(target.getSqsParameters(), fifo);
            case "ecs" -> requireTaskDefinition(target.getArn(), target.getEcsParameters().getTaskDefinitionArn());
            default -> { }
        }
    }

    static void requireNone(Target target) {
        requireOnly(target, Set.of());
    }

    /** AWS names the first refused member in alphabetical order. */
    private static void requireOnly(Target target, Set<String> accepted) {
        Map<String, Object> parameters = new TreeMap<>();
        parameters.put("EcsParameters", target.getEcsParameters());
        parameters.put("EventBridgeParameters", target.getEventBridgeParameters());
        parameters.put("EventBridgePutEventsV2Parameters", target.getEventBridgePutEventsV2Parameters());
        parameters.put("EventBridgePutRawEventsParameters", target.getEventBridgePutRawEventsParameters());
        parameters.put("KinesisParameters", target.getKinesisParameters());
        parameters.put("SageMakerPipelineParameters", target.getSageMakerPipelineParameters());
        parameters.put("SqsParameters", target.getSqsParameters());
        parameters.values().removeIf(Objects::isNull);
        for (String member : parameters.keySet()) {
            if (!accepted.contains(member)) {
                throw TargetErrors.validation("Parameters " + member + " not supported for the target.");
            }
        }
    }

    private static void requireOneEventBridgeV2Kind(Target target) {
        boolean events = target.getEventBridgePutEventsV2Parameters() != null;
        boolean rawEvents = target.getEventBridgePutRawEventsParameters() != null;
        if (events && rawEvents) {
            throw TargetErrors.validation("Exactly one set of target API parameters should be provided. 2 targets were "
                    + "provided.");
        }
        if (!events && !rawEvents) {
            throw missing("EventBridgePutEventsV2Parameters or EventBridgePutRawEventsParameters");
        }
        if (rawEvents && target.getInput() == null) {
            throw missing("Input");
        }
    }

    private static void requireGroupIdOfAFifoQueueOnly(SqsParameters parameters, boolean fifo) {
        if (parameters == null) {
            if (fifo) {
                throw missing("SqsParameters");
            }
            return;
        }
        if (fifo != (parameters.getMessageGroupId() != null)) {
            throw notValid("MessageGroupId");
        }
    }

    private static void requireTaskDefinition(String clusterArn, String taskDefinitionArn) {
        if (!AwsArnUtils.isArnFor(taskDefinitionArn, "ecs")) {
            throw notValid("TaskDefinitionArn");
        }
        AwsArnUtils.Arn cluster = AwsArnUtils.parse(clusterArn);
        AwsArnUtils.Arn taskDefinition = AwsArnUtils.parse(taskDefinitionArn);
        if (!TASK_DEFINITION.matcher(taskDefinition.resource()).matches()) {
            throw notValid("TaskDefinitionArn");
        }
        if (!cluster.region().equals(taskDefinition.region())) {
            throw TargetErrors.validation("Region of " + clusterArn + " does not match region of " + taskDefinitionArn
                    + ".");
        }
        if (!cluster.accountId().equals(taskDefinition.accountId())) {
            throw TargetErrors.validation("Account of " + clusterArn + " does not match account of "
                    + taskDefinitionArn + ".");
        }
    }

    private static AwsException missing(String parameters) {
        return TargetErrors.validation("Parameters not valid due to the following reason: Parameters " + parameters
                + " must be specified.");
    }

    private static AwsException notValid(String parameter) {
        return TargetErrors.validation("Parameters " + parameter + " not valid for the target.");
    }
}
