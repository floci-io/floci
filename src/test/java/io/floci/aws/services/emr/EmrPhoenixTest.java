package io.floci.aws.services.emr;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmrPhoenixTest {

    // The lines of the Query Server 6.0.0's bin/phoenix_queryserver_utils.py its edit is for, as it has them.
    private static final String UTILS = String.join("\n",
            "def common_sqlline_args(parser):",
            "    parser.add_argument('-v', '--verbose', help='Verbosity on sqlline.', default='true')",
            "",
            "if __name__ == \"__main__\":",
            "    setPath()",
            "    print \"phoenix_class_path:\", phoenix_class_path",
            "    print \"sqlline_with_deps_jar\", sqlline_with_deps_jar",
            "");
    // The lines of its bin/sqlline-thin.py around the one that reads its URL.
    private static final String THIN_CLIENT = String.join("\n",
            "phoenix_queryserver_utils.setPath()",
            "",
            "url = tryDecode(args.url)",
            "sqlfile = tryDecode(args.sqlfile)",
            "");

    @Test
    void theQueryServersSiteIsTheClustersThenItsPhoenixHbaseSiteWithItsJmxEndpointOff() {
        Map<String, String> site = EmrPhoenix.queryServerSite(
                Map.of("hbase.zookeeper.quorum", "primary", "phoenix.schema.isNamespaceMappingEnabled", "false"),
                Map.of("phoenix.schema.isNamespaceMappingEnabled", "true", EmrPhoenix.JMX_OFF_PROPERTY, "false",
                        EmrPhoenix.PORT_PROPERTY, "8766"));

        assertEquals("primary", site.get("hbase.zookeeper.quorum"));
        // Its phoenix-hbase-site wins over its hbase-site, but the endpoint the Query Server cannot start with stays
        // off.
        assertEquals("true", site.get("phoenix.schema.isNamespaceMappingEnabled"));
        assertEquals("true", site.get(EmrPhoenix.JMX_OFF_PROPERTY));
        assertEquals(8766, EmrPhoenix.queryServerPort(site));
    }

    @Test
    void theQueryServerTakesClientsOn8765UnlessItsSiteNamesAPortOfItsOwn() {
        assertEquals(8765, EmrPhoenix.queryServerPort(Map.of()));
        assertEquals(8770, EmrPhoenix.queryServerPort(Map.of(EmrPhoenix.PORT_PROPERTY, " 8770 ")));
        for (String port : List.of("http", "0", "65536", "-1")) {
            assertEquals(8765, EmrPhoenix.queryServerPort(Map.of(EmrPhoenix.PORT_PROPERTY, port)), port);
        }
    }

    @Test
    void theQueryServerListensAtThePortFlociPublishesAValueThatNamesNoPortGivingWayTo8765() {
        // The port the node publishes, its readiness checks and the host routes to, so a value Floci cannot route
        // to, 0 say, which would have the Query Server take any free port, is not the one it listens at.
        for (String port : List.of("http", "0", "65536", "-1")) {
            assertEquals("8765", EmrPhoenix.queryServerSite(Map.of(), Map.of(EmrPhoenix.PORT_PROPERTY, port))
                    .get(EmrPhoenix.PORT_PROPERTY), port);
        }
        assertEquals("8770", EmrPhoenix.queryServerSite(Map.of(EmrPhoenix.PORT_PROPERTY, " 8770 "), Map.of())
                .get(EmrPhoenix.PORT_PROPERTY));
        // Its own default where the cluster names none.
        assertFalse(EmrPhoenix.queryServerSite(Map.of(), Map.of()).containsKey(EmrPhoenix.PORT_PROPERTY));
    }

    @Test
    void theQueryServersUtilitiesPrintStatementsBecomeCallsThatPython3Compiles() {
        String edited = EmrPhoenix.PYTHON_3_EDIT.apply(UTILS);

        assertTrue(edited.contains("\n    print(\"phoenix_class_path:\", phoenix_class_path)\n"), edited);
        assertTrue(edited.contains("\n    print(\"sqlline_with_deps_jar\", sqlline_with_deps_jar)\n"), edited);
        // The rest stays as it is.
        assertTrue(edited.startsWith(UTILS.substring(0, UTILS.indexOf("    print"))), edited);
        assertEquals(edited, EmrPhoenix.PYTHON_3_EDIT.apply(edited));
    }

    @Test
    void aStepsThinClientNamesThePrimaryNodeForTheLoopbackOnceItHasReadItsUrl() {
        String edited = EmrPhoenix.THIN_CLIENT_EDIT.apply(THIN_CLIENT);

        assertEquals(String.join("\n",
                "phoenix_queryserver_utils.setPath()",
                "",
                "url = tryDecode(args.url)",
                "if os.getenv('FLOCI_PHOENIX_HOST'):",
                "    import re",
                "    url = re.sub(r'(?i)^(https?://)?(localhost|127\\.0\\.0\\.1)(?=[:/]|$)',",
                "                 lambda m: (m.group(1) or '') + os.getenv('FLOCI_PHOENIX_HOST'), url)",
                "sqlfile = tryDecode(args.sqlfile)",
                ""), edited);
    }

    @Test
    void flocisQueryServerPutsItsOwnJarAheadOfPhoenixsClientAndRunsWithItsOwnConfiguration() {
        String command = EmrPhoenix.QUERY_SERVER_COMMAND;

        // Its jar before the client's, whose newer Jetty classes would run its Jetty otherwise.
        assertTrue(command.indexOf("/usr/lib/phoenix/phoenix-queryserver-[0-9]*.jar")
                < command.indexOf("/usr/lib/phoenix/phoenix-client-embedded-hbase-*.jar"), command);
        assertTrue(command.contains("/usr/lib/hadoop/lib/commons-collections-3*.jar"), command);
        assertTrue(command.contains("printf '%s\\n' '<configuration>' \"$FLOCI_PHOENIX_SITE\" '</configuration>'"
                + " > \"$conf/hbase-site.xml\""), command);
        assertTrue(command.contains("[ -z \"$FLOCI_PHOENIX_LOG4J2\" ] || printf '\\n%s\\n' \"$FLOCI_PHOENIX_LOG4J2\""
                + " >> \"$conf/log4j2.properties\""), command);
        assertTrue(command.contains("exec \"$java\" $options -cp \"$classpath\""
                + " -Dlog4j2.configurationFile=\"file:$conf/log4j2.properties\" \\\n"
                + "    org.apache.phoenix.queryserver.server.QueryServer\n"), command);
        assertEquals("(exec 3<>/dev/tcp/127.0.0.1/$FLOCI_PHOENIX_PORT) 2>/dev/null", EmrPhoenix.queryServerReady());
    }
}
