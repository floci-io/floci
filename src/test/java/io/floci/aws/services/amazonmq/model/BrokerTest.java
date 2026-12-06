package io.floci.aws.services.amazonmq.model;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class BrokerTest {

    /**
     * containerId / accountId / volumeId / nodeName / host ports are internal bookkeeping but must survive a
     * serialize -> deserialize round-trip so the broker stays manageable after an
     * emulator restart (volume cleanup, container teardown, account-aware routing).
     * They are kept out of the API by the controller's explicit DescribeBroker
     * response, not by dropping them from storage.
     */
    @Test
    void internalFieldsPersistAcrossSerialization() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build();
        Broker broker = new Broker("b-1", "arn:aws:mq:us-east-1:000000000000:broker:n:b-1",
                "n", "RABBITMQ", "3.13", "SINGLE_INSTANCE", "mq.t3.micro");
        broker.setContainerId("container-xyz");
        broker.setAccountId("000000000000");
        broker.setVolumeId("a1b2c3");
        broker.setNodeName("rabbit@localhost");
        broker.setAmqpHostPort(5680);
        broker.setConsoleHostPort(15680);

        Broker roundTripped = mapper.readValue(mapper.writeValueAsString(broker), Broker.class);

        assertEquals("container-xyz", roundTripped.getContainerId());
        assertEquals("000000000000", roundTripped.getAccountId());
        assertEquals("a1b2c3", roundTripped.getVolumeId());
        assertEquals("rabbit@localhost", roundTripped.getNodeName());
        assertEquals(5680, roundTripped.getAmqpHostPort());
        assertEquals(15680, roundTripped.getConsoleHostPort());
    }

    @Test
    void createBrokerMembersPersistAcrossSerialization() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build();
        Broker broker = new Broker("b-1", "arn", "n", "RABBITMQ", "3.13", "SINGLE_INSTANCE", "mq.t3.micro");
        broker.setSecurityGroups(List.of("sg-1"));
        broker.setMaintenanceWindowStartTime(Map.of("dayOfWeek", "MONDAY"));
        broker.setConfiguration(Map.of("id", "c-1", "revision", 2));
        broker.setStorageType("EBS");

        Broker roundTripped = mapper.readValue(mapper.writeValueAsString(broker), Broker.class);

        assertEquals(List.of("sg-1"), roundTripped.getSecurityGroups());
        assertEquals(Map.of("dayOfWeek", "MONDAY"), roundTripped.getMaintenanceWindowStartTime());
        assertEquals(Map.of("id", "c-1", "revision", 2), roundTripped.getConfiguration());
        assertEquals("EBS", roundTripped.getStorageType());
    }

    /** A broker persisted before these members existed must still load, with them absent. */
    @Test
    void brokerPersistedWithoutNewMembersStillLoads() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build();
        Broker old = mapper.readValue(
                "{\"brokerId\":\"b-1\",\"brokerName\":\"n\",\"engineType\":\"RABBITMQ\",\"containerId\":\"c\"}",
                Broker.class);

        assertEquals("b-1", old.getBrokerId());
        assertNull(old.getSecurityGroups());
        assertNull(old.getConfiguration());
        assertNull(old.getEncryptionOptions());
    }
}
