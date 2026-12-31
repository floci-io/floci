package io.floci.aws.services.transcribe;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.transcribe.model.TranscriptionJob;
import io.floci.aws.services.transcribe.model.TranscriptionJobSummary;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The transcription jobs of Amazon Transcribe, which are COMPLETED immediately without any transcription, and the tags
 * of its resources.
 *
 * @see <a href="https://docs.aws.amazon.com/transcribe/latest/APIReference/Welcome.html">Transcribe API</a>
 */
@ApplicationScoped
public class TranscribeService implements Resettable {

    private static final String JOB_RESOURCE = "transcription-job";
    private static final int MAX_TAGS_PER_RESOURCE = 50;
    private static final int MAX_TAG_KEY_LENGTH = 128;
    private static final int MAX_TAG_VALUE_LENGTH = 256;
    private static final String RESERVED_TAG_PREFIX = "aws:";

    private final RegionResolver regionResolver;
    private final VocabularyService vocabularies;

    // Transcription jobs are transient (async work deleted after processing).
    private final ConcurrentHashMap<String, TranscriptionJob> transcriptionJobs = new ConcurrentHashMap<>();
    private final Object tagLock = new Object();

    @Inject
    public TranscribeService(RegionResolver regionResolver, VocabularyService vocabularies) {
        this.regionResolver = regionResolver;
        this.vocabularies = vocabularies;
    }

    @Override
    public void clear() {
        transcriptionJobs.clear();
    }

    public TranscriptionJob startTranscriptionJob(String jobName, String mediaFileUri,
                                                  String languageCode, String mediaFormat) {
        return startTranscriptionJob(jobName, mediaFileUri, languageCode, mediaFormat, Map.of());
    }

    public TranscriptionJob startTranscriptionJob(String jobName, String mediaFileUri,
                                                  String languageCode, String mediaFormat,
                                                  Map<String, String> tags) {
        requireNonBlank(jobName, "TranscriptionJobName");
        requireNonBlank(mediaFileUri, "Media.MediaFileUri");
        validateTags(tags);
        String jobKey = jobKey(jobName);
        if (transcriptionJobs.containsKey(jobKey)) {
            throw new AwsException("ConflictException",
                    "The requested job name already exists. Use a different job name.", 400);
        }

        long now = Instant.now().getEpochSecond();
        TranscriptionJob job = new TranscriptionJob(
                jobName,
                "COMPLETED",
                languageCode != null ? languageCode : "en-US",
                mediaFormat != null ? mediaFormat : "mp4",
                48000,
                new TranscriptionJob.Media(mediaFileUri),
                new TranscriptionJob.Transcript("s3://floci-transcribe-output/" + jobName + ".json"),
                now, now, now, toTagList(tags));

        transcriptionJobs.put(jobKey, job);
        return job;
    }

    public TranscriptionJob getTranscriptionJob(String jobName) {
        requireNonBlank(jobName, "TranscriptionJobName");
        TranscriptionJob job = transcriptionJobs.get(jobKey(jobName));
        if (job == null) {
            throw jobNotFound();
        }
        return job;
    }

    public ListTranscriptionJobsResult listTranscriptionJobs(String statusFilter, String jobNameContains,
                                                             String nextToken, Integer maxResults) {
        int limit = maxResults != null ? Math.min(maxResults, 100) : 100;

        String currentPrefix = currentJobPrefix();
        List<TranscriptionJobSummary> filtered = transcriptionJobs.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(currentPrefix))
                .map(Map.Entry::getValue)
                .filter(j -> statusFilter == null || statusFilter.equals(j.transcriptionJobStatus()))
                .filter(j -> jobNameContains == null || j.transcriptionJobName().contains(jobNameContains))
                .sorted(Comparator.comparing(TranscriptionJob::transcriptionJobName))
                .map(TranscriptionJobSummary::from)
                .toList();

        int startIndex = transcriptionJobStartIndex(filtered, nextToken);
        int endIndex = Math.min(startIndex + limit, filtered.size());
        List<TranscriptionJobSummary> page = filtered.subList(startIndex, endIndex);
        String resultNextToken = endIndex < filtered.size()
                ? page.get(page.size() - 1).transcriptionJobName() : null;

