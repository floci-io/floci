package io.floci.aws.services.emr;

import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Apache Zeppelin's server on a {@code docker} cluster whose {@code Applications} name Zeppelin, with {@code
 * floci.services.emr.zeppelin.enabled} on: "Use Apache Zeppelin as a notebook for interactive data exploration", and
 * "Zeppelin server is found at port 8890" (Release Guide, "Apache Zeppelin"). No AWS image carries Zeppelin, so the
 * cluster's image takes Apache's build ({@link ZeppelinDistribution}) in {@link #HOME}. The server runs as a command
 * on the cluster, as Livy's does ({@link EmrLivy}): in a container of the cluster's image on its network, with the
 * cluster's Spark settings and its instance profile's credentials, so its Spark interpreter, a {@code spark-submit} in
 * client mode in that container, is a YARN application on the cluster. It listens on {@link #PORT}, or the port the
 * cluster's {@code zeppelin-env} or {@code zeppelin-site} names ({@link #port}), over HTTPS with the cluster's
 * in-transit encryption from emr-7.3.0 ({@link #TLS_SITE}), which Floci reaches and serves to clients outside the
 * cluster ({@link EmrZeppelinRoutes}).
 */
final class EmrZeppelin {

    /** The application's name, as the Release Guide's list of applications spells it. */
    static final String APPLICATION = "Zeppelin";
    /** Where the cluster's image keeps Floci's Zeppelin. */
    static final String HOME = "/usr/lib/zeppelin";
    /**
     * The first Spark Floci's Zeppelin 0.11.1 takes, and the first it does not: its Spark interpreter refuses a Spark
     * before 3.2.0 or from 4.0.0 ({@code SparkVersion}'s {@code MIN_SUPPORTED_VERSION} and {@code
     * UNSUPPORTED_FUTURE_VERSION}), as emr-5.36.2's 2.4.8.
     */
    static final List<Integer> FIRST_SPARK = List.of(3, 2);
    static final List<Integer> UNSUPPORTED_SPARK = List.of(4, 0);
    /** The port Zeppelin's server listens on, unless the cluster names another. */
    static final int PORT = 8890;
    /** The variable of {@code zeppelin-env.sh} that sets the port, which Zeppelin reads ahead of its site's. */
    static final String PORT_ENV = "ZEPPELIN_PORT";
    /** The property of {@code zeppelin-site.xml} that sets the port. */
    static final String PORT_PROPERTY = "zeppelin.server.port";
    /**
     * The variable of {@code zeppelin-env.sh} and the property of {@code zeppelin-site.xml} that turn HTTPS on, the
     * variable read ahead of the property, with which the server serves HTTPS alone, on the port of the two after them
     * (measured on Zeppelin 0.11.1).
     */
    static final String SSL_ENV = "ZEPPELIN_SSL";
    static final String SSL_PROPERTY = "zeppelin.ssl";
    static final String SSL_PORT_ENV = "ZEPPELIN_SSL_PORT";
    static final String SSL_PORT_PROPERTY = "zeppelin.server.ssl.port";
    /**
     * The properties of {@code zeppelin-site.xml} naming the key store Zeppelin serves HTTPS with, its type and its
     * passwords, by the key of the node's {@code ssl-server.xml} whose value each takes, after {@code ssl.server.}.
     */
    static final Map<String, String> KEY_STORE_SETTINGS = keyStoreSettings();
    /**
     * Floci's properties of {@code zeppelin-site.xml} where the cluster's in-transit encryption has PEM certificates,
     * from emr-7.3.0, ahead of the cluster's, which replace any of them: HTTPS on, as "By default, Zeppelin supports
     * TLS when you enable in-transit encryption in your EMR cluster", {@code zeppelin.server.ssl.port} 8890 from
     * 7.3.0 (Management Guide, the in-transit table, which points to Zeppelin's "SSL Configuration" for its
     * settings), with the key store the node's {@code ssl-server.xml} names, each of {@link #KEY_STORE_SETTINGS} a
     * placeholder, {@code @ssl.server.<key>@}, which the server's command replaces with the value of that file
     * ({@link #TLS_VARIABLE}), as Livy's command reads it ({@link EmrLivy#TLS_VARIABLE}).
     */
    static final Map<String, String> TLS_SITE = tlsSite();
    /** What Floci asks the server for to know it answers: its REST API's version. */
    static final String PROBE_PATH = "/api/version";
    /** The label of the host of a cluster's own that reaches its Zeppelin server through Floci. */
    static final String HOST_LABEL = "emr-zeppelin";
    /**
     * Why the host of a cluster's own does not reach its Zeppelin server with IAM enforcement on; no source gives it,
     * as no AWS API serves Zeppelin: the cluster's id.
     */
    static final String SERVER_REFUSED = "Zeppelin's server on EMR cluster %s takes no credentials, and on AWS only"
            + " those who reach the primary node's network reach it, so Floci does not serve it with IAM enforcement"
            + " on, where any caller reaching Floci would run code on the cluster.";
    /**
     * The {@code export} lines of the cluster's {@code zeppelin-env}, which follow Floci's in {@code zeppelin-env.sh}.
     */
    static final String ENV_VARIABLE = "FLOCI_ZEPPELIN_ENV";
    /** The whole {@code zeppelin-site.xml}: Floci's properties, then the cluster's {@code zeppelin-site}. */
    static final String SITE_VARIABLE = "FLOCI_ZEPPELIN_SITE";
    /** The port the server listens on ({@link #port}). */
    static final String PORT_VARIABLE = "FLOCI_ZEPPELIN_PORT";
    /**
     * Set where the server's site holds {@link #TLS_SITE}, whose placeholders its command replaces with the values of
     * the node's {@code ssl-server.xml} ({@link EmrTlsCertificates#SSL_SERVER_READER}).
     */
    static final String TLS_VARIABLE = "FLOCI_ZEPPELIN_HTTPS";
    /**
     * Whether the server serves HTTPS ({@link #https}), which its command exports as {@link #SSL_ENV} after the
     * cluster's {@code zeppelin-env}, so the variables of the cluster's {@code spark-env}, which the server's process
     * gets for its Spark interpreter, do not change it, as they do not on EMR, where they are Spark's alone.
     */
    static final String SSL_VARIABLE = "FLOCI_ZEPPELIN_SSL";
    /** The folder of the cluster's image holding Floci's command for the server, and its name. */
    static final String COMMAND_FOLDER = HOME + "/bin";
    static final String COMMAND_NAME = "floci-zeppelin-server";
    /** Where the server keeps what it writes, as the image's {@link #HOME} is not its own to write in. */
    static final String WORK = "/tmp/floci-zeppelin";
    /**
     * The edit that gives the Spark interpreter's {@code spark.submit.deployMode} the default {@code client}, which its
     * {@code interpreter/spark/interpreter-setting.json} leaves empty: Zeppelin 0.11.1's launcher refuses a
     * {@code yarn} master with no deploy mode ("master is set as yarn, but spark.submit.deployMode is not specified"),
     * and has no variable that sets one. In client mode the interpreter's driver runs beside the server, as on EMR,
     * where "you can find the Spark driver logs in /mnt/var/log/zeppelin/zeppelin-interpreter-spark-##########.log" on
     * the primary node; an interpreter setting the user saves still sets another.
     */
    static final ApacheDistribution.Edit DEPLOY_MODE_EDIT = new ApacheDistribution.Edit(
            "(\"propertyName\": \"spark\\.submit\\.deployMode\",\\s*\"defaultValue\": )\"\"", "$1\"client\"");
    /** The Spark interpreter's settings, by their path under {@link #HOME}, which {@link #DEPLOY_MODE_EDIT} edits. */
    static final String SPARK_INTERPRETER_SETTINGS = "interpreter/spark/interpreter-setting.json";
    /**
     * Floci's properties of {@code zeppelin-site.xml}, ahead of the cluster's, which replace any of them: Zeppelin's
     * notebooks, the web archives it unpacks, and the Maven repository its interpreters' dependencies go in, each of
     * which it would otherwise keep in its own folder.
     */
    static final Map<String, String> SITE = flociSite();
    /**
     * Floci's command for the server, which runs after Floci's Spark and Hadoop configurations of the container's own
     * are set up, as a step's command does. It gives Zeppelin a configuration folder of its own, where Zeppelin also
     * writes its interpreters' settings: {@code zeppelin-site.xml} as {@link #SITE_VARIABLE} holds it, where {@link
     * #TLS_VARIABLE} is set each placeholder of {@link #TLS_SITE} replaced with the value of the node's {@code
     * ssl-server.xml}, as written there, so in that file's escaping; {@code zeppelin-env.sh} with the image's Spark,
     * YARN as its master, which the Spark interpreter's {@code spark.master} takes, Hadoop's configuration, Zeppelin's
     * logs in {@link #WORK}, PySpark's Python as the image's {@code spark-env.sh} sets it, Python 3, unless the
     * cluster's {@code spark-env} exports another, then the cluster's {@code zeppelin-env}, then the address and port
     * Floci reaches it at, as its HTTP port and its HTTPS one, and whether it serves HTTPS ({@link #SSL_VARIABLE}),
     * which the cluster's do not change; and Zeppelin's {@code log4j.properties}, its log on the standard output too.
     * The server needs no Hadoop of its own, its Spark interpreter's {@code spark-submit} bringing Spark's, so its
     * class path takes none ({@code USE_HADOOP}). Zeppelin's {@code zeppelin.sh} runs the server in the foreground, so
     * the command runs as long as it does.
     */
    static final String SERVER_COMMAND = """
            #!/bin/bash
            conf=%2$s/conf
            mkdir -p "$conf" %2$s/logs %2$s/run || exit
            site=$%4$s
            %8$s
            if [ -n "${%7$s:-}" ]; then
              for key in %9$s; do
                site=${site//"@ssl.server.$key@"/"$(ssl_server "$key")"}
              done
            fi
            printf '%%s\\n' "$site" > "$conf/zeppelin-site.xml" || exit
            cp %1$s/conf/log4j.properties %1$s/conf/log4j2.properties "$conf/" || exit
            echo 'log4j.rootLogger = INFO, stdout, dailyfile' >> "$conf/log4j.properties" || exit
            {
              echo 'export SPARK_HOME=/usr/lib/spark'
              echo 'export SPARK_MASTER=yarn'
              echo "export HADOOP_CONF_DIR=${HADOOP_CONF_DIR:-/etc/hadoop/conf}"
              echo 'export USE_HADOOP=false'
              echo 'export ZEPPELIN_LOG_DIR=%2$s/logs'
              echo 'export ZEPPELIN_PID_DIR=%2$s/run'
              echo 'export PYSPARK_PYTHON=${PYSPARK_PYTHON:-/usr/bin/python3}'
              echo 'export PYSPARK_DRIVER_PYTHON=${PYSPARK_DRIVER_PYTHON:-/usr/bin/python3}'
              [ -z "${%3$s:-}" ] || printf '%%s\\n' "$%3$s"
              echo 'export ZEPPELIN_ADDR=0.0.0.0'
              echo "export %6$s=$%5$s"
              echo "export %10$s=$%5$s"
              echo "export %11$s=$%12$s"
            } > "$conf/zeppelin-env.sh" || exit
            export ZEPPELIN_CONF_DIR="$conf"
            exec %1$s/bin/zeppelin.sh
            """.formatted(HOME, WORK, ENV_VARIABLE, SITE_VARIABLE, PORT_VARIABLE, PORT_ENV, TLS_VARIABLE,
            EmrTlsCertificates.SSL_SERVER_READER, String.join(" ", KEY_STORE_SETTINGS.values()), SSL_PORT_ENV, SSL_ENV,
            SSL_VARIABLE);

    private EmrZeppelin() {
    }

    // SITE, in the order zeppelin-site.xml lists it.
    private static Map<String, String> flociSite() {
        Map<String, String> site = new LinkedHashMap<>();
        site.put("zeppelin.notebook.dir", WORK + "/notebook");
        site.put("zeppelin.war.tempdir", WORK + "/webapps");
        site.put("zeppelin.interpreter.localRepo", WORK + "/local-repo");
        site.put("zeppelin.dep.localrepo", WORK + "/local-repo");
        return Collections.unmodifiableMap(site);
    }

    // KEY_STORE_SETTINGS, in the order zeppelin-site.xml lists them.
    private static Map<String, String> keyStoreSettings() {
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put("zeppelin.ssl.keystore.path", "keystore.location");
        settings.put("zeppelin.ssl.keystore.type", "keystore.type");
        settings.put("zeppelin.ssl.keystore.password", "keystore.password");
        settings.put("zeppelin.ssl.key.manager.password", "keystore.keypassword");
        return Collections.unmodifiableMap(settings);
    }

    // TLS_SITE, in the order zeppelin-site.xml lists it.
    private static Map<String, String> tlsSite() {
        Map<String, String> site = new LinkedHashMap<>();
        site.put(SSL_PROPERTY, "true");
        KEY_STORE_SETTINGS.forEach((property, key) -> site.put(property, "@ssl.server." + key + "@"));
        return Collections.unmodifiableMap(site);
    }

    /** Whether Floci's Zeppelin takes the Spark the release's catalog entry names; none it does not list. */
    static boolean takesSparkOf(String releaseLabel) {
        return EmrReleaseCatalog.applicationVersion(releaseLabel, "Spark").filter(EmrZeppelin::takesSpark)
                .isPresent();
    }

    /** Whether Floci's Zeppelin takes a Spark of that version, by its major and minor numbers. */
    static boolean takesSpark(String version) {
        String[] numbers = version.split("[.-]");
        if (numbers.length < 2 || !numbers[0].matches("\\d+") || !numbers[1].matches("\\d+")) {
            return false;
        }
        int major = Integer.parseInt(numbers[0]);
        int minor = Integer.parseInt(numbers[1]);
        return compare(major, minor, FIRST_SPARK) >= 0 && compare(major, minor, UNSUPPORTED_SPARK) < 0;
    }

    private static int compare(int major, int minor, List<Integer> version) {
        return major != version.get(0) ? Integer.compare(major, version.get(0)) : Integer.compare(minor, version.get(1));
    }

    /**
     * The port Zeppelin's server listens on with the cluster's {@code zeppelin-env} and {@code zeppelin-site}, Floci's
     * site holding {@link #TLS_SITE} where {@code tls}: over HTTPS ({@link #https}), the {@link #SSL_PORT_ENV} the
     * first exports, else the second's {@link #SSL_PORT_PROPERTY}, else {@link #PORT}, as EMR's table gives it; over
     * HTTP, the {@link #PORT_ENV} the first exports, else the second's {@link #PORT_PROPERTY}, else {@link #PORT}, as
     * Zeppelin reads a variable ahead of its site's property; a value that names no port gives way to the next.
     */
    static int port(boolean tls, Map<String, String> zeppelinEnvironment, Map<String, String> zeppelinSite) {
        boolean https = https(tls, zeppelinEnvironment, zeppelinSite);
        return EmrSparkSteps.port(zeppelinEnvironment.get(https ? SSL_PORT_ENV : PORT_ENV),
                EmrSparkSteps.port(zeppelinSite.get(https ? SSL_PORT_PROPERTY : PORT_PROPERTY), PORT));
    }

    /**
     * Whether Zeppelin's server serves HTTPS with the cluster's {@code zeppelin-env} and {@code zeppelin-site}, Floci's
     * site holding {@link #TLS_SITE} where {@code tls}: the {@link #SSL_ENV} the first exports, else the second's
     * {@link #SSL_PROPERTY}, else Floci's, as Zeppelin reads either as a boolean.
     */
    static boolean https(boolean tls, Map<String, String> zeppelinEnvironment, Map<String, String> zeppelinSite) {
        String on = zeppelinEnvironment.getOrDefault(SSL_ENV, zeppelinSite.getOrDefault(SSL_PROPERTY,
                String.valueOf(tls)));
        return Boolean.parseBoolean(on.strip());
    }

    /**
     * The server's {@code zeppelin-site.xml}: {@link #SITE}, {@link #TLS_SITE} where {@code tls}, then the cluster's
     * {@code zeppelin-site}.
     */
    static String site(Map<String, String> zeppelinSite, boolean tls) {
        Map<String, String> properties = new LinkedHashMap<>(SITE);
        if (tls) {
            properties.putAll(TLS_SITE);
        }
        properties.putAll(zeppelinSite);
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\"?>\n<configuration>\n");
        properties.forEach((name, value) ->
                xml.append(EmrServerlessSparkRunner.siteProperty(name, value)).append('\n'));
        return xml.append("</configuration>").toString();
    }

    /**
     * The variables the server's command runs with ({@link #SERVER_COMMAND}): those the cluster's {@code spark-env}
     * exports, as a step's container gets them, for its Spark interpreter's {@code spark-submit}; the cluster's {@code
     * zeppelin-env} where it exports any; the server's {@code zeppelin-site.xml}, with {@link #TLS_SITE} where {@code
     * tls}, and {@link #TLS_VARIABLE} then; the port the server listens on; and whether it serves HTTPS.
     */
    static Map<String, String> environment(Map<String, String> sparkEnvironment,
                                           Map<String, String> zeppelinEnvironment, Map<String, String> zeppelinSite,
                                           boolean tls) {
        Map<String, String> variables = new LinkedHashMap<>(sparkEnvironment);
        if (!zeppelinEnvironment.isEmpty()) {
            variables.put(ENV_VARIABLE, EmrServerlessSparkRunner.exportLines(zeppelinEnvironment));
        }
        variables.put(SITE_VARIABLE, site(zeppelinSite, tls));
        variables.put(PORT_VARIABLE, String.valueOf(port(tls, zeppelinEnvironment, zeppelinSite)));
        variables.put(SSL_VARIABLE, String.valueOf(https(tls, zeppelinEnvironment, zeppelinSite)));
        if (tls) {
            variables.put(TLS_VARIABLE, "true");
        }
        return variables;
    }
}
