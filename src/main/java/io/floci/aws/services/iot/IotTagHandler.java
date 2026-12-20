package io.floci.aws.services.iot;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.TagHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;

@ApplicationScoped
public class IotTagHandler implements TagHandler {

    private final IotService iotService;
    private final IotDomainConfigurationService domainConfigurationService;
    private final IotAuthorizerService authorizerService;
    private final IotPackageService packageService;

    @Inject
    public IotTagHandler(IotService iotService, IotDomainConfigurationService domainConfigurationService,
                         IotAuthorizerService authorizerService, IotPackageService packageService) {
        this.iotService = iotService;
        this.domainConfigurationService = domainConfigurationService;
        this.authorizerService = authorizerService;
        this.packageService = packageService;
    }

    @Override
    public String serviceKey() {
        return "iot";
    }

    @Override
    public boolean tagsBodyIsList() {
        return true;
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        if (isAuthorizer(arn)) {
            return authorizerService.listTagsForResource(arn);
        }
        if (IotPackageService.isPackageArn(arn)) {
            return packageService.listTagsForResource(arn);
        }
        return isDomainConfiguration(arn)
                ? domainConfigurationService.listTagsForResource(arn)
                : iotService.listTagsForResource(arn);
    }

    @Override
    public void tagResource(String region, String arn, Map<String, String> tags) {
        if (isAuthorizer(arn)) {
            authorizerService.tagResource(arn, tags);
        } else if (IotPackageService.isPackageArn(arn)) {
            packageService.tagResource(arn, tags);
        } else if (isDomainConfiguration(arn)) {
            domainConfigurationService.tagResource(arn, tags);
        } else {
            iotService.tagResource(arn, tags);
        }
    }

    @Override
    public void untagResource(String region, String arn, List<String> tagKeys) {
        if (isAuthorizer(arn)) {
            authorizerService.untagResource(arn, tagKeys);
        } else if (IotPackageService.isPackageArn(arn)) {
            packageService.untagResource(arn, tagKeys);
        } else if (isDomainConfiguration(arn)) {
            domainConfigurationService.untagResource(arn, tagKeys);
        } else {
            iotService.untagResource(arn, tagKeys);
        }
    }

    /** Domain configurations, authorizers and packages have their own services; every other IoT resource is tagged through IotService. */
    private static boolean isDomainConfiguration(String arn) {
        return arn != null && arn.contains(":domainconfiguration/");
    }

    private static boolean isAuthorizer(String arn) {
        return AwsArnUtils.isArn(arn) && AwsArnUtils.parse(arn).resource().startsWith("authorizer/");
    }
}
