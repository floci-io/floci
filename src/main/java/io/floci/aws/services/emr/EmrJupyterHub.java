package io.floci.aws.services.emr;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;

/**
 * JupyterHub on a {@code docker} cluster whose {@code Applications} name it, with {@code
 * floci.services.emr.jupyterhub.enabled} on. On EMR "JupyterHub and related components run inside a Docker container
 * named jupyterhub that runs the Ubuntu operating system" on the primary node, with "a core set of machine learning and
 * data science libraries for Python 3" and Sparkmagic, whose kernels run Spark through the cluster's Livy, and serves
 * HTTPS at "port 9443" with a self-signed certificate, signing in its users through PAM, "jovyan" with the password
 * "jupyter" its administrator. No AWS image carries it, so it runs from the Jupyter project's image with those
 * libraries, for the JupyterHub version the Release Guide gives the release, to which Floci adds Sparkmagic ({@link
 * #INSTALL}), in a container of its own that shares the primary node's network. Its users' homes are a volume of the
 * cluster's ({@link #HOMES}), as on EMR they are on the primary node's own disk, which "does not persist through
 * cluster termination". Sparkmagic's {@code config.json} points its kernels at the cluster's Livy, then takes the
 * cluster's {@code jupyter-sparkmagic-conf} ({@link #sparkmagicConfig}). Its users' notebooks are saved in Floci's S3
 * where the cluster's {@code jupyter-s3-conf} says so ({@link #s3Bucket}). Clients outside the cluster reach it through
 * Floci on a host of the cluster's own ({@link EmrJupyterHubRoutes}).
 */
final class EmrJupyterHub {

