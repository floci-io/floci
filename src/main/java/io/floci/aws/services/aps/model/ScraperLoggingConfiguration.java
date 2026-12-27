package io.floci.aws.services.aps.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

/**
 * A scraper's logging configuration: the log group its collector's events go to, which of its components log, and its
 * status. A stored one is never changed: an update stores a new one, so the collector's log reader always reads a
 * whole configuration.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class ScraperLoggingConfiguration {

    private String scraperId;
    private String logGroupArn;
    private String scraperComponents;
    private String status;
    private String statusReason;
    private Instant modifiedAt;

    public ScraperLoggingConfiguration() {
    }

    public String getScraperId() { return scraperId; }
    public void setScraperId(String scraperId) { this.scraperId = scraperId; }

    public String getLogGroupArn() { return logGroupArn; }
    public void setLogGroupArn(String logGroupArn) { this.logGroupArn = logGroupArn; }

    /** The {@code scraperComponents} list, as JSON. */
    public String getScraperComponents() { return scraperComponents; }
    public void setScraperComponents(String scraperComponents) { this.scraperComponents = scraperComponents; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getStatusReason() { return statusReason; }
    public void setStatusReason(String statusReason) { this.statusReason = statusReason; }

    public Instant getModifiedAt() { return modifiedAt; }
    public void setModifiedAt(Instant modifiedAt) { this.modifiedAt = modifiedAt; }
}
