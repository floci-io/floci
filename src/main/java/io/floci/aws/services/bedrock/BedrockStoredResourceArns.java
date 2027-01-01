package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * IAM's lookup of the tags Amazon Bedrock holds on a guardrail, an application inference profile or a batch
 * inference job, of the inference target a Bedrock Runtime request names, of the inference profile a
 * GetInferenceProfile request names, and of what an inference profile's record holds, for the {@code bedrock}
 * namespace.
 */
@ApplicationScoped
public class BedrockStoredResourceArns implements StoredResourceArns {

    private static final String NAMESPACE = "bedrock";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final BedrockService bedrock;
    private final ModelInvocationJobStore jobs;
    private final RegionResolver regionResolver;

    @Inject
    public BedrockStoredResourceArns(BedrockService bedrock, ModelInvocationJobStore jobs,
                                     RegionResolver regionResolver) {
        this.bedrock = bedrock;
        this.jobs = jobs;
        this.regionResolver = regionResolver;
    }

    @Override
    public String namespace() {
        return NAMESPACE;
    }

    /** A request names what it acts on by its id or its ARN: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The inference target a Bedrock Runtime request's {@code modelId} names, by its id or its ARN: an inference
     * profile Floci holds, or the model the runtime invokes; the inference profile a GetInferenceProfile request's
     * {@code inferenceProfileIdentifier} names, by its id or its ARN: the one Floci holds, an ARN of none it holds as
     * given, none for an id of none; empty for another member.
     */
    @Override
    public List<String> through(String member, String value, String region) {
        return switch (member) {
            case "modelId" -> bedrock.inferenceTargetArns(value, region);
            case "inferenceProfileIdentifier" -> bedrock.namedProfileArns(value, region);
            default -> List.of();
        };
    }

    /**
     * Each value the inference profile whose ARN is {@code arn} records in each member, as GetInferenceProfile answers
     * it and botocore names its members, a structure's member after the structure's, each element of a list read in
     * its place ({@code models.modelArn}: the ARN of each model the profile lists); none for an ARN of no profile
     * Floci holds in the ARN's Region, a member it records nothing in left out.
     */
    @Override
    public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
        if (!AwsArnUtils.isArnFor(arn, NAMESPACE) || AwsArnUtils.parse(arn).region().isBlank()) {
            return Map.of();
        }
        return bedrock.heldProfile(arn, AwsArnUtils.parse(arn).region()).map(profile -> {
            JsonNode record = BedrockController.inferenceProfileNode(MAPPER, profile);
            Map<String, List<String>> found = new LinkedHashMap<>();
            for (String member : members) {
                List<String> values = valuesAt(record, member);
                if (!values.isEmpty()) {
                    found.put(member, values);
                }
            }
            return found;
        }).orElse(Map.of());
    }

    /** The texts a record holds at a member path, each element of a list read in its place. */
    private static List<String> valuesAt(JsonNode record, String path) {
        List<JsonNode> held = List.of(record);
        for (String member : path.split("\\.")) {
            List<JsonNode> next = new ArrayList<>();
            for (JsonNode node : held) {
                JsonNode value = node.path(member);
                if (value.isArray()) {
                    value.forEach(next::add);
                } else if (!value.isMissingNode()) {
                    next.add(value);
                }
            }
            held = next;
        }
        return held.stream().filter(JsonNode::isString).map(JsonNode::asString).toList();
    }

    /**
     * The tags of the guardrail, application inference profile or batch inference job whose ARN is {@code arn}, in the
     * request's account, where the tag handlers read: an ARN of another account names none, and neither does one of a type Floci holds
     * no tags on. The resource is read in place and matched on the whole ARN it records.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, NAMESPACE)) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = regionResolver.getAccountId();
        if (!parsed.accountId().equals(account) || parsed.region().isBlank()) {
            return Map.of();
        }
        return StoredResourceArns.withEmptyValues(ModelInvocationJobStore.isJobArn(arn)
                ? jobs.tagsInAccount(account, arn) : bedrock.tagsInAccount(account, arn));
    }
}
