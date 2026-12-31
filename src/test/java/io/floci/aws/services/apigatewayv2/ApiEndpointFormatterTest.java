package io.floci.aws.services.apigatewayv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.apigateway.ApiGatewayExecuteApiHostFilter;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.URI;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ApiEndpointFormatterTest {

    @Test
    void defaultsToBuiltInSuffixWithBaseUrlPort() {
        ApiEndpointFormatter formatter = new ApiEndpointFormatter(false, null, "http://localhost:4566");

        assertEquals("http://abc123.execute-api.us-east-1.localhost.floci.io:4566",
                formatter.format("abc123", "us-east-1", false));
        assertEquals("ws://abc123.execute-api.us-east-1.localhost.floci.io:4566",
                formatter.format("abc123", "us-east-1", true));
    }

    @Test
    void tlsBaseUrlSwitchesToSecureSchemes() {
        ApiEndpointFormatter formatter = new ApiEndpointFormatter(false, null, "https://localhost:4566");

        assertEquals("https://abc123.execute-api.eu-west-1.localhost.floci.io:4566",
                formatter.format("abc123", "eu-west-1", false));
        assertEquals("wss://abc123.execute-api.eu-west-1.localhost.floci.io:4566",
                formatter.format("abc123", "eu-west-1", true));
    }

    @Test
    void configuredHostnameIsTheSuffix() {
        ApiEndpointFormatter formatter = new ApiEndpointFormatter(false, "floci.internal",
                "http://floci.internal:4566");

        assertEquals("http://abc123.execute-api.us-east-1.floci.internal:4566",
                formatter.format("abc123", "us-east-1", false));
    }

    @Test
    void baseUrlHostAloneDoesNotChangeTheSuffix() {
        ApiEndpointFormatter formatter = new ApiEndpointFormatter(false, null, "http://floci:4566");

        assertEquals("http://abc123.execute-api.us-east-1.localhost.floci.io:4566",
                formatter.format("abc123", "us-east-1", false));
    }

    @Test
    void ipLiteralHostnameFallsBackToBuiltInSuffix() {
        for (String hostname : new String[] {"127.0.0.1", "192.168.1.20", "::1"}) {
            ApiEndpointFormatter formatter = new ApiEndpointFormatter(false, hostname, "http://localhost:4566");
            assertEquals("http://abc123.execute-api.us-east-1.localhost.floci.io:4566",
                    formatter.format("abc123", "us-east-1", false), hostname);
        }
    }

    @Test
    void baseUrlWithoutPortOmitsPort() {
        ApiEndpointFormatter formatter = new ApiEndpointFormatter(false, null, "https://emulator.example");

        assertEquals("https://abc123.execute-api.us-east-1.localhost.floci.io",
                formatter.format("abc123", "us-east-1", false));
    }

    @Test
    void awsStrategyKeepsPartitionHostname() {
        ApiEndpointFormatter formatter = new ApiEndpointFormatter(true, null, "http://localhost:4566");

        assertEquals("https://abc123.execute-api.us-east-1.amazonaws.com",
                formatter.format("abc123", "us-east-1", false));
        assertEquals("wss://abc123.execute-api.cn-north-1.amazonaws.com.cn",
                formatter.format("abc123", "cn-north-1", true));
    }

    @Test
    void readsStrategyAndBaseUrlFromConfig() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().apigatewayv2().endpointStrategy())
                .thenReturn(EmulatorConfig.ApiGatewayV2ServiceConfig.EndpointStrategy.AWS);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");

        assertEquals("https://abc123.execute-api.us-east-1.amazonaws.com",
                ApiEndpointFormatter.from(config).format("abc123", "us-east-1", false));
    }

    @Test
    void deepStubConfigFallsBackToFlociDefaults() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);

        assertEquals("http://abc123.execute-api.us-east-1.localhost.floci.io:4566",
                ApiEndpointFormatter.from(config).format("abc123", "us-east-1", false));
    }

    @Test
    void endpointWithOnlyBaseUrlSetIsRouted() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.hostname()).thenReturn(Optional.empty());
        when(config.effectiveBaseUrl()).thenReturn("http://floci:4566");
        String endpoint = ApiEndpointFormatter.from(config).format("abc123", "us-east-1", false);

        assertEquals("abc123", ApiGatewayExecuteApiHostFilter.extractApiId(
                URI.create(endpoint).getAuthority(), config.hostname().orElse("localhost")));
    }

    @Test
    void endpointUnderConfiguredHostnameIsRouted() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.hostname()).thenReturn(Optional.of("floci"));
        when(config.effectiveBaseUrl()).thenReturn("http://floci:4566");
        String endpoint = ApiEndpointFormatter.from(config).format("abc123", "us-east-1", false);

        assertEquals("http://abc123.execute-api.us-east-1.floci:4566", endpoint);
        assertEquals("abc123", ApiGatewayExecuteApiHostFilter.extractApiId(
                URI.create(endpoint).getAuthority(), config.hostname().orElse("localhost")));
    }
}
