package io.floci.aws.services.emr;

import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmrOozieTest {

    @Test
    void theServerListensOnThePortItsSiteNamesElseOoziesDefault() {
        assertEquals(EmrOozie.PORT, EmrOozie.port(Map.of()));
        assertEquals(11001, EmrOozie.port(Map.of(EmrOozie.PORT_PROPERTY, " 11001 ")));
        // One that names no port gives way to the default.
        assertEquals(EmrOozie.PORT, EmrOozie.port(Map.of(EmrOozie.PORT_PROPERTY, "oozie")));
        assertEquals(EmrOozie.PORT, EmrOozie.port(Map.of(EmrOozie.PORT_PROPERTY, "65536")));
    }

    @Test
    void aProxyUserMayActForAnyUserFromAnyHostAsOoziesProxyUserServiceNamesIt() {
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("oozie.service.ProxyUserService.proxyuser.hue.hosts", "*");
        expected.put("oozie.service.ProxyUserService.proxyuser.hue.groups", "*");
        assertEquals(expected, EmrOozie.proxyUser("hue"));
    }

    @Test
    void itRunsOnTheHadoopOfEveryReleaseWithOozieButEmr5s() {
        assertTrue(EmrOozie.takesHadoopOf("emr-7.5.0"));
        assertTrue(EmrOozie.takesHadoopOf("emr-6.14.0"));
        // Hadoop 2.10.1, older than Bigtop built its Oozie for.
        assertFalse(EmrOozie.takesHadoopOf("emr-5.36.2"));
        assertFalse(EmrOozie.takesHadoopOf("emr-1.0.0"));
        assertTrue(EmrOozie.takesHadoop("3.3.3"));
        assertTrue(EmrOozie.takesHadoop("3.4.0-amzn-1"));
        assertFalse(EmrOozie.takesHadoop("2.10.1"));
        assertFalse(EmrOozie.takesHadoop("hadoop"));
    }

    @Test
    void itsSiteIsFlocisThenTheClustersOozieSiteThenTheAddressItsLaunchersCallItBackAt() {
        Map<String, String> clusters = new LinkedHashMap<>();
        clusters.put("oozie.service.WorkflowAppService.system.libpath", "/user/hadoop/share/lib");
        clusters.put("oozie.http.port", "11001");
        clusters.put(EmrOozie.BASE_URL_PROPERTY, "http://ip-10-0-0-1.ec2.internal:11000/oozie");
        clusters.put("oozie.email.from.address", "a&b@example.com");

        String site = EmrOozie.site(clusters, "oozie-j-1-0");

        assertEquals("""
                <?xml version="1.0"?>
                <configuration>
                <property><name>oozie.service.HadoopAccessorService.hadoop.configurations</name>\
                <value>*=floci-hadoop-conf</value></property>
                <property><name>oozie.service.SparkConfigurationService.spark.configurations</name>\
                <value>*=floci-spark-conf</value></property>
                <property><name>oozie.service.WorkflowAppService.system.libpath</name>\
                <value>/user/hadoop/share/lib</value></property>
                <property><name>oozie.http.port</name><value>11001</value></property>
                <property><name>oozie.base.url</name><value>http://oozie-j-1-0:11001/oozie</value></property>
                <property><name>oozie.email.from.address</name><value>a&amp;b@example.com</value></property>
                </configuration>""", site);
    }

    @Test
    void theServersCommandGetsTheClustersSparkEnvItsOozieEnvWhereItHasAnyAndItsSite() {
        Map<String, String> sparkEnvironment = Map.of("PYSPARK_PYTHON", "/usr/bin/python3.11");

        Map<String, String> variables = EmrOozie.environment(sparkEnvironment, Map.of("OOZIE_HEAPSIZE", "2048"),
                Map.of(), "emr-7.5.0", "ip-10-0-0-1.ec2.internal");

        assertEquals("/usr/bin/python3.11", variables.get("PYSPARK_PYTHON"));
        assertEquals("export OOZIE_HEAPSIZE='2048'", variables.get(EmrOozie.ENV_VARIABLE));
        // Called back at the primary node's name, as the server runs there.
        assertEquals(EmrOozie.site(Map.of(), "ip-10-0-0-1.ec2.internal"), variables.get(EmrOozie.SITE_VARIABLE));
        assertTrue(variables.get(EmrOozie.SITE_VARIABLE).contains("http://ip-10-0-0-1.ec2.internal:11000/oozie"));
        assertFalse(EmrOozie.environment(sparkEnvironment, Map.of(), Map.of(), "emr-7.5.0", "ip-10-0-0-1.ec2.internal")
                .containsKey(EmrOozie.ENV_VARIABLE));
        assertEquals("/user/oozie/share/lib", variables.get(EmrOozie.LIBPATH_VARIABLE));
    }

    @Test
    void itsHadoopConfigurationTakesInTheImagesSiteFilesByTheirWholePathAsOozieReadsEachFromAStream() {
        // A step's copy names the image's core-site.xml relative to its folder, which Oozie would look for in its
        // working folder.
        String prefix = EmrServerlessSparkRunner.ORIGINAL_SITE_PREFIX;
        assertTrue(EmrOozie.SERVER_COMMAND.contains("""
                for site in "$conf/floci-hadoop-conf"/*.xml; do
                  if [ -f "$site" ]; then
                    sed -i "s#href=\\"%1$s#href=\\"file://$conf/floci-hadoop-conf/%1$s#g" "$site" || exit
                  fi
                done
                """.formatted(prefix)), EmrOozie.SERVER_COMMAND);
    }

    @Test
    void itsLaunchersFindHadoopInTheNodesLayoutThroughTheClassPathItsYarnSiteGives() {
        // Oozie gives a shell or Spark action's launcher Hadoop from yarn.application.classpath, whose default names
        // $HADOOP_COMMON_HOME/share/hadoop, which the release's image does not have.
        assertEquals("<property><name>yarn.application.classpath</name><value>$HADOOP_CONF_DIR,"
                + "/usr/lib/hadoop-mapreduce/*,/usr/lib/hadoop-mapreduce/lib/*,/usr/lib/hadoop/*,/usr/lib/hadoop/lib/*,"
                + "/usr/lib/hadoop-hdfs/*,/usr/lib/hadoop-hdfs/lib/*,/usr/lib/hadoop-yarn/*,/usr/lib/hadoop-yarn/lib/*,"
                + "/usr/lib/hadoop-lzo/lib/*</value></property>",
                EmrOozie.environment(Map.of(), Map.of(), Map.of(), "emr-7.5.0", "oozie-j-1-0")
                        .get(EmrOozie.YARN_SITE_VARIABLE));
        // After the opening tag Floci's setup writes on the first line, ahead of the container's own properties.
        assertTrue(EmrOozie.SERVER_COMMAND.contains("""
                done
                sed -i "1a $FLOCI_OOZIE_YARN_SITE" "$conf/floci-hadoop-conf/yarn-site.xml" || exit
                """), EmrOozie.SERVER_COMMAND);
    }

    @Test
    void sparksSharelibNamesTheReleasesYarnJarWithoutItsSuffixAsOoziesSparkActionFindsItByNumbersAlone() {
        // SparkMain's SPARK_YARN_JAR_PATTERN, which the release's spark-yarn_2.12-3.5.2-amzn-1.jar does not match.
        Pattern oozies = Pattern.compile("^spark-yarn((?:(-|_|(\\d+\\.))\\d+(?:\\.\\d+)*))*\\.jar$");
        Matcher suffixed = Pattern.compile(EmrOozie.SUFFIXED_YARN_JAR).matcher("spark-yarn_2.12-3.5.2-amzn-1.jar");

        assertFalse(oozies.matcher("spark-yarn_2.12-3.5.2-amzn-1.jar").find());
        assertTrue(suffixed.find());
        assertEquals("spark-yarn_2.12-3.5.2", suffixed.group(1));
        assertTrue(oozies.matcher(suffixed.group(1) + ".jar").find());
        // A name Oozie finds keeps it.
        assertFalse(Pattern.compile(EmrOozie.SUFFIXED_YARN_JAR).matcher("spark-yarn_2.12-3.5.2.jar").find());
        assertTrue(EmrOozie.SERVER_COMMAND.contains("""
                yarn_jar='%s'
                for jar in "$work/sharelib/spark"/spark-yarn*.jar; do
                  name=${jar##*/}
                  if [[ $name =~ $yarn_jar ]]; then
                    mv "$jar" "$work/sharelib/spark/${BASH_REMATCH[1]}.jar" || exit
                  fi
                done
                """.formatted(EmrOozie.SUFFIXED_YARN_JAR)), EmrOozie.SERVER_COMMAND);
    }

    @Test
    void itsSharelibGoesWhereTheClustersOozieSiteHasOozieReadItElseInTheServersUsersFolder() {
        Map<String, String> clusters = Map.of(EmrOozie.LIBPATH_PROPERTY, "/apps/oozie/share/lib");

        assertEquals("/apps/oozie/share/lib", EmrOozie.environment(Map.of(), Map.of(), clusters, "emr-7.5.0",
                "oozie-j-1-0").get(EmrOozie.LIBPATH_VARIABLE));
        assertTrue(EmrOozie.site(clusters, "oozie-j-1-0").contains("<value>/apps/oozie/share/lib</value>"));
        assertEquals("/user/oozie/share/lib", EmrOozie.sharelibPath(Map.of()));
        // The command puts it there, and stops where it is not given.
        assertTrue(EmrOozie.SERVER_COMMAND.contains(
                "lib=\"${" + EmrOozie.LIBPATH_VARIABLE + ":?}/lib_$(date -u +%Y%m%d%H%M%S)\"\n"),
                EmrOozie.SERVER_COMMAND);
    }

    @Test
    void eachActionsSharelibTakesOoziesJarsAndTheClustersByThePatternsTheShellExpands() {
        assertEquals(List.of("oozie", "git", "spark", "hive", "hive2", "hcatalog", "pig", "sqoop", "distcp",
                "mapreduce-streaming"), List.copyOf(EmrOozie.SHARELIB_SOURCES.keySet()));
        assertTrue(EmrOozie.SERVER_COMMAND.contains("\nsharelib oozie\nsharelib git\n"), EmrOozie.SERVER_COMMAND);
        assertTrue(EmrOozie.SERVER_COMMAND.contains(
                "\nsharelib spark '/usr/lib/spark/jars/*.jar' '/usr/lib/spark/python/lib/*.zip'\n"),
                EmrOozie.SERVER_COMMAND);
        assertTrue(EmrOozie.SERVER_COMMAND.contains(
                "\nsharelib distcp '/usr/lib/hadoop/hadoop-distcp-[0-9]*.jar'\n"), EmrOozie.SERVER_COMMAND);
        // Into HDFS as the server's user, its database made, then the server in the foreground.
        assertTrue(EmrOozie.SERVER_COMMAND.contains(
                "HADOOP_USER_NAME=oozie hadoop fs -put \"$work/sharelib/\"* \"$lib/\""), EmrOozie.SERVER_COMMAND);
        assertTrue(EmrOozie.SERVER_COMMAND.endsWith("""
                /usr/lib/oozie/bin/ooziedb.sh create -sqlfile "$work/oozie.sql" -run || exit
                exec /usr/lib/oozie/bin/oozied.sh run
                """), EmrOozie.SERVER_COMMAND);
        // A client-mode Spark action's driver gives its executors its own address, not the server's.
        assertTrue(EmrOozie.SERVER_COMMAND.contains("sed -i '/^spark\\.driver\\.host[[:space:]]/d'"),
                EmrOozie.SERVER_COMMAND);
    }
}
