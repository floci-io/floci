package io.floci.aws.services.amazonmq;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.TagHandler;
import io.floci.aws.core.common.V1Tags;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/** Amazon MQ's {@code CreateTags}, {@code DeleteTags} and {@code ListTags}, for its brokers and configurations. */
@ApplicationScoped
@V1Tags
public class AmazonMqTagHandler implements TagHandler {

    private final AmazonMqService brokers;
    private final AmazonMqConfigurationService configurations;

    @Inject
    public AmazonMqTagHandler(AmazonMqService brokers, AmazonMqConfigurationService configurations) {
        this.brokers = brokers;
        this.configurations = configurations;
    }

    @Override
    public String serviceKey() {
        return "mq";
    }

    @Override
    public void checkTagRequest(String arn, JsonNode request) {
        AmazonMqConfigurationController.tags(request);
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        return namesConfiguration(arn) ? configurations.tags(arn) : brokers.tags(arn);
    }

    @Override
    public void tagResource(String region, String arn, Map<String, String> tags) {
        changeTags(arn, current -> {
            Map<String, String> changed = new LinkedHashMap<>(current);
            changed.putAll(tags);
            return changed;
        });
    }

    @Override
    public void untagResource(String region, String arn, List<String> tagKeys) {
        if (tagKeys.isEmpty()) {
            throw AmazonMqErrors.badRequest("Specify at least one tag key.", "tagKeys");
        }
        changeTags(arn, current -> {
            Map<String, String> changed = new LinkedHashMap<>(current);
            tagKeys.forEach(changed::remove);
            return changed;
        });
    }

    private void changeTags(String arn, UnaryOperator<Map<String, String>> change) {
        if (namesConfiguration(arn)) {
            configurations.changeTags(arn, change);
        } else {
            brokers.changeTags(arn, change);
        }
    }

    private static boolean namesConfiguration(String arn) {
        return AwsArnUtils.parse(arn).resource().startsWith(AmazonMqConfigurationService.CONFIGURATION_RESOURCE);
    }
}
