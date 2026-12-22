package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.testing.PartitionMatrix.PartitionCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AvailabilityZonesTest {

    private static EmulatorConfig config(String defaultRegion, String defaultZone) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultRegion()).thenReturn(defaultRegion);
        when(config.defaultAvailabilityZone()).thenReturn(defaultZone);
        return config;
    }

    @ParameterizedTest
    @MethodSource("io.floci.aws.testing.PartitionMatrix#cases")
    void zoneNamesAreTheRegionAndALetter(PartitionCase partitionCase) {
        String region = partitionCase.region();
        assertEquals(region + "a", AvailabilityZones.first(region));
        assertEquals(region + "a", AvailabilityZones.name(region, 1));
        assertEquals(region + "c", AvailabilityZones.name(region, 3));
        assertEquals(region + "z", AvailabilityZones.name(region, 26));
        assertEquals(List.of(region + "a", region + "b", region + "c"), AvailabilityZones.names(region, 3));
        assertEquals(List.of(), AvailabilityZones.names(region, 0));
    }

    @Test
    void aZoneNamePairsWithTheZoneIdOfTheSameIndex() {
        assertEquals(AvailabilityZoneIds.forIndex("eu-west-1", 2),
                AvailabilityZoneIds.forZoneName("eu-west-1", AvailabilityZones.name("eu-west-1", 2)));
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 27})
    void anIndexWithNoLetterIsRefused(int index) {
        assertThrows(IllegalArgumentException.class, () -> AvailabilityZones.name("us-east-1", index));
    }

    @Test
    void theConfiguredZoneAppliesInTheDefaultRegionOnly() {
        EmulatorConfig config = config("us-east-1", "us-east-1c");

        assertEquals("us-east-1c", AvailabilityZones.defaultFor("us-east-1", config));
        assertEquals("eu-west-1a", AvailabilityZones.defaultFor("eu-west-1", config));
        assertEquals("cn-north-1a", AvailabilityZones.defaultFor("cn-north-1", config));
    }

    @Test
    void aDeploymentInAnotherRegionKeepsItsConfiguredZoneThere() {
        EmulatorConfig config = config("cn-north-1", "cn-north-1b");

        assertEquals("cn-north-1b", AvailabilityZones.defaultFor("cn-north-1", config));
        assertEquals("us-east-1a", AvailabilityZones.defaultFor("us-east-1", config));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = " ")
    void aRecordWithNoRegionIsInTheDefaultRegion(String region) {
        assertEquals("us-east-1c", AvailabilityZones.defaultFor(region, "us-east-1", "us-east-1c"));
    }

    @Test
    void aConfiguredZoneOfAnotherRegionIsNotUsedInTheDefaultRegion() {
        EmulatorConfig config = config("eu-west-1", "us-east-1a");

        assertEquals("eu-west-1a", AvailabilityZones.defaultFor("eu-west-1", config));
        assertEquals("eu-west-1a", AvailabilityZones.defaultFor(null, config));
        assertEquals("us-east-1a", AvailabilityZones.defaultFor("us-east-1", config));
    }

    @Test
    void theRegionOfAnArnDecidesItsDefaultZone() {
        EmulatorConfig config = config("us-east-1", "us-east-1c");

        assertEquals("eu-west-1a",
                AvailabilityZones.defaultForArn("arn:aws:rds:eu-west-1:000000000000:db:one", config));
        assertEquals("us-east-1c",
                AvailabilityZones.defaultForArn("arn:aws:rds:us-east-1:000000000000:db:one", config));
        assertEquals("us-east-1c", AvailabilityZones.defaultForArn(null, config));
        assertEquals("us-east-1c", AvailabilityZones.defaultForArn("not-an-arn", config));
    }
}
