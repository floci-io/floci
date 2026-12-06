package io.floci.aws.services.emr;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;

/**
 * Apache Phoenix on the HBase of a {@code docker} cluster whose {@code Applications} name Phoenix, with {@code
 * floci.services.emr.phoenix.enabled} and {@code floci.services.emr.hbase.enabled} on: EMR installs {@code
 * phoenix-library} and {@code phoenix-query-server} with HBase's own components, so a cluster that names Phoenix runs
 * HBase ({@link EmrSparkSteps#installsHbase}). No AWS image carries Phoenix, so the cluster's image takes Apache's
 * builds of Phoenix and its Query Server ({@link PhoenixDistribution}), both in {@link #HOME}, as EMR's step runs
 * "/usr/lib/phoenix/bin/sqlline-thin.py http://localhost:8765". HBase's daemons run with Phoenix's server jar on their
 * class path ({@link #SERVER_CLASSPATH}) and the WAL codec its mutable secondary indexes need ({@link #WAL_CODEC}),
 * and the primary node runs the Query Server ({@link #QUERY_SERVER_COMMAND}) on {@link #QUERY_SERVER_PORT}, with the
 * cluster's {@code hbase-site.xml}, its {@code phoenix-hbase-site} properties after it, and its {@code phoenix-log4j2}
 * properties after Phoenix's {@code log4j2.properties}.
 */
final class EmrPhoenix {

