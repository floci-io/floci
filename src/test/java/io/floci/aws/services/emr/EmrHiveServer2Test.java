package io.floci.aws.services.emr;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EmrHiveServer2Test {

    @Test
    void itsThriftServiceListensOnTheServicePortsPagesPortOrTheOneTheClustersHiveSiteNames() {
        // "HiveServer2 Thrift", 10000, hive.server2.thrift.port.
        assertEquals(10000, EmrHiveServer2.port(Map.of()));
        assertEquals(10010, EmrHiveServer2.port(Map.of("hive.server2.thrift.port", " 10010 ")));
        // A value that names no port gives way to the default.
        for (String value : new String[]{"ten", "0", "65536", ""}) {
            assertEquals(10000, EmrHiveServer2.port(Map.of("hive.server2.thrift.port", value)), value);
        }
    }

    @Test
    void itActsAsTheHiveUserThroughAJvmOptionSoItsSessionsActForTheUsersTheirClientsConnectAs() {
        assertEquals(Map.of("hadoop.proxyuser.hive.hosts", "*", "hadoop.proxyuser.hive.groups", "*"),
                EmrHiveServer2.PROXY_USER);
        // A JVM option, not the HADOOP_USER_NAME variable, which Hive would take as the user of every session.
        assertEquals(Map.of("HIVESERVER2_HADOOP_OPTS", "-DHADOOP_USER_NAME=hive"),
                EmrHiveServer2.environment(Map.of()));
        assertEquals(Map.of("HADOOP_HEAPSIZE", "2048", "HIVESERVER2_HADOOP_OPTS", "-DHADOOP_USER_NAME=hive"),
                EmrHiveServer2.environment(Map.of("HADOOP_HEAPSIZE", "2048")));
        // The options the cluster's hive-env exports follow it; a HADOOP_USER_NAME it exports is the cluster's, as its
        // hive-env.sh's is on EMR.
        assertEquals("-DHADOOP_USER_NAME=hive -Xss4m", EmrHiveServer2.environment(
                Map.of("HIVESERVER2_HADOOP_OPTS", "-Xss4m")).get("HIVESERVER2_HADOOP_OPTS"));
        assertEquals("analyst", EmrHiveServer2.environment(Map.of("HADOOP_USER_NAME", "analyst"))
                .get("HADOOP_USER_NAME"));
    }
}
