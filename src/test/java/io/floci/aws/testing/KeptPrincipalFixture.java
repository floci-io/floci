package io.floci.aws.testing;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.IamService;

import java.nio.file.Path;
import java.time.Clock;

/**
 * An IAM holding a role a resource policy names, for the tests that a policy keeps each role or user it names by unique
 * id: once the role is deleted the policy is shown and decided as that id, still after a role is created again under
 * its name, as the IAM User Guide says "the principal ID appears in resource-based policies because AWS can no longer
 * map it back to a valid ARN".
 */
public final class KeptPrincipalFixture {

    public static final String ACCOUNT = "000000000000";
    public static final String REGION = "us-east-1";
    public static final String ROLE_NAME = "reader";
    public static final String ROLE_ARN = "arn:aws:iam::" + ACCOUNT + ":role/" + ROLE_NAME;
    private static final String EMPTY_TRUST = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

    private final RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
    private final IamService iam;
    private final String roleId;

    public KeptPrincipalFixture(Path dir) {
        EmulatorConfig config = StorageFactories.config(dir, ACCOUNT);
        iam = new IamService(StorageFactories.open(config, "memory"), config, regionResolver, Clock.systemUTC());
        roleId = iam.createRole(ROLE_NAME, "/", EMPTY_TRUST, null, 3600, null).getRoleId();
    }

    public IamService iam() {
        return iam;
    }

    public RegionResolver regionResolver() {
        return regionResolver;
    }

    /** A policy allowing the role {@code action} on {@code resource}. */
    public static String policy(String action, String resource) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"" + ROLE_ARN
                + "\"},\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"}]}";
    }

    /**
     * Deletes the role and creates another under its name, and gives {@code policy} as it is shown since: naming the
     * deleted role by its unique id.
     */
    public String recreateRole(String policy) {
        iam.deleteRole(ROLE_NAME);
        iam.createRole(ROLE_NAME, "/", EMPTY_TRUST, null, 3600, null);
        return policy.replace(ROLE_ARN, roleId);
    }

    /** The unique id of the role the policy names, as a policy keeping it shows it once the role is deleted. */
    public String roleId() {
        return roleId;
    }
}
