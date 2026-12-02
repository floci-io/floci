package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.lambda.model.FunctionEventInvokeConfig;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LambdaEventInvokeConfigTest {

    private static final String REGION = "us-east-1";

    private LambdaService service;

    @BeforeEach
    void setUp() {
        LambdaFunctionStore store = new LambdaFunctionStore(new InMemoryStorage<String, LambdaFunction>());
        WarmPool warmPool = new WarmPool();
        CodeStore codeStore = new CodeStore(Path.of("target/test-data/lambda-code"));
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        service = new LambdaService(store, warmPool, codeStore, new ZipExtractor(), regionResolver);

        service.createFunction(REGION, Map.of(
                "FunctionName", "test-fn",
                "PackageType", "Image",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "Code", Map.of("ImageUri", "public.ecr.aws/lambda/nodejs:20")
        ));
    }

    @Test
    void putCreatesConfig() {
        Map<String, Object> req = new HashMap<>();
        req.put("MaximumRetryAttempts", 1);
        req.put("MaximumEventAgeInSeconds", 3600);

        FunctionEventInvokeConfig cfg = service.putEventInvokeConfig(REGION, "test-fn", null, req);

        assertEquals(1, cfg.getMaximumRetryAttempts());
        assertEquals(3600, cfg.getMaximumEventAgeInSeconds());
        assertTrue(cfg.getFunctionArn().endsWith(":$LATEST"));
        assertTrue(cfg.getLastModifiedSeconds() > 0);
    }

    @Test
    void putReplacesExistingConfig() {
        service.putEventInvokeConfig(REGION, "test-fn", null, Map.of("MaximumRetryAttempts", 2));

        Map<String, Object> req2 = new HashMap<>();
        req2.put("MaximumRetryAttempts", 0);
        FunctionEventInvokeConfig cfg = service.putEventInvokeConfig(REGION, "test-fn", null, req2);

        assertEquals(0, cfg.getMaximumRetryAttempts());
        assertNull(cfg.getMaximumEventAgeInSeconds());
    }

    @Test
    void getReturnsStoredConfig() {
        service.putEventInvokeConfig(REGION, "test-fn", null, Map.of("MaximumRetryAttempts", 1));

        FunctionEventInvokeConfig cfg = service.getEventInvokeConfig(REGION, "test-fn", null);

        assertEquals(1, cfg.getMaximumRetryAttempts());
    }

    @Test
    void getThrows404WhenNotFound() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.getEventInvokeConfig(REGION, "test-fn", null));
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void updateMergesPartialFields() {
        service.putEventInvokeConfig(REGION, "test-fn", null, Map.of(
                "MaximumRetryAttempts", 2,
                "MaximumEventAgeInSeconds", 7200));

        Map<String, Object> partial = new HashMap<>();
        partial.put("MaximumRetryAttempts", 0);
        service.updateEventInvokeConfig(REGION, "test-fn", null, partial);

        FunctionEventInvokeConfig cfg = service.getEventInvokeConfig(REGION, "test-fn", null);
        assertEquals(0, cfg.getMaximumRetryAttempts());
        assertEquals(7200, cfg.getMaximumEventAgeInSeconds());
    }

    @Test
    void updateThrows404WhenNotFound() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.updateEventInvokeConfig(REGION, "test-fn", null, Map.of()));
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void deleteRemovesConfig() {
        service.putEventInvokeConfig(REGION, "test-fn", null, Map.of("MaximumRetryAttempts", 1));
        service.deleteEventInvokeConfig(REGION, "test-fn", null);

        assertThrows(AwsException.class,
                () -> service.getEventInvokeConfig(REGION, "test-fn", null));
    }

    @Test
    void deleteThrows404WhenNotFound() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.deleteEventInvokeConfig(REGION, "test-fn", null));
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void listReturnsAllConfigsForFunction() {
        service.putEventInvokeConfig(REGION, "test-fn", null, Map.of("MaximumRetryAttempts", 1));
        service.putEventInvokeConfig(REGION, "test-fn", "1", Map.of("MaximumRetryAttempts", 0));

        List<FunctionEventInvokeConfig> configs = service.listEventInvokeConfigs(REGION, "test-fn");

        assertEquals(2, configs.size());
    }

    @Test
    void putWithDestinationConfig() {
        Map<String, Object> req = new HashMap<>();
        req.put("DestinationConfig", Map.of(
                "OnSuccess", Map.of("Destination", "arn:aws:sqs:us-east-1:000000000000:my-queue"),
                "OnFailure", Map.of("Destination", "arn:aws:sqs:us-east-1:000000000000:dlq")
        ));

        FunctionEventInvokeConfig cfg = service.putEventInvokeConfig(REGION, "test-fn", null, req);

        assertNotNull(cfg.getDestinationConfig());
        assertEquals("arn:aws:sqs:us-east-1:000000000000:my-queue",
                cfg.getDestinationConfig().getOnSuccess().getDestination());
        assertEquals("arn:aws:sqs:us-east-1:000000000000:dlq",
                cfg.getDestinationConfig().getOnFailure().getDestination());
    }

    @Test
    void invokedAliasConfigTakesPrecedenceAndFallsBackToExecutedVersion() {
        String versionDestination = "arn:aws:sqs:us-east-1:000000000000:version-queue";
        String aliasDestination = "arn:aws:sqs:us-east-1:000000000000:alias-queue";
        service.putEventInvokeConfig(REGION, "test-fn", "1", Map.of(
                "DestinationConfig", Map.of("OnSuccess", Map.of("Destination", versionDestination))));
        service.putEventInvokeConfig(REGION, "test-fn", "prod", Map.of(
                "DestinationConfig", Map.of("OnSuccess", Map.of("Destination", aliasDestination))));

        LambdaFunction executedVersion = new LambdaFunction();
        executedVersion.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:test-fn:1");
        executedVersion.setAccountId("000000000000");
        executedVersion.setVersion("1");

        assertEquals(aliasDestination, service.findEventInvokeConfig(executedVersion, "prod")
                .orElseThrow().getDestinationConfig().getOnSuccess().getDestination());
        assertEquals(versionDestination, service.findEventInvokeConfig(executedVersion, "other")
                .orElseThrow().getDestinationConfig().getOnSuccess().getDestination());
        assertEquals(versionDestination, service.findEventInvokeConfig(executedVersion)
                .orElseThrow().getDestinationConfig().getOnSuccess().getDestination());
    }

    @Test
    void deletingTheFunctionRemovesItsEventInvokeConfigsForEveryQualifier() {
        service.putEventInvokeConfig(REGION, "test-fn", null, Map.of("MaximumRetryAttempts", 0));
        service.putEventInvokeConfig(REGION, "test-fn", "prod", Map.of("MaximumRetryAttempts", 1));
        service.createFunction(REGION, Map.of(
                "FunctionName", "test-fn-sibling",
                "PackageType", "Image",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "Code", Map.of("ImageUri", "public.ecr.aws/lambda/nodejs:20")
        ));
        service.putEventInvokeConfig(REGION, "test-fn-sibling", null, Map.of("MaximumRetryAttempts", 2));

        service.deleteFunction(REGION, "test-fn");
        service.createFunction(REGION, Map.of(
                "FunctionName", "test-fn",
                "PackageType", "Image",
                "Role", "arn:aws:iam::000000000000:role/test-role",
                "Code", Map.of("ImageUri", "public.ecr.aws/lambda/nodejs:20")
        ));

        assertTrue(service.listEventInvokeConfigs(REGION, "test-fn").isEmpty());
        AwsException ex = assertThrows(AwsException.class,
                () -> service.getEventInvokeConfig(REGION, "test-fn", null));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
        assertEquals(2, service.getEventInvokeConfig(REGION, "test-fn-sibling", null).getMaximumRetryAttempts());
    }
}
