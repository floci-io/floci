package io.floci.aws.services.detective;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.TagHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

/** The tags of behavior graphs, the only Detective resource that takes them. */
@ApplicationScoped
public class DetectiveTagHandler implements TagHandler {

    private final DetectiveService service;
    private final ObjectMapper objectMapper;

    @Inject
    public DetectiveTagHandler(DetectiveService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    @Override
    public String serviceKey() {
        return "detective";
    }

    @Override
    public String tagsBodyKey() {
        return "Tags";
    }

    @Override
    public boolean strictTagValidation() {
        return true;
    }

    @Override
    public void checkTagRequest(String arn, JsonNode request) {
        if (!(request instanceof ObjectNode body)) {
            throw new AwsException("SerializationException", "The request body must be a JSON object.", 400);
        }
        DetectiveService.rejectReservedKeys(body.path("Tags"));
        DetectiveRequestShapes.check("TagResource", body.deepCopy().put("ResourceArn", arn));
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        DetectiveRequestShapes.check("ListTagsForResource", resource(arn));
        return service.listTags(region, arn);
    }

    @Override
    public void tagResource(String region, String arn, Map<String, String> tags) {
        service.tagGraph(region, arn, tags);
    }

    @Override
    public void untagResource(String region, String arn, List<String> tagKeys) {
        ObjectNode request = resource(arn);
        tagKeys.forEach(request.putArray("TagKeys")::add);
        DetectiveRequestShapes.check("UntagResource", request);
        service.untagGraph(region, arn, tagKeys);
    }

    private ObjectNode resource(String arn) {
        return objectMapper.createObjectNode().put("ResourceArn", arn);
    }
}