    /** The application's name, as the Release Guide's list of applications spells it. */
    static final String APPLICATION = "Phoenix";
    /** Where the cluster's image keeps Phoenix and its Query Server. */
    static final String HOME = "/usr/lib/phoenix";
    /**
     * The port of the Query Server on the primary node, which the "thin" client reaches "at a default port 8765"
     * (Release Guide, "Phoenix clients"), unless the cluster names another {@link #PORT_PROPERTY}.
     */
    static final int QUERY_SERVER_PORT = 8765;
    /** The Query Server's setting of its port, which it reads from its {@code hbase-site.xml}. */
    static final String PORT_PROPERTY = "phoenix.queryserver.http.port";
    /** The label of the host of a cluster's own that reaches its Query Server through Floci. */
    static final String HOST_LABEL = "emr-phoenix";
    /**
     * Why the host of a cluster's own does not reach its Query Server with IAM enforcement on; no source gives it, as
     * no AWS API serves the Query Server: the cluster's id.
     */
    static final String SERVER_REFUSED = "Phoenix's Query Server on EMR cluster %s takes no credentials, and on AWS"
            + " only those who reach the primary node's network reach it, so Floci does not serve it with IAM"
            + " enforcement on, where any caller reaching Floci would read and change the cluster's tables.";
    /**
     * The WAL codec HBase's region servers need for Phoenix's mutable secondary indexes, which Phoenix's own {@code
     * hbase-site.xml} sets: without it, Phoenix refuses one ("ERROR 1029 (42Y88): Mutable secondary indexes must have
     * the hbase.regionserver.wal.codec property set to org.apache.hadoop.hbase.regionserver.wal.IndexedWALEditCodec",
     * measured on Phoenix 5.3.0), as the Release Guide's step creates one.
     */
    static final Map<String, String> WAL_CODEC = Map.of("hbase.regionserver.wal.codec",
            "org.apache.hadoop.hbase.regionserver.wal.IndexedWALEditCodec");
    /**
     * The setting that keeps the Query Server's {@code /jmx} endpoint off, which Floci's Query Server has: Hadoop's JMX
     * servlet does not load into the Query Server's shaded servlet API, and the Query Server stops ("Servlet class
     * org.apache.hadoop.jmx.JMXJsonServlet is not a javax.servlet.Servlet", measured on the Query Server 6.0.0).
     */
    static final String JMX_OFF_PROPERTY = "phoenix.queryserver.jmxjsonendpoint.disabled";
    /** Set on the primary node of a cluster with Phoenix, which runs the Query Server. */
    static final String QUERY_SERVER_VARIABLE = "FLOCI_PHOENIX_QUERY_SERVER";
    /** The lines of the Query Server's {@code hbase-site.xml} ({@link #queryServerSite}). */
    static final String SITE_VARIABLE = "FLOCI_PHOENIX_SITE";
    /** The lines that follow those of Phoenix's {@code log4j2.properties}: the cluster's {@code phoenix-log4j2}. */
    static final String LOG4J2_VARIABLE = "FLOCI_PHOENIX_LOG4J2";
    /** The port the Query Server takes clients on, which its readiness is read at. */
    static final String PORT_VARIABLE = "FLOCI_PHOENIX_PORT";
    /**
     * The primary node's name, for a step's {@code sqlline-thin.py} ({@link #THIN_CLIENT_HOST}); set for a step on a
     * cluster with Phoenix.
     */
    static final String HOST_VARIABLE = "FLOCI_PHOENIX_HOST";
    /** The folder of the cluster's image holding Floci's Query Server command, and its name. */
    static final String COMMAND_FOLDER = HOME + "/bin";
    static final String COMMAND_NAME = "floci-queryserver";
    /**
     * The lines Floci's {@code hbase} gets on a cluster with Phoenix, before it runs HBase's launcher: Phoenix's server
     * jar on HBase's class path, as Phoenix asks for it "to the classpath of all HBase region servers and masters";
     * its file, not the link to it Phoenix's build has beside it.
     */
    static final String SERVER_CLASSPATH = "for jar in " + HOME + "/phoenix-server-hbase-*.jar; do"
            + " [ -f \"$jar\" ] && [ ! -L \"$jar\" ] && HBASE_CLASSPATH=\"${HBASE_CLASSPATH:-}:$jar\"; done\n"
            + "export HBASE_CLASSPATH\n";
    // The Java options Phoenix's own scripts give Java 17, which Phoenix's client needs to reach its own netty and
    // the JDK's internals.
    private static final String JAVA_17_OPTIONS = "-Dorg.apache.hbase.thirdparty.io.netty.tryReflectionSetAccessible"
            + "=true --add-modules jdk.unsupported --add-opens java.base/java.nio=ALL-UNNAMED"
            + " --add-opens java.base/sun.nio.ch=ALL-UNNAMED --add-opens java.base/java.lang=ALL-UNNAMED"
            + " --add-opens java.base/jdk.internal.ref=ALL-UNNAMED --add-opens java.base/java.lang.reflect=ALL-UNNAMED"
            + " --add-exports java.base/jdk.internal.misc=ALL-UNNAMED";
    /**
     * Floci's Query Server: the Query Server's main class on the image's Java 17, as HBase runs, with a configuration
     * folder of its own holding its {@code hbase-site.xml} ({@link #SITE_VARIABLE}) and Phoenix's log properties, the
     * cluster's after them, its warnings on its standard error. Its class path is its own jar first, as Phoenix's
     * client bundles a newer Jetty's HTTP classes the Query Server's Jetty cannot run with ("NoSuchMethodError:
     * 'org.eclipse.jetty.util.Trie org.eclipse.jetty.util.Trie.empty(boolean)'"), then Phoenix's embedded client,
     * Phoenix's Log4j 2 with its bridges, as that client brings no logging of its own, and Commons Collections 3 from
     * the image's Hadoop, which the Query Server's own copy of Phoenix's {@code InstanceResolver} needs (each measured
     * on the Query Server 6.0.0 with Phoenix 5.3.0). Phoenix's {@code queryserver.py} puts that client first, so the
     * Query Server it starts answers no request.
     */
    static final String QUERY_SERVER_COMMAND = """
            #!/bin/bash
            conf=$(mktemp -d /tmp/floci-phoenix-conf.XXXXXX) || exit
            printf '%%s\\n' '<configuration>' "$%2$s" '</configuration>' > "$conf/hbase-site.xml" || exit
            cp %1$s/bin/log4j2.properties "$conf/" || exit
            [ -z "$%3$s" ] || printf '\\n%%s\\n' "$%3$s" >> "$conf/log4j2.properties" || exit
            java=java options=
            if [ -d /usr/lib/jvm/jre-17 ]; then java=/usr/lib/jvm/jre-17/bin/java options="%4$s"; fi
            classpath=$conf
            for jar in %1$s/phoenix-queryserver-[0-9]*.jar %1$s/phoenix-client-embedded-hbase-*.jar \\
                %1$s/lib/log4j-*.jar %1$s/lib/jcl-over-slf4j-*.jar %1$s/lib/jul-to-slf4j-*.jar \\
                /usr/lib/hadoop/lib/commons-collections-3*.jar; do
              [ -f "$jar" ] && [ ! -L "$jar" ] && classpath="$classpath:$jar"
            done
            exec "$java" $options -cp "$classpath" -Dlog4j2.configurationFile="file:$conf/log4j2.properties" \\
                org.apache.phoenix.queryserver.server.QueryServer
            """.formatted(HOME, SITE_VARIABLE, LOG4J2_VARIABLE, JAVA_17_OPTIONS);
    /**
     * What a step's {@code sqlline-thin.py} runs once it has read its URL: where {@link #HOST_VARIABLE} is set, a URL
     * that names the loopback, the Release Guide's "http://localhost:8765" or the client's own default, names the
     * primary node in its place, as an EMR step runs on the primary node, and Floci's in a container of its own.
     */
    static final String THIN_CLIENT_HOST = """
            if os.getenv('%1$s'):
                import re
                url = re.sub(r'(?i)^(https?://)?(localhost|127\\.0\\.0\\.1)(?=[:/]|$)',
                             lambda m: (m.group(1) or '') + os.getenv('%1$s'), url)
            """.formatted(HOST_VARIABLE);
    /**
     * The edit that runs {@link #THIN_CLIENT_HOST} in the Query Server's {@code bin/sqlline-thin.py}, after the line
     * that reads its URL.
     */
    static final ApacheDistribution.Edit THIN_CLIENT_EDIT = new ApacheDistribution.Edit(
            "(?m)^url = tryDecode\\(args\\.url\\)$", "$0\n" + Matcher.quoteReplacement(THIN_CLIENT_HOST.strip()));
    /**
     * The edit that lets the Query Server's {@code bin/phoenix_queryserver_utils.py}, which its {@code sqlline-thin.py}
     * imports, compile on Python 3, the {@code python} of an emr-7.x image: its {@code print} statements become calls
     * ("SyntaxError: Missing parentheses in call to 'print'", measured on emr-7.5.0's Python 3.9), which Python 2, an
     * emr-6.x image's, runs too.
     */
    static final ApacheDistribution.Edit PYTHON_3_EDIT = new ApacheDistribution.Edit("(?m)^([ \\t]+)print (.+)$",
            "$1print($2)");

