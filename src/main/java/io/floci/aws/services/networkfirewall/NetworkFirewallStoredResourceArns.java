package io.floci.aws.services.networkfirewall;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Network Firewall of the resources a request names: the tags it keeps on the firewall, firewall policy
 * or rule group an ARN names, which the request-resources table's resource-tag keys for the type take as their values
 * ({@code aws:ResourceTag/<key>}). There is nothing to find: a request names a firewall or a firewall policy by its
 * ARN or by the name its ARN ends in, as Floci mints it ({@code firewall/<name>}), so the table builds its ARN itself;
 * a rule group named by its name and type is checked on {@code *}, as the table reads it.
 */
@ApplicationScoped
public class NetworkFirewallStoredResourceArns implements StoredResourceArns {

    private final NetworkFirewallService networkFirewall;

    @Inject
    public NetworkFirewallStoredResourceArns(NetworkFirewallService networkFirewall) {
        this.networkFirewall = networkFirewall;
    }

    @Override
    public String namespace() {
        return "network-firewall";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(networkFirewall.storedTags(arn));
    }
}