    /** The application's name, as the Release Guide's list of applications spells it. */
    static final String APPLICATION = "JupyterHub";
    /** The classification that "updates values in the config.json file for Sparkmagic". */
    static final String SPARKMAGIC_CLASSIFICATION = "jupyter-sparkmagic-conf";
    /** The classification with which "notebooks saved by a user persist in Amazon S3". */
    static final String S3_CLASSIFICATION = "jupyter-s3-conf";
    /**
     * Its property "enabling Amazon S3 persistence", and the one naming "a bucket in Amazon S3 where notebooks are
     * saved".
     */
    static final String S3_ENABLED = "s3.persistence.enabled";
    static final String S3_BUCKET = "s3.persistence.bucket";
    /** The component label of a cluster's JupyterHub container, which goes with its primary node's. */
    static final String COMPONENT = "emr-jupyterhub";
    /** The label under Floci's host name of the hosts clients outside the cluster reach a cluster's JupyterHub at. */
    static final String HOST_LABEL = "emr-jupyterhub";
    /** JupyterHub's port, "https://MasterNodeDNS:9443". */
    static final int PORT = 9443;
    /**
     * The image Floci's JupyterHub runs from by default, {@code %s} the release's JupyterHub version: the Jupyter
     * project's image with JupyterHub, PAM, conda and the scientific Python libraries, to which Floci adds Sparkmagic.
     */
    static final String DEFAULT_IMAGE = "jupyter/scipy-notebook:hub-%s";
    /** JupyterHub's administrator, who "can add and remove other users", and the password it signs in with. */
    static final String ADMIN = "jovyan";
    static final String ADMIN_PASSWORD = "jupyter";
    /**
     * Where the container's users' homes are, the cluster's volume for JupyterHub: as on EMR, where the primary node's
     * {@code /var/lib/jupyter/home} is the container's {@code /home}, so they outlive a new container of JupyterHub's.
     * Docker fills the volume from the image's at its first use, the administrator's home among it.
     */
    static final String HOMES = "/home";
    /** Where JupyterHub's configuration, its certificate and Sparkmagic's {@code config.json} go, as on EMR. */
    static final String CONF = "/etc/jupyter/conf";
    /**
     * Where JupyterHub keeps its database, its users and their tokens, and the secret its cookies are signed with: on
     * the cluster's volume, readable by root alone, so a new container of a cluster still up keeps its users signed in
     * and their tokens working, as Hue's does.
     */
    static final String STATE = HOMES + "/.jupyterhub";
    /** The variable the container's entrypoint writes {@code jupyterhub_config.py} from. */
    static final String HUB_CONFIG_VARIABLE = "FLOCI_JUPYTERHUB_CONFIG";
    /** The variable it writes Sparkmagic's {@code config.json} from. */
    static final String SPARKMAGIC_CONFIG_VARIABLE = "FLOCI_SPARKMAGIC_CONFIG";
    /** The variable it writes the notebook servers' {@code jupyter_notebook_config.py} from. */
    static final String NOTEBOOK_CONFIG_VARIABLE = "FLOCI_NOTEBOOK_CONFIG";
    /**
     * The start of the variables JupyterHub passes each user's notebook server of where its notebooks are saved: their
     * bucket, Floci's endpoint as the primary node reaches it, the cluster's Region and the session of the cluster's
     * instance profile. Not AWS's own variables, which would send the AWS SDK of a user's notebook to AWS with them.
     */
    static final String S3_VARIABLES = "FLOCI_S3_";
    static final String S3_BUCKET_VARIABLE = S3_VARIABLES + "BUCKET";
    static final String S3_ENDPOINT_VARIABLE = S3_VARIABLES + "ENDPOINT";
    static final String S3_REGION_VARIABLE = S3_VARIABLES + "REGION";
    static final String S3_ACCESS_KEY_ID_VARIABLE = S3_VARIABLES + "ACCESS_KEY_ID";
    static final String S3_SECRET_ACCESS_KEY_VARIABLE = S3_VARIABLES + "SECRET_ACCESS_KEY";
    static final String S3_SESSION_TOKEN_VARIABLE = S3_VARIABLES + "SESSION_TOKEN";
    /** JupyterHub as Floci runs it beside a cluster's primary node, in its container {@code emr-<id>-jupyterhub}. */
    static final EmrSidecar SIDECAR = new EmrSidecar(APPLICATION, COMPONENT, HOST_LABEL, "jupyterhub", HOMES);
    /**
     * What Floci runs, as root, in a container of {@link #DEFAULT_IMAGE} to make the image its JupyterHub runs from:
     * Sparkmagic, its PySpark, Spark and SparkR kernels, and the libraries it needs, and s3contents, the notebook
     * servers' contents manager that saves notebooks in S3, from conda-forge, the image's own channel, conda checking
     * each package against the checksum the channel publishes for it, and nothing the image has changed. Its {@code
     * HOME} is root's own, as the image's is the administrator's home, where the kernels' installation would leave
     * files only root may change. Sparkmagic 0.20.5 is the last to run on the image's notebook server, version 6, and
     * s3contents 0.11.1 the last on its Python, 3.9.
     */
    static final String INSTALL = "HOME=/root mamba install -y -q --freeze-installed -c conda-forge"
            + " sparkmagic=0.20.5 hdijupyterutils=0.20.5 autovizwidget=0.20.5 s3contents=0.11.1"
            + " && mamba clean -a -y -q";
    /**
     * Floci's {@code jupyterhub_config.py}: HTTPS at {@link #PORT} with the container's certificate, its database and
     * cookie secret in {@link #STATE}, {@link #ADMIN} its administrator, and every user's kernels reading Sparkmagic's
     * {@code config.json} from {@link #CONF}. They name the file, not its folder, as Sparkmagic writes its logs in the
     * folder, which is root's: an absolute file wins over the folder, {@code ~/.sparkmagic} by default, the user's own,
     * where the logs go then. Each user's notebook server reads {@link #NOTEBOOK_CONFIG} from {@link #CONF} too, before
     * the image's own configuration, and gets the container's {@link #S3_VARIABLES} variables, where it has them.
     */
    static final String HUB_CONFIG = String.format("""
            c.JupyterHub.port = %2$d
            c.JupyterHub.ssl_cert = '%1$s/server.crt'
            c.JupyterHub.ssl_key = '%1$s/server.key'
            c.JupyterHub.db_url = 'sqlite:///%4$s/jupyterhub.sqlite'
            c.JupyterHub.cookie_secret_file = '%4$s/jupyterhub_cookie_secret'
            c.Authenticator.admin_users = {'%3$s'}
            import os
            c.Spawner.environment = {
                'SPARKMAGIC_CONF_FILE': '%1$s/config.json',
                'JUPYTER_CONFIG_PATH': '%1$s',
                **{name: value for name, value in os.environ.items() if name.startswith('%5$s')},
            }
            """, CONF, PORT, ADMIN, STATE, S3_VARIABLES);
    /**
     * Floci's {@code jupyter_notebook_config.py}, of each user's notebook server: where it has {@link
     * #S3_BUCKET_VARIABLE}, s3contents' manager of its notebooks, which saves them in that bucket's {@code
     * jupyter/<user>}, as EMR saves "Notebooks for each user ... to a jupyter/{{jupyterhub-user-name}} folder in the
     * specified bucket", reaching Floci's S3 at its endpoint, path-style, as its host has no bucket's name under it,
     * signing for the cluster's Region with the session it has.
     */
    static final String NOTEBOOK_CONFIG = String.format("""
            import os
            if os.environ.get('%1$s'):
                c.NotebookApp.contents_manager_class = 's3contents.S3ContentsManager'
                c.S3ContentsManager.bucket = os.environ['%1$s']
                c.S3ContentsManager.prefix = 'jupyter/' + os.environ['JUPYTERHUB_USER']
                c.S3ContentsManager.endpoint_url = os.environ['%2$s']
                c.S3ContentsManager.region_name = os.environ['%3$s']
                c.S3ContentsManager.access_key_id = os.environ['%4$s']
                c.S3ContentsManager.secret_access_key = os.environ['%5$s']
                c.S3ContentsManager.session_token = os.environ.get('%6$s') or None
                c.S3ContentsManager.s3fs_config_kwargs = {'s3': {'addressing_style': 'path'}}
            """, S3_BUCKET_VARIABLE, S3_ENDPOINT_VARIABLE, S3_REGION_VARIABLE, S3_ACCESS_KEY_ID_VARIABLE,
            S3_SECRET_ACCESS_KEY_VARIABLE, S3_SESSION_TOKEN_VARIABLE);
    /**
     * What the container runs, as root: the folder of JupyterHub's state, readable by root alone, a self-signed
     * certificate for its HTTPS, readable by root alone too, Floci's {@code jupyterhub_config.py}, Sparkmagic's {@code
     * config.json} and the notebook servers' {@code jupyter_notebook_config.py} from their variables, the
     * administrator's password, and its home given to it, whatever user
     * an earlier image wrote it as; then JupyterHub, with root's own {@code HOME}, which signs its users in through PAM
     * and starts each one's notebook server as that user.
     */
    static final String ENTRYPOINT = String.format("""
            mkdir -p %7$s && chmod 700 %7$s || exit
            mkdir -p %1$s && cd %1$s || exit
            openssl req -x509 -nodes -newkey rsa:2048 -days 3650 -subj /CN=localhost \\
                -keyout server.key -out server.crt 2>/dev/null || exit
            chmod 600 server.key || exit
            printf '%%s\\n' "$%2$s" > jupyterhub_config.py || exit
            printf '%%s\\n' "$%3$s" > config.json || exit
            printf '%%s\\n' "$%8$s" > jupyter_notebook_config.py || exit
            echo '%4$s:%5$s' | chpasswd || exit
            chown -R %4$s: %6$s/%4$s || exit
            exec env HOME=/root jupyterhub -f %1$s/jupyterhub_config.py
            """, CONF, HUB_CONFIG_VARIABLE, SPARKMAGIC_CONFIG_VARIABLE, ADMIN, ADMIN_PASSWORD, HOMES, STATE,
            NOTEBOOK_CONFIG_VARIABLE);
    /**
     * Why a cluster's JupyterHub is refused with IAM enforcement on: its administrator signs in with the password every
     * cluster's has, and only those who reach the primary node's network reach it on AWS.
     */
    static final String UI_REFUSED = "The JupyterHub of EMR cluster %s signs its administrator in with the password"
            + " every cluster's has, and on AWS only those who reach the primary node's network reach it, so Floci does"
            + " not serve it with IAM enforcement on, where any caller reaching Floci would.";
    // Sparkmagic's settings of a kernel's Livy that Floci's config.json gives each of its kernels.
    private static final String[] KERNELS = {"kernel_python_credentials", "kernel_scala_credentials",
            "kernel_r_credentials"};

