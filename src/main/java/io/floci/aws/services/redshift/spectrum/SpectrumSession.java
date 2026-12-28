package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.services.redshift.proxy.RedshiftRoleCaller;

import java.util.List;

public record SpectrumSession(String accountId, String clusterKey, String databaseName,
                              List<String> iamRoleArns, boolean inTransaction, String resourceArn,
                              String databaseUser) {
    public SpectrumSession {
        iamRoleArns = iamRoleArns == null ? List.of() : List.copyOf(iamRoleArns);
    }

    /** A session whose cluster's ARN and database user are not known. */
    public SpectrumSession(String accountId, String clusterKey, String databaseName, List<String> iamRoleArns,
                           boolean inTransaction) {
        this(accountId, clusterKey, databaseName, iamRoleArns, inTransaction, null, null);
    }

    /** This session, in a transaction or not. */
    public SpectrumSession withTransaction(boolean open) {
        return new SpectrumSession(accountId, clusterKey, databaseName, iamRoleArns, open, resourceArn, databaseUser);
    }

    /** This session, run by {@code user}. */
    public SpectrumSession withDatabaseUser(String user) {
        return new SpectrumSession(accountId, clusterKey, databaseName, iamRoleArns, inTransaction, resourceArn, user);
    }

    /** Who an IAM role this session names is assumed for. */
    public RedshiftRoleCaller roleCaller() {
        return new RedshiftRoleCaller(accountId, iamRoleArns, resourceArn, databaseUser);
    }

    /** {@link #clusterIdentifier(String)} of this session's cluster key. */
    public String clusterIdentifier() {
        return clusterIdentifier(clusterKey);
    }

    /**
     * The cluster identifier a cluster key {@code <account>:<identifier>} names, the key the proxy and the Data
     * API run a cluster's sessions under; the whole key when it has no account part, and null for none.
     */
    public static String clusterIdentifier(String clusterKey) {
        if (clusterKey == null) {
            return null;
        }
        int separator = clusterKey.indexOf(':');
        return separator < 0 ? clusterKey : clusterKey.substring(separator + 1);
    }
}
