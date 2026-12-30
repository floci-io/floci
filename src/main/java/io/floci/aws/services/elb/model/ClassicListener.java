package io.floci.aws.services.elb.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * A Classic (2012-06-01) load balancer listener.
 *
 * <p>Mirrors the {@code Listener} shape of the {@code elasticloadbalancing} 2012-06-01 model:
 * {@code Protocol}, {@code LoadBalancerPort} and {@code InstancePort} are required members,
 * {@code InstanceProtocol} and {@code SSLCertificateId} are optional. The names of the policies
 * enabled for the listener are the {@code PolicyNames} of its {@code ListenerDescription}.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class ClassicListener {

    private String protocol;
    private Integer loadBalancerPort;
    private String instanceProtocol;
    private Integer instancePort;
    private String sslCertificateId;
    /** Replaced whole by each write, never changed in place, so a response reads one whole set. */
    private volatile List<String> policyNames = List.of();

    public ClassicListener() {}

    public String getProtocol() { return protocol; }
    public void setProtocol(String protocol) { this.protocol = protocol; }

    public Integer getLoadBalancerPort() { return loadBalancerPort; }
    public void setLoadBalancerPort(Integer loadBalancerPort) { this.loadBalancerPort = loadBalancerPort; }

    public String getInstanceProtocol() {
        if (instanceProtocol != null && !instanceProtocol.isEmpty()) {
            return instanceProtocol;
        }
        return switch (protocol) {
            case "HTTPS" -> "HTTP";
            case "SSL" -> "TCP";
            case null, default -> protocol;
        };
    }
    public void setInstanceProtocol(String instanceProtocol) { this.instanceProtocol = instanceProtocol; }

    public Integer getInstancePort() { return instancePort; }
    public void setInstancePort(Integer instancePort) { this.instancePort = instancePort; }

    public String getSslCertificateId() { return sslCertificateId; }
    public void setSslCertificateId(String sslCertificateId) { this.sslCertificateId = sslCertificateId; }

    public List<String> getPolicyNames() { return policyNames; }
    public void setPolicyNames(List<String> policyNames) {
        this.policyNames = policyNames != null ? List.copyOf(policyNames) : List.of();
    }
}
