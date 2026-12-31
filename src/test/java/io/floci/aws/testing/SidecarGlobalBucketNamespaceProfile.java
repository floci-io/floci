package io.floci.aws.testing;

import java.util.HashMap;
import java.util.Map;

/**
 * {@link SidecarContainersProfile}'s namespace and port with S3 authentication on and bucket names shared by all
 * accounts, for a container-backed class whose role reads a bucket another account owns.
 *
 * <p>The overrides, on top of the sidecar settings, and who relies on them:
 * <ul>
 *   <li>{@code floci.services.s3.global-bucket-namespace=true} lets a role of one account find a bucket another
 *   account owns. {@code RedshiftSpectrumRoleChainDockerNightlyIntegrationTest} relies on it.</li>
 *   <li>{@code floci.services.s3.enforce-auth=true} makes floci-duck's requests present the role's signed session.
 *   The same class relies on it.</li>
 * </ul>
 *
 * <p>These are not on {@link SidecarServiceSettingsProfile}, because
 * {@code S3SelectDuckAuthEnforcedDockerNightlyIntegrationTest} there creates one bucket name in two accounts, which
 * the shared namespace refuses.
 */
public class SidecarGlobalBucketNamespaceProfile extends SidecarContainersProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        Map<String, String> overrides = new HashMap<>(containerOverrides());
        overrides.put("floci.services.s3.enforce-auth", "true");
        overrides.put("floci.services.s3.global-bucket-namespace", "true");
        return overrides;
    }
}
