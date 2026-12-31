package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;

import java.util.ArrayList;
import java.util.List;

/**
 * The names of a Region's availability zones, the Region id and a letter ({@code eu-west-1a}), and
 * the zone a resource reports when its request names none. {@link AvailabilityZoneIds} gives the
 * zone id that goes with a name.
 */
public final class AvailabilityZones {

    private static final int LETTERS = 26;

    private AvailabilityZones() {
    }

    /** The first zone of {@code region}: {@code eu-west-1a} for {@code eu-west-1}. */
    public static String first(String region) {
        return name(region, 1);
    }

    /**
     * The name of the {@code index}-th zone of {@code region}, counting from 1 as
     * {@link AvailabilityZoneIds#forIndex} does: {@code name("eu-west-1", 2)} is {@code eu-west-1b}.
     *
     * @throws IllegalArgumentException when {@code index} has no letter
     */
    public static String name(String region, int index) {
        if (index < 1 || index > LETTERS) {
            throw new IllegalArgumentException("No availability zone letter for index " + index);
        }
        return region + (char) ('a' + index - 1);
    }

    /** The names of the first {@code count} zones of {@code region}, in order. */
    public static List<String> names(String region, int count) {
        List<String> names = new ArrayList<>(count);
        for (int index = 1; index <= count; index++) {
            names.add(name(region, index));
        }
        return List.copyOf(names);
    }

    /**
     * The zone a resource in {@code region} is in when nothing places it: the configured
     * {@code floci.default-availability-zone} in the configured default Region, which is the Region
     * that key describes, and the Region's {@link #first} zone everywhere else. A null or blank
     * {@code region} is a record stored without one, which belongs to the default Region. A configured
     * zone that is not one of the default Region's (the key left at its own default under another
     * {@code floci.default-region}) is not used: the default Region's first zone is.
     */
    public static String defaultFor(String region, String defaultRegion, String defaultRegionZone) {
        if (region == null || region.isBlank() || region.equals(defaultRegion)) {
            return isZoneOf(defaultRegionZone, defaultRegion) ? defaultRegionZone : first(defaultRegion);
        }
        return first(region);
    }

    /** Whether {@code zone} has the shape of one of {@code region}'s zone names: the Region id and an ASCII letter. */
    public static boolean isZoneOf(String zone, String region) {
        if (zone == null || region == null || zone.length() != region.length() + 1 || !zone.startsWith(region)) {
            return false;
        }
        char letter = zone.charAt(zone.length() - 1);
        return letter >= 'a' && letter <= 'z';
    }

    /** {@link #defaultFor(String, String, String)} with the deployment's configured Region and zone. */
    public static String defaultFor(String region, EmulatorConfig config) {
        return defaultFor(region, config.defaultRegion(), config.defaultAvailabilityZone());
    }

    /**
     * {@link #defaultFor(String, EmulatorConfig)} for the Region {@code arn} names. A record stored
     * without an ARN, or with one that names no Region, belongs to the default Region.
     */
    public static String defaultForArn(String arn, EmulatorConfig config) {
        return defaultFor(AwsArnUtils.regionOrDefault(arn, null), config);
    }
}
