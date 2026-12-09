package io.floci.aws.services.opensearch;

import io.floci.aws.services.opensearch.model.AdvancedSecurityOptions;
import io.floci.aws.services.opensearch.model.ClusterConfig;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.EbsOptions;
import io.floci.aws.services.opensearch.model.EncryptionAtRestOptions;
import io.floci.aws.services.opensearch.model.NodeToNodeEncryptionOptions;
import io.floci.aws.services.opensearch.model.OffPeakWindowOptions;
import io.floci.aws.services.opensearch.model.VpcOptions;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/**
 * The deployment type an UpdateDomainConfig dry run answers, read from the request against the domain as it is,
 * after the developer guide's lists of the changes that usually cause a blue/green deployment and of those that
 * don't (<a href="https://docs.aws.amazon.com/opensearch-service/latest/developerguide/managedomains-configuration-changes.html">
 * Making configuration changes</a>). Floci applies every change at once, so AWS's {@code Undetermined}, for a domain
 * still in the middle of an update, never applies; nor does the guide's rule that a volume change within six hours of
 * the last one needs a blue/green deployment.
 */
final class OpenSearchDeploymentTypes {

    static final String BLUE_GREEN = "Blue/Green";
    static final String DYNAMIC_UPDATE = "DynamicUpdate";
    static final String NONE = "None";
    /** The message the guide shows for a blue/green dry run; it shows none for the other types. */
    static final String BLUE_GREEN_MESSAGE = "This change will require a blue/green deployment.";

    private OpenSearchDeploymentTypes() {
    }

    /**
     * {@link #BLUE_GREEN} when any change the request makes is on the guide's blue/green list, {@link #DYNAMIC_UPDATE}
     * when it makes only other changes, {@link #NONE} when it changes nothing. Members are read as the update applies
     * them: one the request leaves out, or sets to the value the domain has, changes nothing.
     */
    static String of(ObjectMapper mapper, Domain domain, String engineVersion, ClusterConfig clusterConfig, EbsOptions ebsOptions,
                     String accessPolicies, OpenSearchService.DomainOptions options) {
        if (needsBlueGreen(domain, engineVersion, clusterConfig, ebsOptions, options)) {
            return BLUE_GREEN;
        }
        return changesAnything(mapper, domain, clusterConfig, ebsOptions, accessPolicies, options) ? DYNAMIC_UPDATE : NONE;
    }

    private static boolean needsBlueGreen(Domain domain, String engineVersion, ClusterConfig clusterConfig,
                                          EbsOptions ebsOptions, OpenSearchService.DomainOptions options) {
        if (engineVersion != null && !engineVersion.isBlank() && !engineVersion.equals(domain.getEngineVersion())) {
            return true;
        }
        ClusterConfig cluster = domain.getClusterConfig();
        if (clusterConfig != null) {
            if (changes(clusterConfig.getInstanceType(), cluster.getInstanceType())
                    || changes(clusterConfig.isDedicatedMasterEnabled(), cluster.isDedicatedMasterEnabled())
                    || changes(clusterConfig.isZoneAwarenessEnabled(), cluster.isZoneAwarenessEnabled())
                    || changes(clusterConfig.getAvailabilityZoneCount(), cluster.getAvailabilityZoneCount())
                    || addsMasterToTwoInMultiAz(cluster, clusterConfig)) {
                return true;
            }
        }
        EbsOptions ebs = domain.getEbsOptions();
        if (ebsOptions != null) {
            if (changes(ebsOptions.isEbsEnabled(), ebs.isEbsEnabled())
                    || changes(ebsOptions.getVolumeType(), ebs.getVolumeType())
                    || (positive(ebsOptions.getVolumeSize()) && ebs.getVolumeSize() != null
                            && ebsOptions.getVolumeSize() < ebs.getVolumeSize())) {
                return true;
            }
        }
        if (options == null) {
            return false;
        }
        return changesVpc(domain.getVpcOptions(), options.vpcOptions())
                || turnsOnFineGrainedAccessControl(domain.getAdvancedSecurityOptions(), options.advancedSecurityOptions())
                || turnsOnEncryptionAtRest(domain.getEncryptionAtRestOptions(), options.encryptionAtRestOptions())
                || turnsOnNodeToNodeEncryption(domain.getNodeToNodeEncryptionOptions(),
                        options.nodeToNodeEncryptionOptions())
                || (options.advancedOptions() != null
                        && !options.advancedOptions().equals(domain.getAdvancedOptions()));
    }

