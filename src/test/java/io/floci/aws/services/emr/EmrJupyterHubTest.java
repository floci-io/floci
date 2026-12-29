package io.floci.aws.services.emr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.model.SessionCreds;
import io.smallrye.config.WithDefault;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmrJupyterHubTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @Test
    void sparkmagicsKernelsReachTheClustersLivyOnThePrimaryNode() {
        JsonNode config = JSON.readTree(EmrJupyterHub.sparkmagicConfig("ip-10-0-0-1.ec2.internal", 8998, false,
                Map.of(), JSON));

        assertEquals(JSON.readTree("""
                {"username": "", "password": "", "url": "http://ip-10-0-0-1.ec2.internal:8998", "auth": "None"}
                """), config.get("kernel_python_credentials"));
        assertEquals(config.get("kernel_python_credentials"), config.get("kernel_scala_credentials"));
        assertEquals(config.get("kernel_python_credentials"), config.get("kernel_r_credentials"));
        assertEquals(3, config.size());
    }

    @Test
    void sparkmagicsKernelsReachALivyServingHttpsOverHttpsTakingItsCertificateAsItIsUnlessTheClusterSaysOtherwise() {
        JsonNode config = JSON.readTree(EmrJupyterHub.sparkmagicConfig("ip-10-0-0-1.ec2.internal", 8998, true,
                Map.of(), JSON));

        assertEquals("https://ip-10-0-0-1.ec2.internal:8998", config.get("kernel_python_credentials").get("url")
                .asString());
        assertEquals(config.get("kernel_python_credentials"), config.get("kernel_scala_credentials"));
        assertEquals(config.get("kernel_python_credentials"), config.get("kernel_r_credentials"));
        assertTrue(config.get("ignore_ssl_errors").asBoolean());
        // The cluster's jupyter-sparkmagic-conf has the last word.
        assertFalse(JSON.readTree(EmrJupyterHub.sparkmagicConfig("ip-10-0-0-1.ec2.internal", 8998, true,
                Map.of("ignore_ssl_errors", "false"), JSON)).get("ignore_ssl_errors").asBoolean());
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

        JsonNode config = JSON.readTree(EmrJupyterHub.sparkmagicConfig("ip-10-0-0-1.ec2.internal", 8998, false,
                properties, JSON));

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
                import os
                c.Spawner.environment = {
                    'SPARKMAGIC_CONF_FILE': '/etc/jupyter/conf/config.json',
                    'JUPYTER_CONFIG_PATH': '/etc/jupyter/conf',
                    **{name: value for name, value in os.environ.items() if name.startswith('FLOCI_S3_')},
                }
                """, EmrJupyterHub.HUB_CONFIG);
    }

    @Test
    void eachNotebookServerSavesItsUsersNotebooksInTheBucketsJupyterFolderOfTheUserWhereItHasOne() {
        assertEquals("""
                import os
                if os.environ.get('FLOCI_S3_BUCKET'):
                    c.NotebookApp.contents_manager_class = 's3contents.S3ContentsManager'
                    c.S3ContentsManager.bucket = os.environ['FLOCI_S3_BUCKET']
                    c.S3ContentsManager.prefix = 'jupyter/' + os.environ['JUPYTERHUB_USER']
                    c.S3ContentsManager.endpoint_url = os.environ['FLOCI_S3_ENDPOINT']
                    c.S3ContentsManager.region_name = os.environ['FLOCI_S3_REGION']
                    c.S3ContentsManager.access_key_id = os.environ['FLOCI_S3_ACCESS_KEY_ID']
                    c.S3ContentsManager.secret_access_key = os.environ['FLOCI_S3_SECRET_ACCESS_KEY']
                    c.S3ContentsManager.session_token = os.environ.get('FLOCI_S3_SESSION_TOKEN') or None
                    c.S3ContentsManager.s3fs_config_kwargs = {'s3': {'addressing_style': 'path'}}
                """, EmrJupyterHub.NOTEBOOK_CONFIG);
    }

    @Test
    void theBucketIsTheOneTheClustersJupyterS3ConfNamesWithPersistenceEnabled() {
        // As EMR's example sets them.
        assertEquals("MyJupyterBackups", EmrJupyterHub.s3Bucket(Map.of("s3.persistence.enabled", "true",
                "s3.persistence.bucket", "MyJupyterBackups")));
        assertEquals("backups", EmrJupyterHub.s3Bucket(Map.of("s3.persistence.enabled", " TRUE ",
                "s3.persistence.bucket", " backups ")));
        assertNull(EmrJupyterHub.s3Bucket(Map.of("s3.persistence.enabled", "false",
                "s3.persistence.bucket", "backups")));
        assertNull(EmrJupyterHub.s3Bucket(Map.of("s3.persistence.bucket", "backups")));
        assertNull(EmrJupyterHub.s3Bucket(Map.of("s3.persistence.enabled", "true")));
        assertNull(EmrJupyterHub.s3Bucket(Map.of("s3.persistence.enabled", "true", "s3.persistence.bucket", " ")));
        assertNull(EmrJupyterHub.s3Bucket(Map.of()));
    }

    @Test
    void aJupyterHubSavingNotebooksInS3GivesItsContainerTheBucketFlocisS3AndTheSession() {
        ClusterStorage.SidecarStart start = new ClusterStorage.SidecarStart("ip-10-0-0-1.ec2.internal", "eu-west-1",
                "http://floci:4566", new SessionCreds("ASIAFLOCI", "secret", "token"), null);

        Map<String, String> env = new ClusterStorage.JupyterHub("jupyter/scipy-notebook:hub-1.5.0", 2048, "{}",
                "backups", null, EmrJupyterHub.INSTALL).env(start);

        assertEquals(EmrJupyterHub.NOTEBOOK_CONFIG, env.get("FLOCI_NOTEBOOK_CONFIG"));
        assertEquals("backups", env.get("FLOCI_S3_BUCKET"));
        assertEquals("http://floci:4566", env.get("FLOCI_S3_ENDPOINT"));
        assertEquals("eu-west-1", env.get("FLOCI_S3_REGION"));
        assertEquals("ASIAFLOCI", env.get("FLOCI_S3_ACCESS_KEY_ID"));
        assertEquals("secret", env.get("FLOCI_S3_SECRET_ACCESS_KEY"));
        assertEquals("token", env.get("FLOCI_S3_SESSION_TOKEN"));
        // A session without a token gives none.
        assertEquals("", new ClusterStorage.JupyterHub("jupyter/scipy-notebook:hub-1.5.0", 2048, "{}", "backups",
                null, null).env(new ClusterStorage.SidecarStart("ip-10-0-0-1.ec2.internal", "eu-west-1",
                "http://floci:4566", new SessionCreds("AKIAFLOCI", "secret", null), null))
                .get("FLOCI_S3_SESSION_TOKEN"));
    }

    @Test
    void aJupyterHubKeepingNotebooksInTheHomesGivesItsContainerNoneOfS3() {
        Map<String, String> env = new ClusterStorage.JupyterHub("jupyter/scipy-notebook:hub-1.5.0", 2048, "{}", null,
                null, EmrJupyterHub.INSTALL).env(new ClusterStorage.SidecarStart("ip-10-0-0-1.ec2.internal",
                "eu-west-1", "http://floci:4566", new SessionCreds("ASIAFLOCI", "secret", "token"), null));

        assertEquals(EmrJupyterHub.NOTEBOOK_CONFIG, env.get("FLOCI_NOTEBOOK_CONFIG"));
        assertFalse(env.keySet().stream().anyMatch(name -> name.startsWith("FLOCI_S3_")), env.keySet().toString());
    }

    @Test
    void flocisInstallAddsS3ContentsToSparkmagic() {
        assertTrue(EmrJupyterHub.INSTALL.contains(" sparkmagic=0.20.5 hdijupyterutils=0.20.5 autovizwidget=0.20.5"
                + " s3contents=0.11.1 "), EmrJupyterHub.INSTALL);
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
        assertTrue(EmrJupyterHub.ENTRYPOINT.contains(
                "printf '%s\\n' \"$FLOCI_NOTEBOOK_CONFIG\" > jupyter_notebook_config.py || exit\n"),
                EmrJupyterHub.ENTRYPOINT);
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
