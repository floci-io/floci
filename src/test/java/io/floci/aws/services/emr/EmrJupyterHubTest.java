package io.floci.aws.services.emr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.smallrye.config.WithDefault;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmrJupyterHubTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @Test
    void sparkmagicsKernelsReachTheClustersLivyOnThePrimaryNode() {
        JsonNode config = JSON.readTree(EmrJupyterHub.sparkmagicConfig("ip-10-0-0-1.ec2.internal", 8998, Map.of(),
                JSON));

        assertEquals(JSON.readTree("""
                {"username": "", "password": "", "url": "http://ip-10-0-0-1.ec2.internal:8998", "auth": "None"}
                """), config.get("kernel_python_credentials"));
        assertEquals(config.get("kernel_python_credentials"), config.get("kernel_scala_credentials"));
        assertEquals(config.get("kernel_python_credentials"), config.get("kernel_r_credentials"));
        assertEquals(3, config.size());
    }

    @Test
    void theClustersSparkmagicConfReplacesKeysWithTheJsonTheirValuesReadAs() {
        Map<String, String> properties = new LinkedHashMap<>();
        // As EMR's example sets it: a kernel's settings as a JSON object.
        properties.put("kernel_python_credentials",
                "{\"username\":\"diego\",\"base64_password\":\"bXlwYXNz\","
                        + "\"url\":\"http://ip-10-0-0-9.ec2.internal:8998\",\"auth\":\"None\"}");
        properties.put("livy_session_startup_timeout_seconds", "120");
        properties.put("should_heartbeat", "true");
        properties.put("heartbeat_refresh_seconds", "");
        properties.put("default_maxrows", "not json");

        JsonNode config = JSON.readTree(EmrJupyterHub.sparkmagicConfig("ip-10-0-0-1.ec2.internal", 8998, properties,
                JSON));

        assertEquals("diego", config.get("kernel_python_credentials").get("username").asString());
        assertEquals("http://ip-10-0-0-9.ec2.internal:8998", config.get("kernel_python_credentials").get("url")
                .asString());
        // The other kernels keep Floci's.
        assertEquals("http://ip-10-0-0-1.ec2.internal:8998", config.get("kernel_scala_credentials").get("url")
                .asString());
        assertEquals(120, config.get("livy_session_startup_timeout_seconds").asInt());
        assertTrue(config.get("should_heartbeat").isBoolean());
        assertEquals("", config.get("heartbeat_refresh_seconds").asString());
        assertEquals("not json", config.get("default_maxrows").asString());
    }

    @Test
    void flocisHubConfigServesHttpsOnJupyterHubsPortWithJovyanItsAdministratorAndItsStateOnTheVolume() {
        assertEquals("""
                c.JupyterHub.port = 9443
                c.JupyterHub.ssl_cert = '/etc/jupyter/conf/server.crt'
                c.JupyterHub.ssl_key = '/etc/jupyter/conf/server.key'
                c.JupyterHub.db_url = 'sqlite:////home/.jupyterhub/jupyterhub.sqlite'
                c.JupyterHub.cookie_secret_file = '/home/.jupyterhub/jupyterhub_cookie_secret'
                c.Authenticator.admin_users = {'jovyan'}
                c.Spawner.environment = {'SPARKMAGIC_CONF_FILE': '/etc/jupyter/conf/config.json'}
                """, EmrJupyterHub.HUB_CONFIG);
    }

    @Test
    void theEntrypointWritesItsFilesFromTheVariablesThenRunsJupyterHub() {
        // The folder of its state, for root alone.
        assertTrue(EmrJupyterHub.ENTRYPOINT.startsWith(
                "mkdir -p /home/.jupyterhub && chmod 700 /home/.jupyterhub || exit\n"), EmrJupyterHub.ENTRYPOINT);
        assertTrue(EmrJupyterHub.ENTRYPOINT.contains(
                "printf '%s\\n' \"$FLOCI_JUPYTERHUB_CONFIG\" > jupyterhub_config.py || exit\n"),
                EmrJupyterHub.ENTRYPOINT);
        assertTrue(EmrJupyterHub.ENTRYPOINT.contains(
                "printf '%s\\n' \"$FLOCI_SPARKMAGIC_CONFIG\" > config.json || exit\n"), EmrJupyterHub.ENTRYPOINT);
        assertTrue(EmrJupyterHub.ENTRYPOINT.contains("echo 'jovyan:jupyter' | chpasswd || exit\n"),
                EmrJupyterHub.ENTRYPOINT);
        assertTrue(EmrJupyterHub.ENTRYPOINT.contains("chown -R jovyan: /home/jovyan || exit\n"),
                EmrJupyterHub.ENTRYPOINT);
        assertTrue(EmrJupyterHub.ENTRYPOINT.endsWith(
                "exec env HOME=/root jupyterhub -f /etc/jupyter/conf/jupyterhub_config.py\n"),
                EmrJupyterHub.ENTRYPOINT);
    }

    @Test
    void theImageIsTheReleasesJupyterHubVersionOfTheTemplate() {
        assertEquals("jupyter/scipy-notebook:hub-1.5.0", EmrJupyterHub.image(EmrJupyterHub.DEFAULT_IMAGE, "1.5.0"));
        assertEquals("my/jupyterhub:latest", EmrJupyterHub.image("my/jupyterhub:latest", "1.5.0"));
    }

    @Test
    void theDefaultImageIsTheConfigurationsDefault() throws Exception {
        assertEquals(EmrJupyterHub.DEFAULT_IMAGE, EmulatorConfig.EmrJupyterHubConfig.class.getMethod("image")
                .getAnnotation(WithDefault.class).value());
    }
}