    private EmrPhoenix() {
    }

    /**
     * The Query Server's {@code hbase-site.xml}: the cluster's {@code site}, as HBase's clients read it, then its
     * {@code phoenix-hbase-site}, which "Change values in Phoenix's hbase-site.xml file", each in its place, the
     * Query Server's {@code /jmx} endpoint off ({@link #JMX_OFF_PROPERTY}), as it would not start with it on, and its
     * port the one Floci publishes, checks and routes to ({@link #queryServerPort}), a value that names no port giving
     * way to {@link #QUERY_SERVER_PORT}.
     */
    static Map<String, String> queryServerSite(Map<String, String> site, Map<String, String> phoenixSite) {
        Map<String, String> server = new LinkedHashMap<>(site);
        server.putAll(phoenixSite);
        server.put(JMX_OFF_PROPERTY, "true");
        if (server.containsKey(PORT_PROPERTY)) {
            server.put(PORT_PROPERTY, String.valueOf(queryServerPort(server)));
        }
        return server;
    }

    /** The port the Query Server takes clients on with this {@code hbase-site.xml}, {@link #QUERY_SERVER_PORT} else. */
    static int queryServerPort(Map<String, String> site) {
        String value = site.get(PORT_PROPERTY);
        try {
            int port = value == null ? QUERY_SERVER_PORT : Integer.parseInt(value.trim());
            return port > 0 && port < 65536 ? port : QUERY_SERVER_PORT;
        } catch (NumberFormatException e) {
            return QUERY_SERVER_PORT;
        }
    }

    /** Whether the Query Server on the node takes connections, at its port. */
    static String queryServerReady() {
        return "(exec 3<>/dev/tcp/127.0.0.1/$" + PORT_VARIABLE + ") 2>/dev/null";
    }
}
