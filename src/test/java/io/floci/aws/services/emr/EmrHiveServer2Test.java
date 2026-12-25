package io.floci.aws.services.emr;

import org.junit.jupiter.api.Test;

import java.util.List;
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
    void itActsAsTheHiveUserWithItsProxyUserPropertiesUnlessTheClustersHiveEnvNamesAnother() {
        assertEquals(Map.of("hadoop.proxyuser.hive.hosts", "*", "hadoop.proxyuser.hive.groups", "*"),
                EmrHiveServer2.PROXY_USER);
        assertEquals(List.of("HADOOP_USER_NAME", "HADOOP_HEAPSIZE"),
                List.copyOf(EmrHiveServer2.environment(Map.of("HADOOP_HEAPSIZE", "2048")).keySet()));
        assertEquals("hive", EmrHiveServer2.environment(Map.of()).get("HADOOP_USER_NAME"));
        // A hive-env export comes after it, as hive-env.sh is read after the variables the server starts with.
        assertEquals("analyst", EmrHiveServer2.environment(Map.of("HADOOP_USER_NAME", "analyst"))
                .get("HADOOP_USER_NAME"));
    }
}
