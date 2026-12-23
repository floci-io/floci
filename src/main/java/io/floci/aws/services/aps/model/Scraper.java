package io.floci.aws.services.aps.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.Map;

/**
 * A scraper: what it collects from ({@code source}), where it writes ({@code destination}), its configuration and its
 * status. The union members AMP echoes back as they were given ({@code source}, {@code destination},
 * {@code roleConfiguration}, {@code exporters}) are kept as the JSON of the request that set them, checked by the
 * generated request shapes. The collector's address in its VPC is kept so a restart gives it back, and the id of the
 * service-linked role its create got so its delete removes that role alone, never one made since under its name.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Scraper {

    private String scraperId;
    private String arn;
    private String alias;
    private String roleArn;
    private String roleId;
    private String status;
    private String statusReason;
    private Instant createdAt;
    private Instant lastModifiedAt;
    private volatile Map<String, String> tags;
    private String configurationBlob;
    private String source;
    private String destination;
    private String roleConfiguration;
    private String exporters;
    private String collectorSubnetId;
    private String collectorAddress;
    /**
     * When the OpenSearch Service domain its managed exporter collects from was created, as resolved when the scraper
     * was created or last updated: "If you recreate the domain, it gets a new endpoint". A domain created again under
     * its name keeps its ARN and {@code DomainId}, so its creation time is what tells it from the one resolved.
     */
    private Instant openSearchDomainCreatedAt;

    public Scraper() {
    }

    public String getScraperId() { return scraperId; }
    public void setScraperId(String scraperId) { this.scraperId = scraperId; }

    public String getArn() { return arn; }
    public void setArn(String arn) { this.arn = arn; }

    public String getAlias() { return alias; }
    public void setAlias(String alias) { this.alias = alias; }

    public String getRoleArn() { return roleArn; }
    public void setRoleArn(String roleArn) { this.roleArn = roleArn; }

    public String getRoleId() { return roleId; }
    public void setRoleId(String roleId) { this.roleId = roleId; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getStatusReason() { return statusReason; }
    public void setStatusReason(String statusReason) { this.statusReason = statusReason; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public Instant getLastModifiedAt() { return lastModifiedAt; }
    public void setLastModifiedAt(Instant lastModifiedAt) { this.lastModifiedAt = lastModifiedAt; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }

    /** The configuration, base64 as the request gave it. */
    public String getConfigurationBlob() { return configurationBlob; }
    public void setConfigurationBlob(String configurationBlob) { this.configurationBlob = configurationBlob; }

    /** The {@code source} union, as JSON. */
    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }

    /** The {@code destination} union, as JSON. */
    public String getDestination() { return destination; }
    public void setDestination(String destination) { this.destination = destination; }

    /** The {@code roleConfiguration}, as JSON; null when none was given. */
    public String getRoleConfiguration() { return roleConfiguration; }
    public void setRoleConfiguration(String roleConfiguration) { this.roleConfiguration = roleConfiguration; }

    /** The {@code exporters} list, as JSON; null when none was given. */
    public String getExporters() { return exporters; }
    public void setExporters(String exporters) { this.exporters = exporters; }

    /** The subnet the collector has its address in; null while it has none. */
    public String getCollectorSubnetId() { return collectorSubnetId; }
    public void setCollectorSubnetId(String collectorSubnetId) { this.collectorSubnetId = collectorSubnetId; }

    /** The collector's address in the source's VPC; null while it has none. */
    public String getCollectorAddress() { return collectorAddress; }
    public void setCollectorAddress(String collectorAddress) { this.collectorAddress = collectorAddress; }

    /** When the OpenSearch Service domain its managed exporter collects from was created; null until resolved. */
    public Instant getOpenSearchDomainCreatedAt() { return openSearchDomainCreatedAt; }
    public void setOpenSearchDomainCreatedAt(Instant openSearchDomainCreatedAt) {
        this.openSearchDomainCreatedAt = openSearchDomainCreatedAt;
    }
}
