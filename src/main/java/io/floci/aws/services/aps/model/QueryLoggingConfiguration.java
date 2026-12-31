package io.floci.aws.services.aps.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A workspace's query logging configuration: a logging configuration whose one destination takes the queries that
 * process more than {@code qspThreshold} samples.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class QueryLoggingConfiguration extends LoggingConfiguration {

    private long qspThreshold;

    public QueryLoggingConfiguration() {
    }

    public long getQspThreshold() { return qspThreshold; }
    public void setQspThreshold(long qspThreshold) { this.qspThreshold = qspThreshold; }
}
