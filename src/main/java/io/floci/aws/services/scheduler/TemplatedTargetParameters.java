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

    private static AwsException missing(String parameters) {
        return TargetErrors.validation("Parameters not valid due to the following reason: Parameters " + parameters
                + " must be specified.");
    }
}
