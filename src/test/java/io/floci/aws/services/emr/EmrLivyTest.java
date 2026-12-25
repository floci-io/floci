package io.floci.aws.services.emr;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmrLivyTest {

    @Test
    void theServerListensOnThePortItsLivyConfNamesElseEmrs() {
        assertEquals(EmrLivy.PORT, EmrLivy.port(Map.of()));
        assertEquals(8999, EmrLivy.port(Map.of(EmrLivy.PORT_PROPERTY, " 8999 ")));
        assertEquals(EmrLivy.PORT, EmrLivy.port(Map.of(EmrLivy.PORT_PROPERTY, "livy")));
        assertEquals(EmrLivy.PORT, EmrLivy.port(Map.of(EmrLivy.PORT_PROPERTY, "0")));
        assertEquals(EmrLivy.PORT, EmrLivy.port(Map.of(EmrLivy.PORT_PROPERTY, "65536")));
    }

    @Test
    void theServersCommandGetsTheClustersClassificationsWhereItHasAnyAndItsPortAndName() {
        Map<String, String> livyConf = new LinkedHashMap<>();
        livyConf.put("livy.spark.deploy-mode", "cluster");
        livyConf.put(EmrLivy.PORT_PROPERTY, "8999");

        Map<String, String> variables = EmrLivy.environment(livyConf, Map.of("LIVY_SERVER_JAVA_OPTS", "-Xmx1g"),
                Map.of("log4j.rootCategory", "DEBUG"), "ip-10-0-0-1.ec2.internal");

        assertEquals("livy.spark.deploy-mode = cluster\nlivy.server.port = 8999",
                variables.get(EmrLivy.CONF_VARIABLE));
        assertEquals("export LIVY_SERVER_JAVA_OPTS='-Xmx1g'", variables.get(EmrLivy.ENV_VARIABLE));
        assertEquals("log4j.rootCategory = DEBUG", variables.get(EmrLivy.LOG4J_VARIABLE));
        assertEquals("8999", variables.get(EmrLivy.PORT_VARIABLE));
        // The primary node's name, as the server runs there.
        assertEquals("ip-10-0-0-1.ec2.internal", variables.get(EmrLivy.HOST_VARIABLE));
        assertEquals(Map.of(EmrLivy.PORT_VARIABLE, "8998", EmrLivy.HOST_VARIABLE, "ip-10-0-0-2.ec2.internal"),
                EmrLivy.environment(Map.of(), Map.of(), Map.of(), "ip-10-0-0-2.ec2.internal"));
    }

    @Test
    void theServersOwnAddressAndPortFollowTheClustersLivyConfSoItsDoNotMoveIt() {
        String command = EmrLivy.SERVER_COMMAND;
        int clusters = command.indexOf("$" + EmrLivy.CONF_VARIABLE);
        assertTrue(command.indexOf("livy.spark.master = yarn") < clusters, command);
        assertTrue(clusters < command.indexOf("livy.server.host = 0.0.0.0"), command);
        assertTrue(clusters < command.indexOf("livy.server.port = $" + EmrLivy.PORT_VARIABLE), command);
        assertTrue(command.contains("exec " + EmrLivy.HOME + "/bin/livy-server\n"), command);
    }
}
