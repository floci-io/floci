package io.floci.aws.services.redshift;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManagedVpcEndpointsTest {

    @Test
    void aNameIsOneToThirtyLettersDigitsOrHyphensStartingWithALetter() {
        for (String name : List.of("a", "A-1-b", "reporting-vpc", "a".repeat(30))) {
            assertTrue(ManagedVpcEndpoints.isValidName(name), name);
        }
        for (String name : List.of("", " ", "1st", "-lead", "under_score", "dot.ted", "a".repeat(31))) {
            assertFalse(ManagedVpcEndpoints.isValidName(name), name);
        }
        assertFalse(ManagedVpcEndpoints.isValidName(null));
    }

    @Test
    void aNameHasNoConsecutiveOrTrailingHyphen() {
        assertFalse(ManagedVpcEndpoints.isValidName("double--hyphen"));
        assertFalse(ManagedVpcEndpoints.isValidName("trailing-"));
        assertTrue(ManagedVpcEndpoints.isValidName("single-hyphen"));
    }

    @Test
    void aGeneratedIdIsItsPrefixAndSeventeenHexDigitsAndDiffersEachTime() {
        String vpcEndpointId = ManagedVpcEndpoints.generatedId("vpce-");

        assertTrue(vpcEndpointId.matches("vpce-[0-9a-f]{17}"), vpcEndpointId);
        assertTrue(ManagedVpcEndpoints.generatedId("eni-").matches("eni-[0-9a-f]{17}"));
        assertNotEquals(vpcEndpointId, ManagedVpcEndpoints.generatedId("vpce-"));
    }
}
