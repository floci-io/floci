package io.floci.aws.services.elbv2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

/**
 * A target deregistered from its target group that is still draining: it gets no new requests, and the ones already
 * open to it run until {@code until}, when its deregistration delay runs out and it leaves the group.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class DrainingTarget {

    private TargetDescription target;
    private Instant until;

    public DrainingTarget() {}

    public DrainingTarget(TargetDescription target, Instant until) {
        this.target = target;
        this.until = until;
    }

    public TargetDescription getTarget() { return target; }
    public void setTarget(TargetDescription target) { this.target = target; }

    public Instant getUntil() { return until; }
    public void setUntil(Instant until) { this.until = until; }
}
