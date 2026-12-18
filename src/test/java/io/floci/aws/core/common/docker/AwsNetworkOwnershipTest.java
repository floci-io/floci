package io.floci.aws.core.common.docker;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AwsNetworkOwnershipTest {

    private final AwsNetworkOwnership ownership = new AwsNetworkOwnership();

    @Test
    void aNetworkWithTheOwnerLabelOrAnOlderVpcLabelIsFlocis() {
        assertTrue(ownership.madeByEmulator(Map.of(ContainerStorageHelper.OWNER_LABEL, "default/4566")));
        assertTrue(ownership.madeByEmulator(Map.of("floci_vpc_owner_port", "4566")));
        assertFalse(ownership.madeByEmulator(Map.of("com.docker.compose.project", "app")));
        assertFalse(ownership.madeByEmulator(null));
    }
}
