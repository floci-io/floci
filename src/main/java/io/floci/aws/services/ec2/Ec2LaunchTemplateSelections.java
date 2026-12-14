package io.floci.aws.services.ec2;

import jakarta.enterprise.context.RequestScoped;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Keeps name and version resolution stable between IAM evaluation and the operation in the same request, and the
 * subnet a launch naming none is placed in.
 */
@RequestScoped
public class Ec2LaunchTemplateSelections {

    private record Key(String account, String region, String name) {
    }

    /** A null id records that the name did not exist when IAM evaluated it. */
    record Selection(String id) {
    }

    private record VersionKey(String account, String region, String id, String requested) {
    }

    private record SubnetKey(String account, String region, String zone) {
    }

    private final Map<Key, Selection> selections = new HashMap<>();
    private final Map<VersionKey, String> versions = new HashMap<>();
    private final Map<SubnetKey, String> subnets = new HashMap<>();

    Selection resolve(String account, String region, String name, Supplier<String> lookup) {
        return selections.computeIfAbsent(new Key(account, region, name), ignored -> new Selection(lookup.get()));
    }

    Selection get(String account, String region, String name) {
        return selections.get(new Key(account, region, name));
    }

    /**
     * Records the version a launch's {@code requested} version of a template ({@code $Latest}, {@code $Default}, a
     * number, or empty for the default) named when IAM read it; the first reading stands.
     */
    void pin(String account, String region, String id, String requested, String resolved) {
        versions.putIfAbsent(new VersionKey(account, region, id, requested), resolved);
    }

    /** The version {@link #pin} recorded, or null. */
    String pinned(String account, String region, String id, String requested) {
        return versions.get(new VersionKey(account, region, id, requested));
    }

    /**
     * Records the subnet a launch naming none, placed in {@code zone} (blank or null for none), took when IAM read the
     * default security group it gets; the first reading stands.
     */
    void pinSubnet(String account, String region, String zone, String subnetId) {
        subnets.putIfAbsent(new SubnetKey(account, region, zone(zone)), subnetId);
    }

    /** The subnet {@link #pinSubnet} recorded, or null. */
    String pinnedSubnet(String account, String region, String zone) {
        return subnets.get(new SubnetKey(account, region, zone(zone)));
    }

    private static String zone(String zone) {
        return zone == null || zone.isBlank() ? "" : zone;
    }
}
