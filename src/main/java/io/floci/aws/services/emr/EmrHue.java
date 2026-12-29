package io.floci.aws.services.emr;

import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;
import io.floci.aws.services.iam.model.SessionCreds;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Hue on a {@code docker} cluster whose {@code Applications} name it, with {@code floci.services.emr.hue.enabled} on:
 * no AWS image carries Hue, so it runs on the primary node from the Hue project's image of the version the Release
 * Guide's "Hue release history" gives the release, in a container of its own that shares that node's network, as a
 * daemon of that node does, where EMR's users open it at "http://master public DNS:8888". Its configuration is the
 * image's, then Floci's, which points it at the cluster's HDFS and YARN ({@link #flociIni}), then the cluster's
 * {@code hue-ini}, which "Change values in Hue's ini file" ({@link #clusterIni}): Hue reads every {@code .ini} file of
 * its configuration folder in the order of their names, a later one's settings winning. It keeps its users and
 * queries in its image's database, SQLite, in a volume of the cluster's ({@link #DATA}), as on EMR "Hue user
 * information and query histories are stored in a local MySQL database on the master node", so they stay while the
 * cluster does, through a new container of Hue's. It starts as the cluster becomes ready, with the primary node, and
 * clients outside the cluster reach it through Floci on a host of the cluster's own ({@link EmrHueRoutes}).
 */
final class EmrHue {

    /** The application's name, as the Release Guide's list of applications spells it. */
    static final String APPLICATION = "Hue";
    /** The classification that changes Hue's {@code hue.ini}, each of its sections a nested classification. */
    static final String CLASSIFICATION = "hue-ini";
    /** The component label of a cluster's Hue container, which goes with its primary node's. */
    static final String COMPONENT = "emr-hue";
    /** The label under Floci's host name of the hosts clients outside the cluster reach a cluster's Hue at. */
    static final String HOST_LABEL = "emr-hue";
    /** Hue's port, "http://master public DNS:8888", unless the cluster's {@code hue-ini} moves it ({@link #port}). */
    static final int DEFAULT_PORT = 8888;
    /**
     * How long Hue may send nothing before Floci gives up a request to it: Hue's own bound, as its server kills a
     * worker "silent for more than" 900 seconds (Hue 4.11.0's {@code rungunicornserver}), the only one a browser
     * reaching Hue on the primary node meets on EMR. Hue answers the request that opens a Spark notebook session only
     * once Livy has the session idle, which it waits about two minutes for.
     */
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(900);
    /** The section of {@code hue.ini} that holds the server's own settings, and the setting of its port in it. */
    static final String DESKTOP = "desktop";
    static final String HTTP_PORT = "http_port";
    /**
     * The settings of that section that name the PEM certificate and private key Hue serves HTTPS with, which it does
     * where both name one (Hue 4.11.0's {@code is_https_enabled}): "By default, Hue supports TLS when in-transit
     * encryption is enabled", {@code http_port} 8888, from emr-7.4.0 (Management Guide, the in-transit table, which
     * points to Hue's "Configure Hue with HTTPS / SSL" for its settings).
     */
    static final String SSL_CERTIFICATE = "ssl_certificate";
    static final String SSL_PRIVATE_KEY = "ssl_private_key";
    /** The user Hue's server runs as, and asks the cluster's HDFS as for the users it acts for. */
    static final String USER = "hue";
    /**
     * The properties the cluster's nodes' {@code core-site.xml} gets, which let the server act for the users signed in
     * to it, as Hue asks WebHDFS for each of them ({@code doas}): "hadoop.proxyuser.hue.hosts" and "groups".
     */
    static final Map<String, String> PROXY_USER = ClusterStorage.Yarn.proxyUser(USER);
    /** The variable holding Floci's {@code .ini} file ({@link #flociIni}). */
    static final String FLOCI_INI_VARIABLE = "FLOCI_HUE_INI";
    /** The variable holding the cluster's {@code hue-ini} as an {@code .ini} file ({@link #clusterIni}). */
    static final String CLUSTER_INI_VARIABLE = "FLOCI_HUE_CLUSTER_INI";
    /**
     * The variable holding the {@code hive-site.xml} Hue reads whether the cluster's HiveServer2 serves TLS from
     * ({@link #hiveSite}), set where it does.
     */
    static final String HIVE_SITE_VARIABLE = "FLOCI_HUE_HIVE_SITE";
    /** The variable holding the folder Hue reads that {@code hive-site.xml} from ({@link #hiveConf}). */
    static final String HIVE_CONF_VARIABLE = "FLOCI_HUE_HIVE_CONF";
    /** The section of {@code hue.ini} that holds the Hive editor's settings, and its folder of Hive's in it. */
    static final String BEESWAX = "beeswax";
    static final String HIVE_CONF_DIR = "hive_conf_dir";
    /**
     * Where Hue reads {@code hive-site.xml} unless the cluster's {@code hue-ini} moves it, its {@link #HIVE_CONF_DIR}'s
     * default, which the image does not have, as on the primary node of EMR, where Hive's configuration is.
     */
    static final String HIVE_CONF = "/etc/hive/conf";
    /**
     * Hue's configuration folder in its image, whose {@code hue.ini} and {@code z-hue-overrides.ini} come before the
     * files Floci writes there.
     */
    static final String CONF = "/usr/share/hue/desktop/conf";
    /** Floci's file, after the image's, and the cluster's, after Floci's, in the order Hue reads them. */
    static final String FLOCI_INI = "zy-floci.ini";
    static final String CLUSTER_INI = "zz-cluster.ini";
    /**
     * Where the container keeps Hue's database and its session signing key, the cluster's volume for Hue: a folder
     * the image does not have, which its user gets as the container starts.
     */
    static final String DATA = "/var/lib/hue";
    /** Hue's database, SQLite, its image's engine, in {@link #DATA}. */
    static final String DATABASE = DATA + "/desktop.db";
    /** Hue's session signing key, made at the first start on the cluster's volume, in {@link #DATA}. */
    static final String SECRET_KEY = DATA + "/secret_key";
    /** Hue as Floci runs it beside a cluster's primary node: its container {@code emr-<cluster id>-hue}. */
    static final EmrSidecar SIDECAR = new EmrSidecar(APPLICATION, COMPONENT, HOST_LABEL, "hue", DATA);
    /**
     * What the container runs, as root, in the image's folder: the session signing key made where the volume has none,
     * readable by the image's user alone, everything on the volume given to that user, whatever user an earlier image
     * wrote it as, the two files written, the {@code hive-site.xml} Hue reads where it is given one, in the folder it
     * reads it from, and the private key of the node's PEM certificates given to that user where the container holds
     * it ({@link ClusterStorage.Hue#tls}), then the image's own start, as that user, which migrates Hue's database and
     * runs its server.
     * {@code runuser}, of util-linux, is in the images of Hue 4.10.0 and 4.11.0, where {@code setpriv} is only in the
     * later.
     */
    static final String ENTRYPOINT = String.format("""
            [ -s %8$s ] || (umask 077 && head -c 48 /dev/urandom | base64 -w 0 > %8$s.new && mv %8$s.new %8$s) || exit
            chown -R %6$s:%6$s %7$s || exit
            printf '%%s\\n' "$%1$s" > %3$s/%4$s || exit
            printf '%%s\\n' "$%2$s" > %3$s/%5$s || exit
            [ -z "${%9$s:-}" ] || { mkdir -p "$%10$s" && printf '%%s' "$%9$s" > "$%10$s/hive-site.xml"; } || exit
            [ ! -f %11$s ] || chown %6$s:%6$s %11$s || exit
            exec runuser -u %6$s -- ./startup.sh
            """, FLOCI_INI_VARIABLE, CLUSTER_INI_VARIABLE, CONF, FLOCI_INI, CLUSTER_INI, USER, DATA, SECRET_KEY,
            HIVE_SITE_VARIABLE, HIVE_CONF_VARIABLE, EmrTlsCertificates.PEM_PRIVATE_KEY);
    /**
     * Why the host of a cluster's Hue refuses with IAM enforcement on: the cluster's id. Floci's: no AWS API serves
     * Hue.
     */
    static final String UI_REFUSED = "The Hue of EMR cluster %s makes whoever signs in to it first its superuser, and"
            + " on AWS only those who reach the primary node's network reach it, so Floci does not serve it with IAM"
            + " enforcement on, where any caller reaching Floci would.";
    // What ConfigObj quotes a value starting or ending with: whitespace and quotes (configobj.py's wspace_plus).
    private static final String QUOTED_AT_ENDS = " \r\n\u000B\t'\"";

    private EmrHue() {
    }

    /** The image Hue runs from: {@code template}'s {@code %s}, where it has one, as the release's Hue version. */
    static String image(String template, String version) {
        return template.contains("%s") ? String.format(template, version) : template;
    }

    /**
     * Floci's settings of a cluster's Hue, as an {@code .ini} file: its session signing key, the cluster's own, read
     * from {@link #SECRET_KEY} in place of the one every container of Hue's image shares; its server on every address
     * of the primary node at {@link #DEFAULT_PORT}; its database at {@link #DATABASE}; and the cluster's HDFS, its
     * NameNode and WebHDFS, and YARN, its ResourceManager and JobHistory server, on the primary node, {@code host}, and
     * its Spark History Server where {@code sparkHistory}, at the ports Floci's nodes give them; and its Livy server,
     * for Hue's Spark notebook, its Oozie server, for Hue's Oozie editor, and its HiveServer2, for Hue's Hive editor,
     * on that node at {@code livyPort}, {@code ooziePort} and {@code hiveServerPort}, each where it is not 0, as "To
     * use the Hue Notebook for Spark, you must install Hue with Livy and Spark", the first over HTTPS where {@code
     * livyTls} ({@link EmrLivy#TLS_VARIABLE}), the second where {@code oozieTls} ({@link EmrOozie#https}) and the
     * last over TLS where {@code hiveServerTls} ({@link #hiveSite}), their certificates taken as they are, as those
     * below; and its S3 browser on Floci's S3 where {@code s3} is not
     * null ({@link S3}). Its ResourceManager is reached over HTTPS where {@code yarnHttps}, its JobHistory server on
     * its HTTPS port where {@code jobHistoryHttps} and its Spark History Server on its own where {@code
     * sparkHistoryHttps} ({@link EmrClusterStorage#yarnHttps}, {@link EmrClusterStorage#jobHistoryHttps}, {@link
     * ClusterStorage.Yarn#sparkHistoryHttps}), their certificates taken as they are: AWS documents no setting of Hue's
     * for them, and the cluster's certificates need not name the primary node.
     */
    static String flociIni(String host, boolean sparkHistory, boolean sparkHistoryHttps, boolean yarnHttps,
                           boolean jobHistoryHttps, int livyPort, boolean livyTls, int ooziePort, boolean oozieTls,
                           int hiveServerPort, boolean hiveServerTls, S3 s3) {
        String yarn = (yarnHttps ? "https://" : "http://") + host + ":" + EmrClusterStorage.RESOURCE_MANAGER_WEB_PORT;
        // The image's key emptied, as Hue reads the script's only where no key is set.
        StringBuilder ini = new StringBuilder()
                .append("[").append(DESKTOP).append("]\n")
                .append("secret_key=\n")
                .append("secret_key_script=cat ").append(SECRET_KEY).append('\n')
                .append("http_host=0.0.0.0\n")
                .append(HTTP_PORT).append('=').append(DEFAULT_PORT).append('\n')
                .append("[[database]]\n")
                .append("name=").append(DATABASE).append('\n')
                .append("[hadoop]\n")
                .append("[[hdfs_clusters]]\n")
                .append("[[[default]]]\n")
                .append("fs_defaultfs=hdfs://").append(host).append(":8020\n")
                .append("webhdfs_url=http://").append(host).append(":9870/webhdfs/v1\n")
                .append("[[yarn_clusters]]\n")
                .append("[[[default]]]\n")
                .append("resourcemanager_host=").append(host).append('\n')
                .append("resourcemanager_api_url=").append(yarn).append('\n')
                .append("proxy_api_url=").append(yarn).append('\n')
                .append("history_server_api_url=").append(jobHistoryHttps ? "https://" : "http://").append(host)
                .append(':').append(jobHistoryHttps ? EmrServerlessSparkRunner.JOB_HISTORY_HTTPS_PORT
                        : EmrServerlessSparkRunner.JOB_HISTORY_WEB_PORT).append('\n');
        if (yarnHttps || jobHistoryHttps || sparkHistory && sparkHistoryHttps) {
            ini.append("ssl_cert_ca_verify=false\n");
        }
        if (sparkHistory) {
            ini.append("spark_history_server_url=").append(sparkHistoryHttps ? "https://" : "http://").append(host)
                    .append(':').append(sparkHistoryHttps ? EmrServerlessSparkRunner.SPARK_HISTORY_HTTPS_PORT
                            : EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT).append('\n');
        }
        if (livyPort > 0) {
            ini.append("[spark]\nlivy_server_url=").append(livyTls ? "https://" : "http://").append(host).append(':')
                    .append(livyPort).append('\n');
            if (livyTls) {
                ini.append("ssl_cert_ca_verify=false\n");
            }
        }
        if (ooziePort > 0) {
            ini.append("[liboozie]\noozie_url=").append(oozieTls ? "https://" : "http://").append(host).append(':')
                    .append(ooziePort).append("/oozie\n");
            if (oozieTls) {
                ini.append("ssl_cert_ca_verify=false\n");
            }
        }
        if (hiveServerPort > 0) {
            ini.append("[beeswax]\nhive_server_host=").append(host).append("\nhive_server_port=").append(hiveServerPort)
                    .append('\n');
            if (hiveServerTls) {
                ini.append("[[ssl]]\nvalidate=false\n");
            }
        }
        if (s3 != null) {
            URI floci = URI.create(s3.flociEndpoint());
            SessionCreds credentials = s3.credentials();
            ini.append("[aws]\n[[aws_accounts]]\n[[[default]]]\n")
                    .append("host=s3.").append(s3.region()).append('.').append(AwsRegions.dnsSuffixFor(s3.region()))
                    .append('\n')
                    .append("proxy_address=").append(floci.getHost()).append('\n')
                    .append("proxy_port=").append(floci.getPort() > 0 ? floci.getPort() : 80).append('\n')
                    .append("is_secure=false\n")
                    .append("access_key_id=").append(value(credentials.accessKeyId())).append('\n')
                    .append("secret_access_key=").append(value(credentials.secretAccessKey())).append('\n')
                    .append("security_token=").append(value(credentials.sessionToken())).append('\n');
        }
        return ini.toString();
    }

    /**
     * The {@code hive-site.xml} Hue reads, as it reads the primary node's on EMR, whether the cluster's HiveServer2
     * serves TLS from (its {@code beeswax.hive_site.hiveserver2_use_ssl}): the {@code hive.server2.use.SSL} of the
     * cluster's {@code hive-site}, on.
     */
    static String hiveSite() {
        return new String(EmrTlsCertificates.siteFile(Map.of(EmrService.HIVE_SERVER2_SSL, "true")),
                StandardCharsets.UTF_8);
    }

    /**
     * Where a cluster's Hue browses S3, as EMR's reaches it with "Amazon EMR IAM roles" (Release Guide, "Supported and
     * unsupported features of Hue on Amazon EMR"): the cluster's Region, whose S3 host its client signs for, as it
     * takes the signing Region from the host it reaches; Floci's endpoint as the primary node reaches it, which Hue
     * takes as its HTTP proxy, so each of its requests goes to Floci and none to AWS; and the session it signs with,
     * each of whose values Hue reads back as given, as a value of the cluster's {@code hue-ini}. Hue's own calling
     * format stays: path-style, the default of Hue 4.10.0 and 4.11.0.
     */
    record S3(String region, String flociEndpoint, SessionCreds credentials) {
    }

    /**
     * The cluster's {@code hue-ini} as an {@code .ini} file: the properties of each nested classification in the
     * section it names, a classification nested in one a subsection of its section, as "Using Hue with a remote
     * database in Amazon RDS" nests {@code database} in {@code desktop} for Hue's {@code [desktop]} {@code
     * [[database]]}, and the classification's own properties before any section; each section's properties before its
     * subsections, as Hue's ini format reads a setting after a subsection as the subsection's. A value of more than one
     * line goes in triple quotes, as that format writes one.
     */
    static String clusterIni(Section root) {
        StringBuilder ini = new StringBuilder();
        write(ini, root, 0);
        return ini.toString();
    }

    /**
     * The port the cluster's Hue takes: its {@code hue-ini}'s {@code desktop} {@code http_port}, else the default, as
     * for one that names no port, on which Hue itself fails to start.
     */
    static int port(Section root) {
        Section desktop = root.sections().get(DESKTOP);
        return EmrSparkSteps.port(desktop == null ? null : desktop.properties().get(HTTP_PORT), DEFAULT_PORT);
    }

    /**
     * Whether the cluster's Hue serves HTTPS on its port: its {@code hue-ini}'s {@code desktop} names both a {@link
     * #SSL_CERTIFICATE} and a {@link #SSL_PRIVATE_KEY}, as Hue reads them, an empty one naming none.
     */
    static boolean https(Section root) {
        Section desktop = root.sections().get(DESKTOP);
        return desktop != null && named(desktop.properties().get(SSL_CERTIFICATE))
                && named(desktop.properties().get(SSL_PRIVATE_KEY));
    }

    // Whether a setting names a file: Hue's Config takes an empty value as none.
    private static boolean named(String value) {
        return value != null && !value.isEmpty();
    }

    /**
     * The folder the cluster's Hue reads {@code hive-site.xml} from ({@link #hiveSite}): its {@code hue-ini}'s
     * {@code beeswax} {@code hive_conf_dir}, else {@link #HIVE_CONF}; an empty one, naming no folder, gives way to the
     * default.
     */
    static String hiveConf(Section root) {
        Section beeswax = root.sections().get(BEESWAX);
        String folder = beeswax == null ? null : beeswax.properties().get(HIVE_CONF_DIR);
        return folder == null || folder.isEmpty() ? HIVE_CONF : folder;
    }

    /**
     * A section of Hue's {@code .ini} file: its properties, and its subsections by name, each in the order the
     * cluster's configurations first give it.
     */
    record Section(Map<String, String> properties, Map<String, Section> sections) {

        /** No properties and no subsections. */
        static Section empty() {
            return new Section(new LinkedHashMap<>(), new LinkedHashMap<>());
        }

        /**
         * The sections {@code configurations}, a cluster's {@code hue-ini} configurations in their order, give, merged:
         * a later one's property winning, and a section several name holding what each gives it.
         */
        static Section merged(List<JsonNode> configurations) {
            Section root = empty();
            configurations.forEach(root::merge);
            return root;
        }

        private void merge(JsonNode configuration) {
            configuration.path("Properties").properties()
                    .forEach(property -> properties.put(property.getKey(), JsonNodes.asText(property.getValue())));
            for (JsonNode nested : configuration.path("Configurations")) {
                String name = JsonNodes.asText(nested.path("Classification"));
                if (name != null && !name.isEmpty()) {
                    sections.computeIfAbsent(name, ignored -> empty()).merge(nested);
                }
            }
        }
    }

    private static void write(StringBuilder ini, Section section, int depth) {
        section.properties().forEach((key, value) -> ini.append(key).append('=').append(value(value)).append('\n'));
        section.sections().forEach((name, nested) -> {
            ini.append("[".repeat(depth + 1)).append(name).append("]".repeat(depth + 1)).append('\n');
            write(ini, nested, depth + 1);
        });
    }

    // A value as Hue's ConfigObj reads it back, quoted as ConfigObj's own writer quotes one: empty, or with a comma, a
    // # or whitespace or a quote at either end, which ConfigObj would read as a list, a comment or less, in the quote
    // it does not hold; with a line break or both quotes, in triple quotes; any other as it is.
    private static String value(String value) {
        if (value.isEmpty()) {
            return "\"\"";
        }
        boolean bothQuotes = value.indexOf('\'') >= 0 && value.indexOf('"') >= 0;
        if (bothQuotes || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            String quotes = value.contains("'''") ? "\"\"\"" : "'''";
            return quotes + value + quotes;
        }
        if (QUOTED_AT_ENDS.indexOf(value.charAt(0)) < 0 && QUOTED_AT_ENDS.indexOf(value.charAt(value.length() - 1)) < 0
                && value.indexOf(',') < 0 && value.indexOf('#') < 0) {
            return value;
        }
        String quote = value.indexOf('"') >= 0 ? "'" : "\"";
        return quote + value + quote;
    }
}