        return new ListTranscriptionJobsResult(page, statusFilter, resultNextToken);
    }

    public void deleteTranscriptionJob(String jobName) {
        requireNonBlank(jobName, "TranscriptionJobName");
        if (transcriptionJobs.remove(jobKey(jobName)) == null) {
            throw jobNotFound();
        }
    }

    public Map<String, String> listTagsForResource(String resourceArn) {
        return readTags(resolveTaggable(resourceArn));
    }

    public void tagResource(String resourceArn, Map<String, String> tags) {
        requireNonBlank(resourceArn, "ResourceArn");
        if (tags == null || tags.isEmpty()) {
            throw SmithyValidationErrors.badRequest(SmithyValidationErrors.notNull("Tags"));
        }
        validateTags(tags);
        synchronized (tagLock) {
            Taggable taggable = resolveTaggable(resourceArn);
            Map<String, String> merged = readTags(taggable);
            merged.putAll(tags);
            requireWithinTagLimit(merged);
            writeTags(taggable, merged);
        }
    }

    public void untagResource(String resourceArn, List<String> tagKeys) {
        requireNonBlank(resourceArn, "ResourceArn");
        if (tagKeys == null || tagKeys.isEmpty()) {
            throw SmithyValidationErrors.badRequest(SmithyValidationErrors.notNull("TagKeys"));
        }
        synchronized (tagLock) {
            Taggable taggable = resolveTaggable(resourceArn);
            Map<String, String> remaining = readTags(taggable);
            tagKeys.forEach(remaining::remove);
            writeTags(taggable, remaining);
        }
    }

    /** The tags IAM reads for the resource an ARN names, in the ARN's own account and region. */
    Map<String, String> storedTags(String resourceArn) {
        return parseTaggable(resourceArn).map(this::readTags).orElse(Map.of());
    }

    private Taggable resolveTaggable(String resourceArn) {
        requireNonBlank(resourceArn, "ResourceArn");
        Taggable taggable = parseTaggable(resourceArn).orElseThrow(() -> new AwsException("BadRequestException",
                "The specified resource ARN isn't valid. Check the ARN and try your request again.", 400));
        boolean inScope = regionResolver.getRegion().equals(taggable.region())
                && regionResolver.getAccountId().equals(taggable.accountId());
        if (taggable.kind() == null) {
            if (!inScope || !transcriptionJobs.containsKey(jobKey(taggable.name()))) {
                throw jobNotFound();
            }
        } else if (!inScope) {
            throw VocabularyService.notFound(taggable.kind());
        } else {
            vocabularies.get(taggable.kind(), taggable.name());
        }
        return taggable;
    }

    private static AwsException jobNotFound() {
        return new AwsException("BadRequestException",
                "The requested job couldn't be found. Check the job name and try your request again.", 400);
    }

    private Optional<Taggable> parseTaggable(String resourceArn) {
        if (!AwsArnUtils.isArnFor(resourceArn, "transcribe")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
        int separator = arn.resource().indexOf('/');
        if (separator <= 0 || separator == arn.resource().length() - 1
                || !arn.partition().equals(AwsRegions.partitionFor(arn.region()))) {
            return Optional.empty();
        }
        String type = arn.resource().substring(0, separator);
        VocabularyKind kind = VocabularyKind.ofResourceType(type).orElse(null);
        if (kind == null && !JOB_RESOURCE.equals(type)) {
            return Optional.empty();
        }
        return Optional.of(new Taggable(kind, arn.accountId(), arn.region(), arn.resource().substring(separator + 1)));
    }

    private Map<String, String> readTags(Taggable taggable) {
        if (taggable.kind() != null) {
            Map<String, String> held = vocabularies.storedTags(taggable.kind(), taggable.accountId(),
                    taggable.region(), taggable.name());
            return new LinkedHashMap<>(held);
        }
        Map<String, String> tags = new LinkedHashMap<>();
        TranscriptionJob job = transcriptionJobs.get(
                taggable.accountId() + "/" + taggable.region() + "/" + taggable.name());
        if (job != null && job.tags() != null) {
            job.tags().forEach(tag -> tags.put(tag.key(), tag.value()));
        }
        return tags;
    }

    private void writeTags(Taggable taggable, Map<String, String> tags) {
        if (taggable.kind() != null) {
            vocabularies.setTags(taggable.kind(), taggable.name(), tags);
            return;
        }
        transcriptionJobs.computeIfPresent(jobKey(taggable.name()),
                (ignored, job) -> job.withTags(toTagList(tags)));
    }

    static void validateTags(Map<String, String> tags) {
        if (tags == null) {
            return;
        }
        requireWithinTagLimit(tags);
        tags.forEach((key, value) -> {
            if (key.regionMatches(true, 0, RESERVED_TAG_PREFIX, 0, RESERVED_TAG_PREFIX.length())) {
                throw new AwsException("BadRequestException",
                        "Tag keys can't begin with the reserved prefix '" + RESERVED_TAG_PREFIX + "'.", 400);
            }
            if (key.length() > MAX_TAG_KEY_LENGTH) {
                throw SmithyValidationErrors.badRequest(
                        SmithyValidationErrors.lengthOutOfRange("Tags.Key", key, 1, MAX_TAG_KEY_LENGTH));
            }
            if (value.length() > MAX_TAG_VALUE_LENGTH) {
                throw SmithyValidationErrors.badRequest(
                        SmithyValidationErrors.lengthOutOfRange("Tags.Value", value, 0, MAX_TAG_VALUE_LENGTH));
            }
        });
    }

    private static void requireWithinTagLimit(Map<String, String> tags) {
        if (tags.size() > MAX_TAGS_PER_RESOURCE) {
            throw new AwsException("LimitExceededException",
                    "A resource can have at most " + MAX_TAGS_PER_RESOURCE + " tags.", 400);
        }
    }

    private List<TranscriptionJob.Tag> toTagList(Map<String, String> tags) {
        if (tags == null || tags.isEmpty()) {
            return null;
        }
        return tags.entrySet().stream()
                .map(entry -> new TranscriptionJob.Tag(entry.getKey(), entry.getValue()))
                .toList();
    }

    private String jobKey(String jobName) {
        return currentJobPrefix() + jobName;
    }

    private String currentJobPrefix() {
        return regionResolver.getAccountId() + "/" + regionResolver.getRegion() + "/";
    }

    private int transcriptionJobStartIndex(List<TranscriptionJobSummary> jobs, String nextToken) {
        if (nextToken == null) {
            return 0;
        }
        for (int index = 0; index < jobs.size(); index++) {
            if (jobs.get(index).transcriptionJobName().compareTo(nextToken) > 0) {
                return index;
            }
        }
        return jobs.size();
    }

    private void requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw SmithyValidationErrors.badRequest(
                    SmithyValidationErrors.notNull(fieldName));
        }
    }

    /** {@code kind} is null for a transcription job. */
    private record Taggable(VocabularyKind kind, String accountId, String region, String name) {}

    public record ListTranscriptionJobsResult(
            List<TranscriptionJobSummary> summaries, String status, String nextToken) {}
}
