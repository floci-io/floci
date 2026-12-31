package io.floci.aws.services.emr;

import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Apache Oozie's server on a {@code docker} cluster whose {@code Applications} name Oozie, with {@code
 * floci.services.emr.oozie.enabled} on: "Use the Apache Oozie Workflow Scheduler to manage and coordinate Hadoop jobs"
 * (Release Guide, "Apache Oozie"). No AWS image carries Oozie, so the cluster's image takes Apache Bigtop's build
 * ({@link OozieDistribution}) in {@link #HOME}. The server runs as a command on the cluster, as Livy's and Zeppelin's
 * do ({@link EmrLivy}, {@link EmrZeppelin}): in a container of the cluster's image on its network, with the cluster's
 * Hadoop and Spark settings and its instance profile's credentials, so the launchers of its workflows' actions are YARN
 * applications on the cluster. It listens on {@link #PORT}, or the port the cluster's {@code oozie-site} names
 * ({@link #port}), and over HTTPS with the cluster's in-transit encryption from emr-7.3.0 on {@link #HTTPS_PORT}
 * ({@link #TLS_SITE}), which Floci reaches and serves to clients outside the cluster ({@link EmrOozieRoutes}).
 */
final class EmrOozie {

    /** The application's name, as the Release Guide's list of applications spells it. */
    static final String APPLICATION = "Oozie";
    /** Where the cluster's image keeps Oozie, as Bigtop's packages and EMR's nodes do. */
    static final String HOME = "/usr/lib/oozie";
    /**
     * The first Hadoop Floci's Oozie runs on: Bigtop built it for Hadoop 3, which emr-6.x and emr-7.x releases run,
     * and not emr-5.36.2's Hadoop 2.
     */
    static final int FIRST_HADOOP_MAJOR = 3;
    /** The port Oozie's server listens on, unless the cluster names another: {@code oozie.http.port}'s default. */
    static final int PORT = 11000;
    /**
     * The property of {@code oozie-site.xml} that sets the port, which Oozie's server reads, no variable of its
     * launchers setting it.
     */
    static final String PORT_PROPERTY = "oozie.http.port";
    /**
     * The property of {@code oozie-site.xml} that turns HTTPS on, with which Oozie 5.2.1's server serves HTTPS on
     * {@link #HTTPS_PORT}, or the port {@link #HTTPS_PORT_PROPERTY} names, and keeps its HTTP port for its launchers'
     * callbacks, the paths under {@code /oozie/callback}, every other path there asking for HTTPS; "you can disable
     * SSL for Oozie by setting the oozie.https.enabled property to false in cluster configuration" (Management Guide,
     * "Understanding in-transit encryption").
     */
    static final String HTTPS_PROPERTY = "oozie.https.enabled";
    /**
     * The port the server serves HTTPS on, unless the cluster names another: EMR's table's, {@code oozie.https.port}'s
     * default, and the property that sets it.
     */
    static final int HTTPS_PORT = 11443;
    static final String HTTPS_PORT_PROPERTY = "oozie.https.port";
    /**
     * The properties of {@code oozie-site.xml} naming the key store Oozie serves HTTPS with and its password, which
     * Oozie 5.2.1 also takes as its key's, as the key of Floci's key store has the store's, by the key of the node's
     * {@code ssl-server.xml} whose value each takes, after {@code ssl.server.}.
     */
    static final Map<String, String> KEY_STORE_SETTINGS = keyStoreSettings();
    /**
     * Floci's properties of {@code oozie-site.xml} where the cluster's in-transit encryption has PEM certificates,
     * from emr-7.3.0, ahead of the cluster's, which replace any of them: HTTPS on, as the Management Guide's in-transit
     * table lists {@code oozie.https.port} 11443 from that release, with the key store the node's {@code
     * ssl-server.xml} names ({@link #KEY_STORE_SETTINGS}), each a placeholder ({@link
     * EmrTlsCertificates#sslServerPlaceholder}), which the server's command fills ({@link #TLS_VARIABLE}).
     */
    static final Map<String, String> TLS_SITE = EmrTlsCertificates.httpsSettings(HTTPS_PROPERTY, KEY_STORE_SETTINGS);
    /**
     * The property of {@code oozie-site.xml} giving the server's address, which the launchers of its workflows'
     * actions call back at once each has ended: Oozie's default, {@code
     * http://${oozie.http.hostname}:${oozie.http.port}/oozie}, names 0.0.0.0, where a node reaches only itself, and the
     * server would learn an action has ended only as it checks the action, ten minutes later. It names the server's
     * HTTP port, which it keeps for them with HTTPS on, as EMR's are "over HTTP, even with In-Transit Encryption
     * enabled" (Release Guide, Oozie's 7.x release notes).
     */
    static final String BASE_URL_PROPERTY = "oozie.base.url";
    /** What Floci asks the server for to know it answers: its system mode. */
    static final String PROBE_PATH = "/oozie/v1/admin/status";
    /** The label of the host of a cluster's own that reaches its Oozie server through Floci. */
    static final String HOST_LABEL = "emr-oozie";
    /**
     * Why the host of a cluster's own does not reach its Oozie server with IAM enforcement on; no source gives it, as
     * no AWS API serves Oozie: the cluster's id.
     */
    static final String SERVER_REFUSED = "Oozie's server on EMR cluster %s takes no credentials, and on AWS only"
            + " those who reach the primary node's network reach it, so Floci does not serve it with IAM enforcement"
            + " on, where any caller reaching Floci would run workflows on the cluster.";
    /** The user the server runs as, as on EMR, whose sharelib is under {@code /user/oozie/share/lib} by default. */
    static final String USER = "oozie";
    /** The property of {@code oozie-site} naming the folder in HDFS whose newest {@code lib_<time>} is the sharelib. */
    static final String LIBPATH_PROPERTY = "oozie.service.WorkflowAppService.system.libpath";
    /**
     * The properties the cluster's nodes' {@code core-site.xml} gets, which let the server act for the users whose
     * workflows it runs, as Oozie does for each action: "hadoop.proxyuser.oozie.hosts" and "groups".
     */
    static final Map<String, String> PROXY_USER = ClusterStorage.Yarn.proxyUser(USER);
    // What a property of the server's ProxyUserService names after it, a user, then .hosts or .groups.
    private static final String PROXY_USER_PREFIX = "oozie.service.ProxyUserService.proxyuser.";
    /** The {@code export} lines of the cluster's {@code oozie-env}, which follow Floci's in {@code oozie-env.sh}. */
    static final String ENV_VARIABLE = "FLOCI_OOZIE_ENV";
    /** The whole {@code oozie-site.xml} ({@link #site}). */
    static final String SITE_VARIABLE = "FLOCI_OOZIE_SITE";
    /** The folder the server's sharelib goes in ({@link #sharelibPath}). */
    static final String LIBPATH_VARIABLE = "FLOCI_OOZIE_LIBPATH";
    /**
     * The property of the server's {@code yarn-site.xml} giving the class path of the YARN containers its launchers
     * run in, with which they find Hadoop in the nodes' layout: Oozie gives a launcher Hadoop from it, and MapReduce's
     * jars only to those of the actions its {@code oozie.action.mapreduce.needed.for.*} name, not a shell or Spark
     * action's, and its default names folders the nodes do not have, where a launcher would end before calling the
     * server back.
     */
    static final String CLASSPATH_PROPERTY = "yarn.application.classpath";
    /** The server's {@code yarn-site.xml} property {@link #CLASSPATH_PROPERTY}. */
    static final String YARN_SITE_VARIABLE = "FLOCI_OOZIE_YARN_SITE";
    /** Set where the server's site holds {@link #TLS_SITE}, whose placeholders its command fills. */
    static final String TLS_VARIABLE = "FLOCI_OOZIE_HTTPS";
    /**
     * The name of a jar of Spark's YARN support with a suffix after its version, as the release's has
     * ({@code spark-yarn_2.12-3.5.2-amzn-1.jar}), as a Bash pattern whose first group is the name without it: Oozie's
     * Spark action gives Spark as {@code spark.yarn.jars} the jar of its sharelib whose name
     * {@code ^spark-yarn((?:(-|_|(\d+\.))\d+(?:\.\d+)*))*\.jar$} matches, numbers alone after
     * {@code spark-yarn}, and "null" where none does, which Spark's YARN client does not find.
     */
    static final String SUFFIXED_YARN_JAR = "^(spark-yarn[-_.0-9]*[0-9])-[^0-9].*[.]jar$";
    /** The folder of the cluster's image holding Floci's command for the server, and its name. */
    static final String COMMAND_FOLDER = HOME + "/bin";
    static final String COMMAND_NAME = "floci-oozie-server";
    /** Where the server keeps what it writes, as the image's {@link #HOME} is not its own to write in. */
    static final String WORK = "/tmp/floci-oozie";
    /** The server's configuration, which the image's {@code /etc/oozie/conf} leads to. */
    static final String CONF = WORK + "/conf";
    /**
     * The folders of {@link #CONF} holding copies of the server container's Hadoop and Spark configurations, by names
     * Bigtop's templates do not give a folder.
     */
    static final String HADOOP_CONF = "floci-hadoop-conf";
    static final String SPARK_CONF = "floci-spark-conf";
    /** The jars of Oozie's own of each action's sharelib, in the image ({@link OozieDistribution#write}). */
    static final String SHARELIB = HOME + "/floci-sharelib";
    /** The Java the server runs on: Java 8, as Bigtop built it, whose Jetty does not start on the images' Java 17. */
    static final String JAVA_HOME = "/usr/lib/jvm/java-1.8.0";
    /**
     * The cluster's jars each action's sharelib takes, beside Oozie's own, as EMR's sharelib holds EMR's builds: those
     * of its Spark, Hive, Pig and Sqoop, PySpark's archives for a PySpark action, and Hadoop's DistCp and streaming,
     * by their versioned names, as the image has each under its unversioned name too. Each action's folder holds its
     * own copies, as Oozie's sharelib does, so jars a user adds to one do not reach another's.
     */
    static final Map<String, List<String>> SHARELIB_SOURCES = sharelibSources();
    /**
     * Floci's properties of {@code oozie-site.xml}, ahead of the cluster's, which replace any of them: the Hadoop and
     * Spark configurations, copies of the server container's own in its configuration folder, where Oozie looks for a
     * relative one; and the sharelib's folder, the server's user's, which the command fills ({@link #sharelibPath}).
     */
    static final Map<String, String> SITE = flociSite();
    /**
     * Floci's command for the server, which runs after Floci's Spark and Hadoop configurations of the container's own
     * are set up, as a step's command does. It gives Oozie a configuration folder of its own, {@link #CONF}: Bigtop's
     * templates, the container's Hadoop and Spark configurations, the Hadoop one's site files taking in the image's by
     * their whole path, as Oozie reads each from a stream, where a name relative to the folder finds nothing, and its
     * {@code yarn-site.xml}, which Floci's setup opens on its first line, taking {@link #YARN_SITE_VARIABLE}'s property
     * after that line, ahead of the container's own, which replace it, and the Spark one without the driver's host, the
     * container's name, which a Spark action's driver in client mode, in its launcher's YARN container, would give its
     * executors, {@code oozie-site.xml} as {@link #SITE_VARIABLE} holds it, where {@link #TLS_VARIABLE} is set its
     * placeholders filled with the values of the node's {@code ssl-server.xml} ({@link
     * EmrTlsCertificates#sslServerFiller}), and {@code oozie-env.sh} with Java 8, Oozie's folders in {@link #WORK} and
     * the server's user, then the cluster's {@code oozie-env}. Each action's sharelib, Oozie's jars and the cluster's
     * ({@link #SHARELIB_SOURCES}), Spark's naming its YARN jar without a suffix after its version ({@link
     * #SUFFIXED_YARN_JAR}), goes into HDFS as {@code oozie-setup.sh sharelib create} puts it, in a {@code lib_<time>}
     * folder of {@link #LIBPATH_VARIABLE}'s, the newest of which Oozie reads. Oozie's database, Derby as Oozie's
     * default, is made, and {@code oozied.sh run} runs the server in the foreground, so the command runs as long as it
     * does.
     */
    static final String SERVER_COMMAND = """
            #!/bin/bash
            conf=%2$s
            work=%3$s
            mkdir -p "$conf" "$work/data" "$work/logs" "$work/run" "$work/sharelib" || exit
            cp -r /etc/oozie/conf.dist/. "$conf/" || exit
            cp -rL "${HADOOP_CONF_DIR:-/etc/hadoop/conf}" "$conf/%10$s" || exit
            for site in "$conf/%10$s"/*.xml; do
              if [ -f "$site" ]; then
                sed -i "s#href=\\"%13$s#href=\\"file://$conf/%10$s/%13$s#g" "$site" || exit
              fi
            done
            sed -i "1a $%14$s" "$conf/%10$s/yarn-site.xml" || exit
            cp -rL "${SPARK_CONF_DIR:-/usr/lib/spark/conf}" "$conf/%11$s" || exit
            spark_defaults="$conf/%11$s/spark-defaults.conf"
            if [ -f "$spark_defaults" ]; then
              sed -i '/^spark\\.driver\\.host[[:space:]]/d' "$spark_defaults" || exit
            fi
            oozie_site=$%4$s
            %16$s
            printf '%%s\\n' "$oozie_site" > "$conf/oozie-site.xml" || exit
            {
              echo 'export JAVA_HOME=%6$s'
              echo "export OOZIE_CONFIG=$conf"
              echo "export OOZIE_DATA=$work/data"
              echo "export OOZIE_LOG=$work/logs"
              echo "export JETTY_PID_FILE=$work/run/oozie.pid"
              echo 'export HADOOP_USER_NAME=%7$s'
              [ -z "${%5$s:-}" ] || printf '%%s\\n' "$%5$s"
            } > "$conf/oozie-env.sh" || exit
            sharelib() {
              action=$1
              shift
              mkdir -p "$work/sharelib/$action" || exit
              for jar in %9$s/"$action"/* $@; do
                if [ -f "$jar" ]; then ln -sf "$jar" "$work/sharelib/$action/" || exit; fi
              done
            }
            %8$s
            yarn_jar='%15$s'
            for jar in "$work/sharelib/spark"/spark-yarn*.jar; do
              name=${jar##*/}
              if [[ $name =~ $yarn_jar ]]; then
                mv "$jar" "$work/sharelib/spark/${BASH_REMATCH[1]}.jar" || exit
              fi
            done
            lib="${%12$s:?}/lib_$(date -u +%%Y%%m%%d%%H%%M%%S)"
            HADOOP_USER_NAME=%7$s hadoop fs -mkdir -p "$lib" || exit
            HADOOP_USER_NAME=%7$s hadoop fs -put "$work/sharelib/"* "$lib/" || exit
            %1$s/bin/ooziedb.sh create -sqlfile "$work/oozie.sql" -run || exit
            exec %1$s/bin/oozied.sh run
            """.formatted(HOME, CONF, WORK, SITE_VARIABLE, ENV_VARIABLE, JAVA_HOME, USER, sharelibLines(),
            SHARELIB, HADOOP_CONF, SPARK_CONF, LIBPATH_VARIABLE, EmrServerlessSparkRunner.ORIGINAL_SITE_PREFIX,
            YARN_SITE_VARIABLE, SUFFIXED_YARN_JAR,
            EmrTlsCertificates.sslServerFiller("oozie_site", TLS_VARIABLE, KEY_STORE_SETTINGS.values()));

    private EmrOozie() {
    }

    // SITE, in the order oozie-site.xml lists it.
    private static Map<String, String> flociSite() {
        Map<String, String> site = new LinkedHashMap<>();
        site.put("oozie.service.HadoopAccessorService.hadoop.configurations", "*=" + HADOOP_CONF);
        site.put("oozie.service.SparkConfigurationService.spark.configurations", "*=" + SPARK_CONF);
        site.put(LIBPATH_PROPERTY, "/user/" + USER + "/share/lib");
        return Collections.unmodifiableMap(site);
    }

    // KEY_STORE_SETTINGS, in the order oozie-site.xml lists them.
    private static Map<String, String> keyStoreSettings() {
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put("oozie.https.keystore.file", "keystore.location");
        settings.put("oozie.https.keystore.pass", "keystore.password");
        return Collections.unmodifiableMap(settings);
    }

    private static Map<String, List<String>> sharelibSources() {
        Map<String, List<String>> sources = new LinkedHashMap<>();
        sources.put("oozie", List.of());
        sources.put("git", List.of());
        sources.put("spark", List.of("/usr/lib/spark/jars/*.jar", "/usr/lib/spark/python/lib/*.zip"));
        sources.put("hive", List.of("/usr/lib/hive/lib/*.jar"));
        sources.put("hive2", List.of("/usr/lib/hive/lib/*.jar"));
        sources.put("hcatalog", List.of("/usr/lib/hive/lib/*.jar"));
        sources.put("pig", List.of(PigDistribution.HOME + "/*.jar", PigDistribution.HOME + "/lib/*.jar"));
        sources.put("sqoop", List.of(SqoopDistribution.HOME + "/*.jar", SqoopDistribution.HOME + "/lib/*.jar"));
        sources.put("distcp", List.of("/usr/lib/hadoop/hadoop-distcp-[0-9]*.jar"));
        sources.put("mapreduce-streaming", List.of("/usr/lib/hadoop/hadoop-streaming-[0-9]*.jar"));
        return Collections.unmodifiableMap(sources);
    }

    // The command's lines making each action's sharelib, its jars' patterns left for the shell to expand.
    private static String sharelibLines() {
        return SHARELIB_SOURCES.entrySet().stream()
                .map(action -> ("sharelib " + action.getKey() + " " + action.getValue().stream()
                        .map(source -> "'" + source + "'").collect(Collectors.joining(" "))).strip())
                .collect(Collectors.joining("\n"));
    }

    /** Whether Floci's Oozie runs on the Hadoop the release's catalog entry names; none it does not list. */
    static boolean takesHadoopOf(String releaseLabel) {
        return EmrReleaseCatalog.applicationVersion(releaseLabel, "Hadoop").filter(EmrOozie::takesHadoop)
                .isPresent();
    }

    /** Whether Floci's Oozie runs on a Hadoop of that version, by its major number. */
    static boolean takesHadoop(String version) {
        String major = version.split("[.-]")[0];
        return major.matches("\\d+") && Integer.parseInt(major) >= FIRST_HADOOP_MAJOR;
    }

    /**
     * The port Oozie's server listens on with the cluster's {@code oozie-site}: its {@link #PORT_PROPERTY}, else
     * {@link #PORT}; a value that names no port gives way to the default.
     */
    static int port(Map<String, String> oozieSite) {
        return EmrSparkSteps.port(oozieSite.get(PORT_PROPERTY), PORT);
    }

    /**
     * Whether Oozie's server serves HTTPS with the cluster's {@code oozie-site}, Floci's site holding {@link #TLS_SITE}
     * where {@code tls}: its {@link #HTTPS_PROPERTY}, else Floci's, read as Hadoop's configuration reads a boolean,
     * case and surrounding blanks aside.
     */
    static boolean https(boolean tls, Map<String, String> oozieSite) {
        return Boolean.parseBoolean(oozieSite.getOrDefault(HTTPS_PROPERTY, String.valueOf(tls)).strip());
    }

    /**
     * The port clients reach the server's web services API at with the cluster's {@code oozie-site}, Floci's site
     * holding {@link #TLS_SITE} where {@code tls}: over HTTPS ({@link #https}), its {@link #HTTPS_PORT_PROPERTY}, else
     * {@link #HTTPS_PORT}, a value that names no port giving way to the default; else its HTTP port ({@link #port}).
     */
    static int clientPort(boolean tls, Map<String, String> oozieSite) {
        return https(tls, oozieSite) ? EmrSparkSteps.port(oozieSite.get(HTTPS_PORT_PROPERTY), HTTPS_PORT)
                : port(oozieSite);
    }

    /**
     * The folder in HDFS the server's sharelib goes in, the one Oozie reads it from: the cluster's {@code oozie-site}'s
     * {@link #LIBPATH_PROPERTY}, else Floci's, as Oozie's {@code oozie-setup.sh sharelib create} puts it where that
     * property names.
     */
    static String sharelibPath(Map<String, String> oozieSite) {
        return oozieSite.getOrDefault(LIBPATH_PROPERTY, SITE.get(LIBPATH_PROPERTY));
    }

    /**
     * The properties of the server's {@code oozie-site.xml} that let a client running as {@code user} act for any user,
     * from any host, as Hue's Oozie editor does for the user signed in to it: Oozie's {@code ProxyUserService}'s {@code
     * oozie.service.ProxyUserService.proxyuser.<user>.hosts} and {@code .groups}.
     */
    static Map<String, String> proxyUser(String user) {
        return ClusterStorage.Yarn.proxyUser(PROXY_USER_PREFIX, user);
    }

    /**
     * The server's {@code oozie-site.xml}: {@link #SITE}, {@link #TLS_SITE} where {@code tls}, then the cluster's
     * {@code oozie-site}, then the address the launchers call it back at ({@link #BASE_URL_PROPERTY}), at {@code
     * host}, the name of the cluster's primary node, which the server runs on, which the cluster's does not change.
     */
    static String site(Map<String, String> oozieSite, String host, boolean tls) {
        Map<String, String> properties = new LinkedHashMap<>(SITE);
        if (tls) {
            properties.putAll(TLS_SITE);
        }
        properties.putAll(oozieSite);
        properties.put(BASE_URL_PROPERTY, "http://" + host + ":" + port(oozieSite) + "/oozie");
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\"?>\n<configuration>\n");
        properties.forEach((name, value) ->
                xml.append(EmrServerlessSparkRunner.siteProperty(name, value)).append('\n'));
        return xml.append("</configuration>").toString();
    }

    /**
     * The variables the server's command runs with ({@link #SERVER_COMMAND}): those the cluster's {@code spark-env}
     * exports, as a step's container gets them, for its Spark actions; the cluster's {@code oozie-env} where it
     * exports any; the server's {@code oozie-site.xml}, with {@code host}, the name of the cluster's primary node,
     * which the server runs on, and {@link #TLS_SITE} where {@code tls}, and {@link #TLS_VARIABLE} then; the folder its
     * sharelib goes in; and the class path of its launchers' containers on a cluster of {@code releaseLabel}.
     */
    static Map<String, String> environment(Map<String, String> sparkEnvironment, Map<String, String> oozieEnvironment,
                                           Map<String, String> oozieSite, String releaseLabel, String host,
                                           boolean tls) {
        Map<String, String> variables = new LinkedHashMap<>(sparkEnvironment);
        if (!oozieEnvironment.isEmpty()) {
            variables.put(ENV_VARIABLE, EmrServerlessSparkRunner.exportLines(oozieEnvironment));
        }
        variables.put(SITE_VARIABLE, site(oozieSite, host, tls));
        variables.put(LIBPATH_VARIABLE, sharelibPath(oozieSite));
        variables.put(YARN_SITE_VARIABLE, EmrServerlessSparkRunner.siteProperty(CLASSPATH_PROPERTY,
                EmrServerlessSparkRunner.yarnApplicationClassPath(releaseLabel)));
        if (tls) {
            variables.put(TLS_VARIABLE, "true");
        }
        return variables;
    }
}
