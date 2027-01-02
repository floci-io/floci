package io.floci.aws.config;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AwsIdentityTest {

    @Test
    void hookScriptsGetTheLocalStackSettingsAsFlociVariables() {
        Map<String, String> environment = new AwsIdentity().initHookEnvironment(Map.of("EDGE_PORT", "4567"));

        assertEquals("4567", environment.get("FLOCI_PORT"));
    }
}
