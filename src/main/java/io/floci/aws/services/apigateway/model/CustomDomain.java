package io.floci.aws.services.apigateway.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class CustomDomain {
    private String domainName;
    private String domainNameId;
    private String policy;
    private volatile String routingMode = "BASE_PATH_MAPPING_ONLY";
    private volatile List<RoutingRule> routingRules = List.of();
    private volatile List<DomainNameAccessAssociation> accessAssociations = List.of();
    private String certificateName;
    private String certificateArn;
    private String certificateUploadDate;
    private String regionalDomainName;
    private String regionalHostedZoneId;
    private String regionalCertificateName;
    private String regionalCertificateArn;
    private String distributionDomainName;
    private String distributionHostedZoneId;
    private String endpointConfigurationType; // REGIONAL, EDGE or PRIVATE
    private String domainNameStatus; // AVAILABLE, UPDATING, PENDING
    private String securityPolicy;
    private Map<String, String> tags;

    public CustomDomain() {
        this.domainNameStatus = "AVAILABLE";
        this.endpointConfigurationType = "REGIONAL";
        this.securityPolicy = "TLS_1_2";
    }

    public String getDomainName() { return domainName; }
    public void setDomainName(String domainName) { this.domainName = domainName; }

    public String getDomainNameId() { return domainNameId; }
    public String getPolicy() { return policy; }
    public void setPolicy(String policy) { this.policy = policy; }
    public void setDomainNameId(String domainNameId) { this.domainNameId = domainNameId; }

    public String getRoutingMode() { return routingMode; }
    public void setRoutingMode(String routingMode) { this.routingMode = routingMode; }

    public List<RoutingRule> getRoutingRules() { return routingRules; }
    public void setRoutingRules(List<RoutingRule> rules) { routingRules = List.copyOf(rules); }

    public List<DomainNameAccessAssociation> getAccessAssociations() { return accessAssociations; }
    public void setAccessAssociations(List<DomainNameAccessAssociation> associations) {
        accessAssociations = List.copyOf(associations);
    }

    public String getCertificateName() { return certificateName; }
    public void setCertificateName(String certificateName) { this.certificateName = certificateName; }

    public String getCertificateArn() { return certificateArn; }
    public void setCertificateArn(String certificateArn) { this.certificateArn = certificateArn; }

    public String getCertificateUploadDate() { return certificateUploadDate; }
    public void setCertificateUploadDate(String certificateUploadDate) { this.certificateUploadDate = certificateUploadDate; }

    public String getRegionalDomainName() { return regionalDomainName; }
    public void setRegionalDomainName(String regionalDomainName) { this.regionalDomainName = regionalDomainName; }

    public String getRegionalHostedZoneId() { return regionalHostedZoneId; }
    public void setRegionalHostedZoneId(String regionalHostedZoneId) { this.regionalHostedZoneId = regionalHostedZoneId; }

    public String getRegionalCertificateName() { return regionalCertificateName; }
    public void setRegionalCertificateName(String regionalCertificateName) { this.regionalCertificateName = regionalCertificateName; }

    public String getRegionalCertificateArn() { return regionalCertificateArn; }
    public void setRegionalCertificateArn(String regionalCertificateArn) { this.regionalCertificateArn = regionalCertificateArn; }

    public String getDistributionDomainName() { return distributionDomainName; }
    public void setDistributionDomainName(String distributionDomainName) { this.distributionDomainName = distributionDomainName; }

    public String getDistributionHostedZoneId() { return distributionHostedZoneId; }
    public void setDistributionHostedZoneId(String distributionHostedZoneId) { this.distributionHostedZoneId = distributionHostedZoneId; }

    public String getEndpointConfigurationType() { return endpointConfigurationType; }
    public void setEndpointConfigurationType(String endpointConfigurationType) { this.endpointConfigurationType = endpointConfigurationType; }

    public String getDomainNameStatus() { return domainNameStatus; }
    public void setDomainNameStatus(String domainNameStatus) { this.domainNameStatus = domainNameStatus; }

    public String getSecurityPolicy() { return securityPolicy; }
    public void setSecurityPolicy(String securityPolicy) { this.securityPolicy = securityPolicy; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }
}
