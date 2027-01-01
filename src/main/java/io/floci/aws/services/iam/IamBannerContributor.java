package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.core.lifecycle.BannerContributor;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/**
 * Reports in the startup banner whether IAM policies are enforced. A mistyped flag name (issue #3931) silently
 * leaves enforcement off, and nothing else in the logs reveals that policies are not evaluated.
 */
@ApplicationScoped
public class IamBannerContributor implements BannerContributor {

    private final EmulatorConfig config;

    @Inject
    public IamBannerContributor(EmulatorConfig config) {
        this.config = config;
    }

    @Override
    public String bannerContributorName() {
        return "IAM enforcement";
    }

    @Override
    public int bannerOrder() {
        return 10;
    }

    @Override
    public List<String> bannerLines() {
        return List.of("IAM:       " + (config.services().iam().enforcementEnabled()
                ? "policy enforcement enabled"
                : "policy enforcement disabled (set FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true to enforce)"));
    }
}
