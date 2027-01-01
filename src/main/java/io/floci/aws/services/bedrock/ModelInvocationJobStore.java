package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.bedrock.model.ModelInvocationJob;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * The batch inference jobs of each account, keyed by their ARN, which names the Region a job is in: a request finds
 * the jobs of its own Region only. Every change replaces the stored job by a changed copy, one change at a time, so a
 * tag call and the job's worker never lose each other's.
 */
@ApplicationScoped
public class ModelInvocationJobStore implements ResourceProvider {

    private static final String RESOURCE_TYPE_NAME = "model-invocation-job";
    private static final String RESOURCE_PREFIX = RESOURCE_TYPE_NAME + "/";
    private static final String RESOURCE_TYPE = "bedrock:" + RESOURCE_TYPE_NAME;

    private final AccountAwareStorageBackend<ModelInvocationJob> jobs;
    private final RegionResolver regionResolver;

    @Inject
    public ModelInvocationJobStore(StorageFactory storageFactory, RegionResolver regionResolver) {
        this(storageFactory.create("bedrock", "bedrock-model-invocation-jobs.json",
                new TypeReference<Map<String, ModelInvocationJob>>() {}), regionResolver);
    }

    ModelInvocationJobStore(AccountAwareStorageBackend<ModelInvocationJob> jobs, RegionResolver regionResolver) {
        this.jobs = jobs;
        this.regionResolver = regionResolver;
    }

    /** Whether {@code identifier} is the ARN of a batch inference job, held or not. */
    static boolean isJobArn(String identifier) {
        return AwsArnUtils.isArnFor(identifier, "bedrock", RESOURCE_TYPE_NAME);
    }

    String arn(String region, String jobId) {
        return regionResolver.buildArn("bedrock", region, regionResolver.getAccountId(), RESOURCE_PREFIX + jobId);
    }

    static String jobId(ModelInvocationJob job) {
        return AwsArnUtils.parse(job.getJobArn()).resource().substring(RESOURCE_PREFIX.length());
    }

    synchronized void add(ModelInvocationJob job) {
        jobs.put(job.getJobArn(), job);
    }

    /** The caller's job in the Region that {@code identifier} names, by its id or its ARN. */
    ModelInvocationJob get(String identifier, String region) {
        String arn = AwsArnUtils.isArn(identifier) ? identifier : arn(region, identifier);
        return jobs.get(arn).filter(job -> isIn(job, region)).orElseThrow(() -> new AwsException(
                "ResourceNotFoundException", "The model invocation job " + identifier + " was not found.", 404));
    }

    List<ModelInvocationJob> list(String region, Predicate<ModelInvocationJob> filter) {
        return jobs.scan(key -> true).stream().filter(job -> isIn(job, region)).filter(filter).toList();
    }

    /** Changes the job {@code account} holds under {@code arn}; empty, and nothing stored, when it holds none. */
    synchronized Optional<ModelInvocationJob> update(String account, String arn, Consumer<ModelInvocationJob> change) {
        return jobs.getForAccount(account, arn).map(held -> {
            ModelInvocationJob changed = held.copy();
            change.accept(changed);
            jobs.putForAccount(account, arn, changed);
            return changed;
        });
    }

    /** Changes every job of every account that {@code filter} selects. */
    synchronized void updateInEveryAccount(Predicate<ModelInvocationJob> filter, Consumer<ModelInvocationJob> change) {
        for (AccountAwareStorageBackend.AccountEntry<ModelInvocationJob> entry : jobs.scanAllAccountEntries(k -> true)) {
            if (filter.test(entry.value())) {
                ModelInvocationJob changed = entry.value().copy();
                change.accept(changed);
                jobs.putForAccount(entry.accountId(), entry.key(), changed);
            }
        }
    }

    // Tags

    Map<String, String> tags(String arn, String region) {
        return tagsOf(get(arn, region));
    }

    synchronized void tag(String arn, Map<String, String> tags, String region) {
        ModelInvocationJob job = get(arn, region);
        Map<String, String> merged = new HashMap<>(tagsOf(job));
        merged.putAll(tags);
        BedrockService.requireTagsWithinLimit(arn, merged);
        storeTags(job, merged);
    }

    synchronized void untag(String arn, List<String> tagKeys, String region) {
        ModelInvocationJob job = get(arn, region);
        Map<String, String> remaining = new HashMap<>(tagsOf(job));
        tagKeys.forEach(remaining::remove);
        storeTags(job, remaining);
    }

    /** The tags of the job whose ARN is {@code arn} in {@code account}; none when it holds no such job. */
    Map<String, String> tagsInAccount(String account, String arn) {
        return jobs.getForAccount(account, arn).map(ModelInvocationJobStore::tagsOf).orElse(Map.of());
    }

    private void storeTags(ModelInvocationJob job, Map<String, String> tags) {
        ModelInvocationJob changed = job.copy();
        changed.setTags(Map.copyOf(tags));
        jobs.put(job.getJobArn(), changed);
    }

    private static Map<String, String> tagsOf(ModelInvocationJob job) {
        return job.getTags() == null ? Map.of() : job.getTags();
    }

    private static boolean isIn(ModelInvocationJob job, String region) {
        return region.equals(AwsArnUtils.parse(job.getJobArn()).region());
    }

    // Resource discovery (Resource Groups Tagging API, Resource Explorer)

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (ModelInvocationJob job : jobs.scan(key -> true)) {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(job.getJobArn());
            resources.add(new ExplorerResource(job.getJobArn(), RESOURCE_TYPE, "bedrock", arn.region(),
                    arn.accountId(), job.getSubmitTime(), tagsOf(job)));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType(RESOURCE_TYPE, "bedrock", true));
    }
}
