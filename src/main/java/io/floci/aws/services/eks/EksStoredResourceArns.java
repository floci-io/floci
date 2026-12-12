package io.floci.aws.services.eks;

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
 * IAM's lookups of what EKS holds, for the {@code eks} namespace: the node group, add-on, Fargate profile or access
 * entry a request names by its cluster and its name or principal, whose ARN ends in an id EKS minted, which the
 * generated request-resource table asks EKS to find, what an access entry records, and the tags of what EKS holds.
 */
@ApplicationScoped
public class EksStoredResourceArns implements StoredResourceArns {

    private static final String NAMESPACE = "eks";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Map<String, String> COLLECTIONS = Map.of(
            "nodegroup", "node-groups",
            "addon", "addons",
            "fargateprofile", "fargate-profiles",
            "access-entry", "access-entries");

    private final EksService eks;
    private final RegionResolver regionResolver;

    @Inject
    public EksStoredResourceArns(EksService eks, RegionResolver regionResolver) {
        this.eks = eks;
        this.regionResolver = regionResolver;
    }

    @Override
    public String namespace() {
        return NAMESPACE;
    }

    /**
     * The ARN EKS holds the node group, add-on, Fargate profile or access entry under that {@code names}, its
     * cluster's name and its own name, or an access entry's IAM principal's ARN, in {@code region}, found as its
     * handlers find it. None for another type, which EKS does not hold, or when it holds no such resource.
     */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        String collection = COLLECTIONS.get(type);
        if (collection == null || names.size() != 2 || !region.equals(regionResolver.getRegion())) {
            return Optional.empty();
        }
        return eks.findResourceArn(names.get(0), collection, names.get(1))
                .filter(arn -> region.equals(AwsArnUtils.regionOrDefault(arn, null)));
    }

    /**
     * What the access entry whose ARN is {@code arn} records in each of {@code members}, as botocore names those
     * members of an {@code AccessEntry} and EKS answers them, the entry read once: each one's text, or each text of a
     * list ({@code kubernetesGroups}). None for an ARN EKS holds nothing under in the request's account
     * ({@link #heldAccount}), or of no access entry, and no member the entry records nothing in.
     */
    @Override
    public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
        return heldAccount(arn).flatMap(account -> eks.accessEntryInAccount(account, arn)).map(entry -> {
            JsonNode record = MAPPER.valueToTree(entry);
            Map<String, List<String>> found = new LinkedHashMap<>();
            for (String member : members) {
                List<String> values = texts(record.path(member));
                if (!values.isEmpty()) {
                    found.put(member, values);
                }
            }
            return found;
        }).orElse(Map.of());
    }

    /**
     * The request's account, where {@code arn} may name a resource EKS holds in it: an EKS ARN of that account with no
     * part left open ({@code *}), as the table gives an access entry or a Pod Identity association a request names by
     * no id, which names no resource EKS holds; empty for any other.
     */
    private Optional<String> heldAccount(String arn) {
        if (!AwsArnUtils.isArnFor(arn, NAMESPACE) || arn.indexOf('*') >= 0) {
            return Optional.empty();
        }
        String account = regionResolver.getAccountId();
        return AwsArnUtils.parse(arn).accountId().equals(account) ? Optional.of(account) : Optional.empty();
    }

    /** The text a node holds, or each text of an array it holds; none for anything else. */
    private static List<String> texts(JsonNode node) {
        if (node.isString()) {
            return List.of(node.asString());
        }
        List<String> texts = new ArrayList<>();
        if (node.isArray()) {
            for (JsonNode value : node) {
                if (value.isString()) {
                    texts.add(value.asString());
                }
            }
        }
        return List.copyOf(texts);
    }

    /**
     * The tags of the cluster, node group, Fargate profile, add-on, Pod Identity association or access entry whose ARN
     * is {@code arn}, in the request's account, where the tag handlers read: an ARN of another account names none. The
     * resource is read in place and matched on the whole ARN it records. A tag without a value reads as an empty one.
     * Tag calls give the resource a new map one at a time, so the read is of one whole set. An ARN with a part left
     * open ({@code *}) names no resource EKS holds ({@link #heldAccount}), so it is not looked up: finding an access
     * entry by its ARN walks its cluster's entries.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        Optional<String> account = heldAccount(arn);
        if (account.isEmpty() || AwsArnUtils.parse(arn).region().isBlank()) {
            return Map.of();
        }
        return StoredResourceArns.withEmptyValues(eks.tagsInAccount(account.get(), arn));
    }
}