    private EmrJupyterHub() {
    }

    /** The image JupyterHub runs from: {@code template}'s {@code %s}, where it has one, as the release's version. */
    static String image(String template, String version) {
        return template.contains("%s") ? String.format(template, version) : template;
    }

    /**
     * Sparkmagic's {@code config.json} for a cluster: each of its kernels' Livy, unauthenticated, at the primary node,
     * {@code host}, on {@code livyPort}, over HTTPS where {@code livyTls} ({@link EmrLivy#TLS_VARIABLE}), its
     * certificate taken as it is, {@code ignore_ssl_errors}, as AWS documents no setting of Sparkmagic's for it and the
     * cluster's certificates need not name the primary node; then the cluster's {@code jupyter-sparkmagic-conf} {@code
     * properties}, each a key of the file in place of Floci's, its value the JSON it reads as, as in EMR's example,
     * where a kernel's settings are a JSON object, or the string it is where it reads as none.
     */
    static String sparkmagicConfig(String host, int livyPort, boolean livyTls, Map<String, String> properties,
                                   ObjectMapper objectMapper) {
        ObjectNode config = objectMapper.createObjectNode();
        for (String kernel : KERNELS) {
            config.putObject(kernel).put("username", "").put("password", "")
                    .put("url", (livyTls ? "https://" : "http://") + host + ":" + livyPort).put("auth", "None");
        }
        if (livyTls) {
            config.put("ignore_ssl_errors", true);
        }
        properties.forEach((key, value) -> config.set(key, json(value, objectMapper)));
        return config.toString();
    }

    /**
     * The bucket a cluster's users' notebooks are saved in, from its {@code jupyter-s3-conf} {@code properties}: the
     * one {@link #S3_BUCKET} names where {@link #S3_ENABLED} is {@code true}, as in EMR's example, else null, where
     * they stay in their homes.
     */
    static String s3Bucket(Map<String, String> properties) {
        String bucket = properties.get(S3_BUCKET);
        return "true".equalsIgnoreCase(properties.getOrDefault(S3_ENABLED, "").trim()) && bucket != null
                && !bucket.isBlank() ? bucket.trim() : null;
    }

    // The JSON value reads as, or the string it is where it reads as none, an empty one among them.
    private static JsonNode json(String value, ObjectMapper objectMapper) {
        try {
            JsonNode read = objectMapper.readTree(value);
            if (read != null && !read.isMissingNode()) {
                return read;
            }
        } catch (JacksonException expected) {
            // Not JSON: Sparkmagic gets it as the string it is, below.
        }
        return objectMapper.getNodeFactory().stringNode(value);
    }
}
