package io.floci.aws.services.lambda;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.LambdaFunctionFixtures;
import io.floci.aws.testing.ZipFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.FilteredLogEvent;
import software.amazon.awssdk.services.cloudwatchlogs.model.ResourceNotFoundException;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;
import software.amazon.awssdk.services.lambda.model.PublishLayerVersionResponse;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An extension in a real function container that listens for telemetry and does its work after the response. */
@QuarkusTest
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class LambdaTelemetryApiDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    /**
     * Prints each event it gets, and finishes an invocation a second after {@code platform.runtimeDone}, as an
     * extension that exports telemetry does.
     */
    private static final String EXTENSION = """
            #!/usr/bin/env node
            const http = require('http');
            const [host, port] = process.env.AWS_LAMBDA_RUNTIME_API.split(':');
            const call = (method, path, headers, body) => new Promise((resolve, reject) => {
              const request = http.request({host, port, method, path, headers}, (response) => {
                let text = '';
                response.on('data', (chunk) => text += chunk);
                response.on('end', () => resolve({status: response.statusCode, headers: response.headers, text}));
              });
              request.on('error', reject);
              request.end(body);
            });
            const done = new Set();
            const listener = http.createServer((request, response) => {
              let text = '';
              request.on('data', (chunk) => text += chunk);
              request.on('end', () => {
                for (const event of JSON.parse(text)) {
                  const record = event.record;
                  console.log(`probe got ${event.type} ${record.requestId || JSON.stringify(record)} ${record.status}`);
                  if (event.type === 'platform.runtimeDone') done.add(record.requestId);
                }
                response.end();
              });
            });
            (async () => {
              const registered = await call('POST', '/2020-01-01/extension/register',
                {'Lambda-Extension-Name': 'telemetry-probe'}, JSON.stringify({events: ['INVOKE', 'SHUTDOWN']}));
              const id = {'Lambda-Extension-Identifier': registered.headers['lambda-extension-identifier']};
              await new Promise((resolve) => listener.listen(4243, 'sandbox.localdomain', resolve));
              const subscribed = await call('PUT', '/2022-07-01/telemetry', id, JSON.stringify({
                schemaVersion: '2022-12-13', types: ['platform', 'function'], buffering: {timeoutMs: 25},
                destination: {protocol: 'HTTP', URI: 'http://sandbox.localdomain:4243/telemetry'}}));
              console.log(`probe subscribed ${subscribed.status} ${subscribed.text}`);
              for (;;) {
                const event = JSON.parse((await call('GET', '/2020-01-01/extension/event/next', id)).text);
                if (event.eventType === 'SHUTDOWN') return process.exit(0);
                while (!done.has(event.requestId)) await new Promise((resolve) => setTimeout(resolve, 10));
                await new Promise((resolve) => setTimeout(resolve, 1000));
                console.log(`probe finished ${event.requestId}`);
              }
            })();
            """;

    @Inject
    DockerClient dockerClient;

    @Test
    void anExtensionGetsTelemetryAndHoldsItsEnvironmentAfterTheResponse() {
        Assumptions.assumeTrue(DockerAvailability.answers(dockerClient), "Docker is required for Lambda extensions");

        String name = "telemetry-" + UUID.randomUUID().toString().substring(0, 8);
        try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, Region.US_EAST_1);
             CloudWatchLogsClient logs = AwsTestClients.create(CloudWatchLogsClient.builder(), ACCOUNT,
                     Region.US_EAST_1)) {
            try {
                PublishLayerVersionResponse layer = lambda.publishLayerVersion(request -> request.layerName(name)
                        .content(content -> content.zipFile(SdkBytes.fromByteArray(
                                ZipFixtures.zipOf("extensions/telemetry-probe", EXTENSION)))));
                LambdaFunctionFixtures.createNodeJsFunction(lambda, name, "arn:aws:iam::000000000000:role/lambda-role", """
                        let invocations = 0;
                        exports.handler = async (event, context) => {
                          console.log('handler line');
                          return {invocations: ++invocations, requestId: context.awsRequestId};
                        };
                        """, request -> request.timeout(20).layers(layer.layerVersionArn()));
                InvokeResponse firstResponse = lambda.invoke(request -> request.functionName(name));
                assertNull(firstResponse.functionError(), firstResponse.payload().asUtf8String());
                JsonObject first = new JsonObject(firstResponse.payload().asUtf8String());
                String firstId = first.getString("requestId");

                assertEquals(1, first.getInteger("invocations"));
                awaitLine(logs, name, "probe finished " + firstId);
                awaitLine(logs, name, "probe got platform.report " + firstId + " success");
                List<String> lines = lines(logs, name);
                assertTrue(lines.contains("probe subscribed 200 \"OK\""), lines.toString());
                assertTrue(lines.contains("probe got platform.start " + firstId + " undefined"), lines.toString());
                assertTrue(lines.contains("probe got platform.runtimeDone " + firstId + " success"), lines.toString());
                assertTrue(lines.stream().anyMatch(line -> line.startsWith("probe got platform.initStart")),
                        lines.toString());
                awaitLine(logs, name, "probe got function");

                JsonObject second = new JsonObject(
                        lambda.invoke(request -> request.functionName(name)).payload().asUtf8String());

                assertEquals(2, second.getInteger("invocations"), "the environment is free again, so it is reused");
                awaitLine(logs, name, "probe got platform.report " + second.getString("requestId"));
            } finally {
                deleteWhatExists(lambda, name);
            }
        }
    }

    private static void deleteWhatExists(LambdaClient lambda, String name) {
        lambda.listLayerVersions(request -> request.layerName(name)).layerVersions().forEach(version ->
                lambda.deleteLayerVersion(request -> request.layerName(name).versionNumber(version.version())));
        if (lambda.listFunctions().functions().stream().anyMatch(function -> name.equals(function.functionName()))) {
            lambda.deleteFunction(request -> request.functionName(name));
        }
    }

    private static void awaitLine(CloudWatchLogsClient logs, String function, String prefix) {
        await().alias(prefix).atMost(Duration.ofSeconds(20)).until(() -> lines(logs, function).stream()
                .anyMatch(line -> line.startsWith(prefix)));
    }

    private static List<String> lines(CloudWatchLogsClient logs, String function) {
        try {
            return logs.filterLogEvents(request -> request.logGroupName("/aws/lambda/" + function)).events().stream()
                    .map(FilteredLogEvent::message).toList();
        } catch (ResourceNotFoundException noLinesYet) {
            return List.of();
        }
    }
}
