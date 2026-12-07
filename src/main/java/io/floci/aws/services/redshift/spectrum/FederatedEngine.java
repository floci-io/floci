package io.floci.aws.services.redshift.spectrum;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** The database engine a federated external schema reads, with the port Redshift assumes when the statement names none. */
@RegisterForReflection
public enum FederatedEngine {
    POSTGRES("PostgreSQL", 5432),
    MYSQL("MySQL", 3306);

    private final String displayName;
    private final int defaultPort;

    FederatedEngine(String displayName, int defaultPort) {
        this.displayName = displayName;
        this.defaultPort = defaultPort;
    }

    public String displayName() {
        return displayName;
    }

    public int defaultPort() {
        return defaultPort;
    }
}
