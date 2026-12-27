package io.floci.aws.services.mwaa.proxy;

import io.floci.aws.core.common.AuthorizedValues;
import io.floci.aws.core.common.Digests;
import io.floci.aws.services.mwaa.MwaaEnvironmentManager;

import java.util.List;

/**
 * Whom a caller of Amazon MWAA signs in to Airflow as. With IAM enforcement on, that is an Airflow user of their own
 * with the default roles their policies allow: "Amazon MWAA manages access to your environment by mapping your IAM
 * principals to one or more of Apache Airflow's default roles". Without it, it is the environment's admin.
 *
 * @param identity the caller as Amazon MWAA names them, {@code user/ana}, or {@code null} for the admin
 * @param roles the default roles they are allowed
 * @param defaultRoles every default role, those not in {@code roles} being taken from the user at each sign-in
 */
public record AirflowUser(String identity, List<String> roles, List<String> defaultRoles) {

    /** The environment's admin. */
    public static final AirflowUser ADMIN = new AirflowUser(null, List.of(), List.of());
    private static final String ROOT = "root";
    /** What Airflow's column for it holds. */
    private static final int LONGEST_USERNAME = 512;

    /**
     * The user of the caller {@code identity}, {@code authorized} what IAM allows them, or null when it did not say.
     * The account's root user is the admin, unless a service control policy keeps one of the roles from them.
     */
    public static AirflowUser of(String identity, AuthorizedValues authorized) {
        if (authorized == null || ROOT.equals(identity) && authorized.allowed().size() == authorized.all().size()) {
            return ADMIN;
        }
        return new AirflowUser(identity, authorized.allowed(), authorized.all());
    }

    public boolean isAdmin() {
        return identity == null;
    }

    /** The caller's own name, without the role or path before it, which can be longer than Airflow takes. */
    String name() {
        return identity.substring(identity.lastIndexOf('/') + 1);
    }

    /**
     * The Airflow username: Airflow's API takes no slash in one, and no name in IAM holds a colon. An identity too long
     * for Airflow, as one with a long path is, is named by its digest and the caller's own name.
     */
    public String username() {
        if (isAdmin()) {
            return MwaaEnvironmentManager.AIRFLOW_ADMIN_USER;
        }
        return identity.length() <= LONGEST_USERNAME ? identity.replace('/', ':')
                : Digests.sha256Hex(identity) + ":" + name();
    }
}
