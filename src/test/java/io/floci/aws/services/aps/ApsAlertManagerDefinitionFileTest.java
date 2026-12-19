package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApsAlertManagerDefinitionFileTest {

    private static final String FLOCI = "http://floci.test:4566";
    private static final String WORKSPACE_ACCOUNT = "111111111111";

    @Test
    void anSnsReceiverPublishesToFlociAsTheWorkspacesAccount() {
        String definition = forCortex("""
                template_files:
                  default_template: |
                    {{ define "sns.default.message" }}{{ .Status }}{{ end }}
                alertmanager_config: |
                  route:
                    receiver: default
                  receivers:
                    - name: default
                      sns_configs:
                        - topic_arn: arn:aws:sns:us-east-1:222222222222:alerts
                          sigv4:
                            region: us-east-1
                            role_arn: arn:aws:iam::222222222222:role/amp
                """);

        Map<String, Object> sns = snsConfig(definition);
        assertEquals(FLOCI, sns.get("api_url"));
        Map<String, Object> sigv4 = map(sns.get("sigv4"));
        assertEquals("us-east-1", sigv4.get("region"));
        // Signed as the workspace's account, never as the account the topic ARN names: another account's topic is
        // published to as that account lets the workspace's.
        assertEquals(WORKSPACE_ACCOUNT, String.valueOf(sigv4.get("access_key")));
        assertEquals("test", sigv4.get("secret_key"));
        assertFalse(sigv4.containsKey("role_arn"), sigv4::toString);
        assertTrue(definition.contains("{{ define \"sns.default.message\" }}{{ .Status }}{{ end }}"), definition);
    }

    @Test
    void aReceiverWithATargetArnPublishesAsTheWorkspacesAccountToo() {
        Map<String, Object> sns = snsConfig(forCortex(receivers("""
                    - name: default
                      sns_configs:
                        - target_arn: arn:aws:sns:us-east-1:222222222222:alerts
                          sigv4:
                            region: us-east-1
                """)));

        assertEquals(WORKSPACE_ACCOUNT, String.valueOf(map(sns.get("sigv4")).get("access_key")));
    }

    @Test
    void receiversSharingTheirSnsSettingsThroughAnAliasBothPublishToFloci() {
        String definition = forCortex("""
                alertmanager_config: |
                  route:
                    receiver: first
                  receivers:
                    - name: first
                      sns_configs: &topics
                        - topic_arn: arn:aws:sns:us-east-1:111111111111:alerts
                          sigv4:
                            region: us-east-1
                    - name: second
                      sns_configs: *topics
                """);

        List<Object> receivers = list(alertmanagerConfig(definition).get("receivers"));
        assertEquals(2, receivers.size());
        for (Object receiver : receivers) {
            Map<String, Object> sns = map(list(map(receiver).get("sns_configs")).get(0));
            assertEquals(FLOCI, sns.get("api_url"));
            assertEquals(WORKSPACE_ACCOUNT, String.valueOf(map(sns.get("sigv4")).get("access_key")));
        }
    }

    @Test
    void onlySnsReceiversAreAccepted() {
        AwsException e = assertThrows(AwsException.class, () -> forCortex(receivers("""
                    - name: hook
                      webhook_configs:
                        - url: http://example.com
                """)));

        assertEquals("ValidationException", e.getErrorCode());
        assertTrue(e.getMessage().contains("webhook_configs"), e.getMessage());
    }

    @Test
    void anSnsReceiverMayNotSetItsUrlOrHttpConfigAndMustGiveARegion() {
        for (String member : List.of("api_url: http://example.com", "http_config: {}")) {
            AwsException e = assertThrows(AwsException.class, () -> forCortex(receivers("""
                        - name: default
                          sns_configs:
                            - topic_arn: arn:aws:sns:us-east-1:222222222222:alerts
                              %s
                              sigv4:
                                region: us-east-1
                    """.formatted(member))));
            assertEquals("ValidationException", e.getErrorCode());
        }
        AwsException noRegion = assertThrows(AwsException.class, () -> forCortex(receivers("""
                    - name: default
                      sns_configs:
                        - topic_arn: arn:aws:sns:us-east-1:222222222222:alerts
                          sigv4: {}
                """)));
        assertTrue(noRegion.getMessage().contains("Region"), noRegion.getMessage());
    }

    @Test
    void aDefinitionFlociCannotReadGoesToCortexAsSent() {
        assertEquals("alertmanager_config: [\n", forCortex("alertmanager_config: [\n"));
        assertEquals("just text", forCortex("just text"));
        String unparsedConfig = forCortex("alertmanager_config: |\n  route: [\n");
        assertTrue(unparsedConfig.contains("route: ["), unparsedConfig);
    }

    private static String receivers(String receivers) {
        return "alertmanager_config: |\n  route:\n    receiver: default\n  receivers:\n" + receivers.indent(0)
                .lines().map(line -> "  " + line).reduce((a, b) -> a + "\n" + b).orElse("") + "\n";
    }

    private static String forCortex(String definition) {
        return ApsAlertManagerDefinitionFile.forCortex(definition.getBytes(StandardCharsets.UTF_8), FLOCI,
                WORKSPACE_ACCOUNT);
    }

    private static Map<String, Object> snsConfig(String definition) {
        List<Object> receivers = list(alertmanagerConfig(definition).get("receivers"));
        return map(list(map(receivers.get(0)).get("sns_configs")).get(0));
    }

    private static Map<String, Object> alertmanagerConfig(String definition) {
        Map<String, Object> outer = new Yaml().load(definition);
        return new Yaml().load((String) outer.get("alertmanager_config"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value) {
        return (List<Object>) value;
    }
}
