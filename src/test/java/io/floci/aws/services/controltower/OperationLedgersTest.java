package io.floci.aws.services.controltower;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class OperationLedgersTest {

    @Test
    void anAccountAndRegionKeepTheirNewestOperationsAlone() {
        OperationLedgers<Integer> ledgers = new OperationLedgers<>();
        ledgers.record("111111111111", "us-east-1", "other", -1);
        for (int i = 0; i <= 250; i++) {
            ledgers.record("222222222222", "us-east-1", "op-" + i, i);
        }

        assertNull(ledgers.find("222222222222", "us-east-1", "op-0"));
        assertEquals(1, ledgers.find("222222222222", "us-east-1", "op-1"));
        assertNull(ledgers.find("222222222222", "us-west-2", "op-1"));
        assertEquals(250, ledgers.newestFirst("222222222222", "us-east-1").size());
        assertEquals(250, ledgers.newestFirst("222222222222", "us-east-1").getFirst());
        assertEquals(List.of(-1), ledgers.newestFirst("111111111111", "us-east-1"));
        assertEquals(List.of(), ledgers.newestFirst("333333333333", "us-east-1"));
    }
}
