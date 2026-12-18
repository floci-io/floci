package io.floci.aws.services.acm;

import io.quarkus.test.junit.QuarkusTestProfile;

import java.util.Map;

/** Holds requested public certificates pending, so the pending-validation tests share one Quarkus restart. */
public class AcmPendingProfile implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
        return Map.of("floci.services.acm.validation-wait-seconds", "-1");
    }
}
