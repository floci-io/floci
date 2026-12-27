package io.floci.aws.services.codedeploy.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/** A revision registered with an application. The used times are null until a deployment uses it. */
@RegisterForReflection
public record ApplicationRevision(Map<String, Object> location, String description, double registerTime,
                                  Double firstUsedTime, Double lastUsedTime) {

    public ApplicationRevision usedAt(double time) {
        return new ApplicationRevision(location, description, registerTime,
                firstUsedTime == null ? time : firstUsedTime, time);
    }
}