    private static boolean changesAnything(ObjectMapper mapper, Domain domain, ClusterConfig clusterConfig, EbsOptions ebsOptions,
                                           String accessPolicies, OpenSearchService.DomainOptions options) {
        ClusterConfig cluster = domain.getClusterConfig();
        if (clusterConfig != null
                && ((positive(clusterConfig.getInstanceCount())
                        && changes(clusterConfig.getInstanceCount(), cluster.getInstanceCount()))
                    || changes(clusterConfig.getDedicatedMasterType(), cluster.getDedicatedMasterType())
                    || changes(clusterConfig.getDedicatedMasterCount(), cluster.getDedicatedMasterCount()))) {
            return true;
        }
        EbsOptions ebs = domain.getEbsOptions();
        if (ebsOptions != null
                && ((positive(ebsOptions.getVolumeSize()) && changes(ebsOptions.getVolumeSize(), ebs.getVolumeSize()))
                    || changes(ebsOptions.getIops(), ebs.getIops())
                    || changes(ebsOptions.getThroughput(), ebs.getThroughput()))) {
            return true;
        }
        if (changes(accessPolicies, domain.getAccessPolicies())) {
            return true;
        }
        if (options == null) {
            return false;
        }
        return changes(mapper, options.advancedSecurityOptions(), domain.getAdvancedSecurityOptions())
                || changes(mapper, options.encryptionAtRestOptions(), domain.getEncryptionAtRestOptions())
                || changes(mapper, options.nodeToNodeEncryptionOptions(), domain.getNodeToNodeEncryptionOptions())
                || changes(mapper, options.domainEndpointOptions(), domain.getDomainEndpointOptions())
                || changes(options.ipAddressType(), domain.getIpAddressType())
                || changesOffPeakWindow(options.offPeakWindowOptions(), domain.getOffPeakWindowOptions())
                || (options.softwareUpdateOptions() != null
                        && options.softwareUpdateOptions().getAutoSoftwareUpdateEnabled() != null
                        && changes(mapper, options.softwareUpdateOptions(), domain.getSoftwareUpdateOptions()));
    }

    /** As the update merges it: only the members the request sets, the start minutes defaulting to 0 with an hour. */
    private static boolean changesOffPeakWindow(OffPeakWindowOptions supplied, OffPeakWindowOptions current) {
        if (supplied == null) {
            return false;
        }
        OffPeakWindowOptions now = current != null ? current : new OffPeakWindowOptions();
        return changes(supplied.getEnabled(), now.getEnabled())
                || (supplied.getStartHours() != null
                        && (changes(supplied.getStartHours(), now.getStartHours())
                            || !Objects.equals(supplied.getStartMinutes() != null ? supplied.getStartMinutes() : 0L,
                                    now.getStartMinutes())));
    }

    /** The guide's "increasing the dedicated master node count for Multi-AZ domains with two dedicated master nodes". */
    private static boolean addsMasterToTwoInMultiAz(ClusterConfig cluster, ClusterConfig supplied) {
        return Boolean.TRUE.equals(cluster.isZoneAwarenessEnabled())
                && Boolean.TRUE.equals(cluster.isDedicatedMasterEnabled())
                && Objects.equals(cluster.getDedicatedMasterCount(), 2)
                && supplied.getDedicatedMasterCount() != null && supplied.getDedicatedMasterCount() > 2;
    }

    private static boolean changesVpc(VpcOptions current, VpcOptions supplied) {
        if (supplied == null) {
            return false;
        }
        return !sameMembers(supplied.getSubnetIds(), current != null ? current.getSubnetIds() : List.of())
                || !sameMembers(supplied.getSecurityGroupIds(),
                        current != null ? current.getSecurityGroupIds() : List.of());
    }

    private static boolean turnsOnFineGrainedAccessControl(AdvancedSecurityOptions current,
                                                           AdvancedSecurityOptions supplied) {
        return supplied != null && supplied.isEnabled() && (current == null || !current.isEnabled());
    }

    private static boolean turnsOnEncryptionAtRest(EncryptionAtRestOptions current, EncryptionAtRestOptions supplied) {
        return supplied != null && supplied.isEnabled() && (current == null || !current.isEnabled());
    }

    private static boolean turnsOnNodeToNodeEncryption(NodeToNodeEncryptionOptions current,
                                                       NodeToNodeEncryptionOptions supplied) {
        return supplied != null && supplied.isEnabled() && (current == null || !current.isEnabled());
    }

    private static boolean sameMembers(List<String> a, List<String> b) {
        return new HashSet<>(a != null ? a : List.of()).equals(new HashSet<>(b != null ? b : List.of()));
    }

    /** A member the request sets to something other than the domain's value. */
    private static boolean changes(Object supplied, Object current) {
        return supplied != null && !supplied.equals(current);
    }

    /** An options member the request sets, compared with the domain's as their JSON, as the models keep no equals. */
    private static boolean changes(ObjectMapper mapper, Object supplied, Object current) {
        return supplied != null && !mapper.valueToTree(supplied).equals(mapper.valueToTree(current));
    }

    private static boolean positive(Integer value) {
        return value != null && value > 0;
    }
}
