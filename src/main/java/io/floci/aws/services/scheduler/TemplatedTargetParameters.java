package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.scheduler.model.Target;

/** The parameters {@code CreateSchedule} and {@code UpdateSchedule} require of a templated target. */
final class TemplatedTargetParameters {

    private TemplatedTargetParameters() {
    }

    static void requireValid(Target target) {
        if (!ScheduleInvoker.isEventBridgeV2BusArn(target.getArn())) {
            return;
        }
        if (target.getEventBridgePutEventsV2Parameters() == null
                && target.getEventBridgePutRawEventsParameters() == null) {
            throw missing("EventBridgePutEventsV2Parameters or EventBridgePutRawEventsParameters");
        }
        if (target.getEventBridgePutRawEventsParameters() != null && target.getInput() == null) {
            throw missing("Input");
        }
    }

    private static AwsException missing(String parameters) {
        return TargetErrors.validation("Parameters not valid due to the following reason: Parameters " + parameters
                + " must be specified.");
    }
}
