package io.floci.aws.services.aps;

import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import static org.junit.jupiter.api.Assertions.assertEquals;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ApsEndpointFormatterTest {

    private static final String ID = "ws-1a2b3c4d-0000-4000-8000-000000000000";

    @Test
    void theDefaultNamesFlociOwnHostOnTheBaseUrlsSchemeAndPort() {
        assertEquals("http://aps-workspaces.us-east-1.localhost.floci.io:4566/workspaces/" + ID + "/",
                new ApsEndpointFormatter(false, null, "http://localhost:4566").format(ID, "us-east-1"));
        assertEquals("https://aps-workspaces.eu-west-1.localhost.floci.io:4566/workspaces/" + ID + "/",
                new ApsEndpointFormatter(false, null, "https://localhost:4566").format(ID, "eu-west-1"));
        assertEquals("http://aps-workspaces.us-east-1.localhost.floci.io/workspaces/" + ID + "/",
                new ApsEndpointFormatter(false, "", "http://floci").format(ID, "us-east-1"));
        assertEquals("http://aps-workspaces.us-east-1.localhost.floci.io:4566/workspaces/" + ID + "/",
                new ApsEndpointFormatter(false, null, null).format(ID, "us-east-1"));
    }

    @Test
    void aHostnameReplacesTheSuffixUnlessItIsAnAddress() {
        assertEquals("http://aps-workspaces.us-east-1.floci.internal:4566/workspaces/" + ID + "/",
                new ApsEndpointFormatter(false, "floci.internal", "http://localhost:4566").format(ID, "us-east-1"));
        assertEquals("http://aps-workspaces.us-east-1.localhost.floci.io:4566/workspaces/" + ID + "/",
                new ApsEndpointFormatter(false, "10.0.0.5", "http://localhost:4566").format(ID, "us-east-1"));
    }

    @Test
    void theAwsStrategyKeepsAwsFormInTheRegionsPartition() {
        assertEquals("https://aps-workspaces.us-east-1.amazonaws.com/workspaces/" + ID + "/",
                new ApsEndpointFormatter(true, "floci.internal", "http://localhost:4566").format(ID, "us-east-1"));
        assertEquals("https://aps-workspaces.cn-north-1.amazonaws.com.cn/workspaces/" + ID + "/",
                new ApsEndpointFormatter(true, null, null).format(ID, "cn-north-1"));
    }
}
