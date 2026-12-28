package io.floci.aws.services.accessanalyzer;

import io.floci.aws.core.common.TagHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;

/** Serves {@code /tags/{resourceArn}} for analyzers, the one Access Analyzer resource that takes tags. */
@ApplicationScoped
public class AccessAnalyzerTagHandler implements TagHandler {

    private final AccessAnalyzerService service;

    @Inject
    public AccessAnalyzerTagHandler(AccessAnalyzerService service) {
        this.service = service;
    }

    @Override
    public String serviceKey() {
        return "access-analyzer";
    }

    @Override
    public int tagResourceSuccessStatus() {
        return 200;
    }

    @Override
    public int untagResourceSuccessStatus() {
        return 200;
    }

    @Override
    public boolean strictTagValidation() {
        return true;
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        return service.listTags(region, arn);
    }

    @Override
    public void tagResource(String region, String arn, Map<String, String> tags) {
        service.tagAnalyzer(region, arn, tags);
    }

    @Override
    public void untagResource(String region, String arn, List<String> tagKeys) {
        service.untagAnalyzer(region, arn, tagKeys);
    }
}
