package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.TagHandler;
import io.floci.aws.core.common.TaggingApiOnly;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;

/**
 * The tags of a guardrail, an application inference profile or a batch inference job, which Bedrock's own tag
 * operations and Resource Groups Tagging API writes (#6235) both reach here.
 *
 * <p>A separate {@link TaggingApiOnly} bean because Bedrock tags through its own
 * {@code TagResource} action: a default-qualified handler would also serve guardrails on
 * {@code /tags/{arn}}, which AWS does not define.
 */
@ApplicationScoped
@TaggingApiOnly
public class BedrockTagHandler implements TagHandler {

    private final BedrockService bedrockService;
    private final ModelInvocationJobStore jobs;

    @Inject
    public BedrockTagHandler(BedrockService bedrockService, ModelInvocationJobStore jobs) {
        this.bedrockService = bedrockService;
        this.jobs = jobs;
    }

    @Override
    public String serviceKey() {
        return "bedrock";
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        return ModelInvocationJobStore.isJobArn(arn) ? jobs.tags(arn, region) : bedrockService.listTags(arn, region);
    }

    @Override
    public void tagResource(String region, String arn, Map<String, String> tags) {
        if (ModelInvocationJobStore.isJobArn(arn)) {
            jobs.tag(arn, tags, region);
        } else {
            bedrockService.tagResource(arn, tags, region);
        }
    }

    @Override
    public void untagResource(String region, String arn, List<String> tagKeys) {
        if (ModelInvocationJobStore.isJobArn(arn)) {
            jobs.untag(arn, tagKeys, region);
        } else {
            bedrockService.untagResource(arn, tagKeys, region);
        }
    }
}
