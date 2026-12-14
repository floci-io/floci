package io.floci.aws.services.apigatewayv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.apigateway.ApiGatewayExecuteApiHostFilter;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ApiEndpointFormatterTest {

    @Test
    void defaultsToExecuteApiHostUnderBaseUrl() {
        ApiEndpointFormatter formatter = new ApiEndpointFormatter(false, "http://localhost:4566");

        assertEquals("http://abc123.execute-api.us-east-1.localhost:4566",
                formatter.format("abc123", "us-east-1", false));
        assertEquals("ws://abc123.execute-api.us-east-1.localhost:4566",
                formatter.format("abc123", "us-east-1", true));
    }

    @Test
    void tlsBaseUrlSwitchesToSecureSchemes() {
        ApiEndpointFormatter formatter = new ApiEndpointFormatter(false, "https://localhost:4566");

        assertEquals("https://abc123.execute-api.eu-west-1.localhost:4566",
                formatter.format("abc123", "eu-west-1", false));
        assertEquals("wss://abc123.execute-api.eu-west-1.localhost:4566",
                formatter.format("abc123", "eu-west-1", true));
    }

    @Test
    void configuredHostnameIsTheSuffix() {
        ApiEndpointFormatter formatter = new ApiEndpointFormatter(false, "http://floci.internal:4566");

        assertEquals("http://abc123.execute-api.us-east-1.floci.internal:4566",
                formatter.format("abc123", "us-east-1", false));
    }

    @Test
    void ipLiteralBaseHostFallsBackToBuiltInSuffix() {
        for (String baseUrl : new String[] {"http://127.0.0.1:4566", "http://192.168.1.20:4566", "http://[::1]:4566"}) {
            ApiEndpointFormatter formatter = new ApiEndpointFormatter(false, baseUrl);
            assertEquals("http://abc123.execute-api.us-east-1.localhost.floci.io:4566",
                    formatter.format("abc123", "us-east-1", false), baseUrl);
        }
    }

    @Test
    void baseUrlWithoutPortOmitsPort() {
        ApiEndpointFormatter formatter = new ApiEndpointFormatter(false, "https://emulator.example");

        assertEquals("https://abc123.execute-api.us-east-1.emulator.example",
                formatter.format("abc123", "us-east-1", false));
    }

    @Test
    void awsStrategyKeepsPartitionHostname() {
        ApiEndpointFormatter formatter = new ApiEndpointFormatter(true, "http://localhost:4566");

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

        assertEquals("http://abc123.execute-api.us-east-1.localhost:4566",
                ApiEndpointFormatter.from(config).format("abc123", "us-east-1", false));
    }

    @Test
    void endpointUnderBaseUrlHostIsRoutedWithoutHostname() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.effectiveBaseUrl()).thenReturn("http://emulator.example:4566");
        String endpoint = ApiEndpointFormatter.from(config).format("abc123", "us-east-1", false);

        assertEquals("emulator.example", ApiEndpointFormatter.executeApiSuffix(config));
        assertEquals("abc123", ApiGatewayExecuteApiHostFilter.extractApiId(
                URI.create(endpoint).getAuthority(), ApiEndpointFormatter.executeApiSuffix(config)));
    }

    @Test
    void ipLiteralBaseUrlRoutesUnderBuiltInSuffix() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.effectiveBaseUrl()).thenReturn("http://127.0.0.1:4566");
        String endpoint = ApiEndpointFormatter.from(config).format("abc123", "us-east-1", false);

        assertEquals("abc123", ApiGatewayExecuteApiHostFilter.extractApiId(
                URI.create(endpoint).getAuthority(), ApiEndpointFormatter.executeApiSuffix(config)));
    }
}
