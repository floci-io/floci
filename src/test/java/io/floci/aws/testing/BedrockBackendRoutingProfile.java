package io.floci.aws.testing;

import io.floci.aws.services.bedrockruntime.backend.CliCommands;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTestProfile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Bedrock Runtime configured with ordered {@code backend-routes} over a {@code stub} fallback:
 * Claude prefixes route to {@code cli}, Llama and GPT-OSS prefixes route to {@code proxy},
 * {@code overlap.} routes to {@code proxy} ahead of {@code overlap.cli-} -> {@code cli} to test
 * first-match ordering, and unmatched models fall back to {@code stub}.
 */
public class BedrockBackendRoutingProfile implements QuarkusTestProfile {

    private static final int BEDROCK_PROXY_PORT = freePort();

    private static final String BEDROCK_CLI_FIXTURE_RESOURCE = "src/test/resources/bedrock-runtime/cli-fixture.sh";
    private static final Path BEDROCK_CLI_CHILD_PID_FILE =
            Path.of("target", "bedrock-runtime-routing-it", "child.pid").toAbsolutePath();

    private static int freePort() {
        try {
            return FreePorts.applicationPort();
        } catch (IOException e) {
            throw new UncheckedIOException("No free port for BedrockBackendRoutingProfile", e);
        }
    }

    @Override
    public Map<String, String> getConfigOverrides() {
        Map<String, String> overrides = new HashMap<>();
        overrides.put("floci.services.bedrock-runtime.backend", "stub");
        overrides.put("floci.services.bedrock-runtime.backend-routes[0].model-prefix", "anthropic.claude-");
        overrides.put("floci.services.bedrock-runtime.backend-routes[0].backend", "cli");
        overrides.put("floci.services.bedrock-runtime.backend-routes[1].model-prefix", "us.anthropic.claude-");
        overrides.put("floci.services.bedrock-runtime.backend-routes[1].backend", "cli");
        overrides.put("floci.services.bedrock-runtime.backend-routes[2].model-prefix",
                "arn:aws:bedrock:us-east-1:123456789012:inference-profile/us.anthropic.claude-");
        overrides.put("floci.services.bedrock-runtime.backend-routes[2].backend", "cli");
        overrides.put("floci.services.bedrock-runtime.backend-routes[3].model-prefix", "anthropic.cli-");
        overrides.put("floci.services.bedrock-runtime.backend-routes[3].backend", "cli");
        overrides.put("floci.services.bedrock-runtime.backend-routes[4].model-prefix", "meta.llama");
        overrides.put("floci.services.bedrock-runtime.backend-routes[4].backend", "proxy");
        overrides.put("floci.services.bedrock-runtime.backend-routes[5].model-prefix", "openai.gpt-oss");
        overrides.put("floci.services.bedrock-runtime.backend-routes[5].backend", "proxy");
        overrides.put("floci.services.bedrock-runtime.backend-routes[6].model-prefix", "overlap.");
        overrides.put("floci.services.bedrock-runtime.backend-routes[6].backend", "proxy");
        overrides.put("floci.services.bedrock-runtime.backend-routes[7].model-prefix", "overlap.cli-");
        overrides.put("floci.services.bedrock-runtime.backend-routes[7].backend", "cli");
        overrides.put("floci.services.bedrock-runtime.proxy.url", "http://127.0.0.1:" + BEDROCK_PROXY_PORT + "/v1");
        overrides.put("floci.services.bedrock-runtime.proxy.api-key", "routing-test-key");
        overrides.put("floci.services.bedrock-runtime.proxy.passthrough", "true");
        overrides.put("floci.services.bedrock-runtime.guardrails.enabled", "true");
        if (!CliCommands.isWindows()) {
            overrides.put("floci.services.bedrock-runtime.cli.command", "/bin/sh");
            overrides.put("floci.services.bedrock-runtime.cli.args",
                    Path.of(BEDROCK_CLI_FIXTURE_RESOURCE).toAbsolutePath() + "," + BEDROCK_CLI_CHILD_PID_FILE);
            overrides.put("floci.services.bedrock-runtime.cli.request-timeout-seconds", "30");
        }
        return Map.copyOf(overrides);
    }
}
