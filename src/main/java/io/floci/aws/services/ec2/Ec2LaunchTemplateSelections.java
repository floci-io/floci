package io.floci.aws.services.ec2;

import io.floci.aws.core.common.PlannedResources;
import jakarta.enterprise.context.RequestScoped;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Keeps name and version resolution stable between IAM evaluation and the operation in the same request, the
 * subnet a launch naming none is placed in, the EBS defaults the volumes a launch makes take, and what the request's
 * dry run said it makes and uses.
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

    private record RegionKey(String account, String region) {
    }

    private final Map<Key, Selection> selections = new HashMap<>();
    private final Map<VersionKey, String> versions = new HashMap<>();
    private final Map<SubnetKey, String> subnets = new HashMap<>();
    private final Map<RegionKey, Ec2EbsEncryptionService.EbsDefaults> ebsDefaults = new HashMap<>();
    private final Map<List<Object>, PlannedResources.Plan> plans = new HashMap<>();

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

    /** Records the EBS defaults IAM read for the volumes a launch makes in the region; the first reading stands. */
    void pinEbsDefaults(String account, String region, Ec2EbsEncryptionService.EbsDefaults defaults) {
        ebsDefaults.putIfAbsent(new RegionKey(account, region), defaults);
    }

    /**
     * What a request of {@code account} in {@code region} whose own parameters are {@code request} makes and uses, as
     * {@code plan}, its dry run through its handler, says, run once for the request: its authorization reads it for
     * each resource it is checked on.
     */
    PlannedResources.Plan plan(String account, String region, Map<String, String> request,
                               Supplier<PlannedResources.Plan> plan) {
        List<Object> key = List.of(account, region, new HashMap<>(request));
        PlannedResources.Plan found = plans.get(key);
        if (found == null) {
            found = plan.get();
            plans.put(key, found);
        }
        return found;
    }

    /** The EBS defaults {@link #pinEbsDefaults} recorded, or null. */
    Ec2EbsEncryptionService.EbsDefaults pinnedEbsDefaults(String account, String region) {
        return ebsDefaults.get(new RegionKey(account, region));
    }

    private static String zone(String zone) {
        return zone == null || zone.isBlank() ? "" : zone;
    }
}
