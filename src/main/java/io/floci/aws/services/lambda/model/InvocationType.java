package io.floci.aws.services.lambda.model;

import static io.floci.aws.core.common.Strings.blankToNull;

public enum InvocationType {
    RequestResponse,
    Event,
    DryRun;

    public static InvocationType parse(String value) {
        String type = blankToNull(value);
        if (type == null) {
            return RequestResponse;
        }
        return switch (type) {
            case "Event" -> Event;
            case "DryRun" -> DryRun;
            default -> RequestResponse;
        };
    }
}
