package io.floci.aws.services.transcribe;

import com.fasterxml.jackson.core.type.TypeReference;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.Resettable;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.transcribe.model.TranscriptionJob;
import io.floci.aws.services.transcribe.model.TranscriptionJobSummary;
import io.floci.aws.services.transcribe.model.VocabularyInfo;
import jakarta.annotation.PostConstruct;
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
 * Stub for Amazon Transcribe. Jobs transition to COMPLETED and vocabularies
 * to READY immediately. No real transcription is performed.
 *
 * @see <a href="https://docs.aws.amazon.com/transcribe/latest/APIReference/Welcome.html">Transcribe API</a>
 */
@ApplicationScoped
public class TranscribeService implements Resettable {

    private static final String JOB_RESOURCE = "transcription-job";
    private static final String VOCABULARY_RESOURCE = "vocabulary";
    private static final int MAX_TAGS_PER_RESOURCE = 50;
    private static final int MAX_TAG_KEY_LENGTH = 128;
    private static final int MAX_TAG_VALUE_LENGTH = 256;
    private static final String RESERVED_TAG_PREFIX = "aws:";

    private final StorageFactory storageFactory;
    private final RegionResolver regionResolver;

    // Transcription jobs are transient (async work deleted after processing); vocabularies are durable.
    private final ConcurrentHashMap<String, TranscriptionJob> transcriptionJobs = new ConcurrentHashMap<>();
    private AccountAwareStorageBackend<VocabularyInfo> vocabularies;
    private final Object tagLock = new Object();

    @Inject
    public TranscribeService(StorageFactory storageFactory, RegionResolver regionResolver) {
        this.storageFactory = storageFactory;
        this.regionResolver = regionResolver;
    }

    TranscribeService(StorageFactory storageFactory) {
        this(storageFactory, new RegionResolver("us-east-1", "000000000000")); // partition-literal: test-shaped constructor default
    }

    @PostConstruct
    void initializeStorage() {
        if (storageFactory == null) {
            vocabularies = AccountAwareStorageBackend.inMemory(regionResolver.getDefaultAccountId());
            return;
        }
        this.vocabularies = storageFactory.create("transcribe",
                "transcribe-vocabularies.json", new TypeReference<Map<String, VocabularyInfo>>() {});
    }

    public void clear() {
        transcriptionJobs.clear();
        if (vocabularies != null) {
            vocabularies.clear();
        }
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
            throw new AwsException("NotFoundException",
                    "The requested job couldn't be found. Check the job name and try your request again.", 400);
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
            throw new AwsException("BadRequestException",
                    "The requested job couldn't be found. Check the job name and try your request again.", 400);
        }
    }

    public VocabularyInfo createVocabulary(String vocabularyName, String languageCode) {
        return createVocabulary(vocabularyName, languageCode, Map.of());
    }

    public VocabularyInfo createVocabulary(String vocabularyName, String languageCode,
                                           Map<String, String> tags) {
        requireNonBlank(vocabularyName, "VocabularyName");
        requireNonBlank(languageCode, "LanguageCode");
        validateTags(tags);
        if (getStoredVocabulary(vocabularyName).isPresent()) {
            throw new AwsException("ConflictException",
                    "The requested vocabulary name already exists. Use a different vocabulary name.", 400);
        }

        VocabularyInfo vocab = new VocabularyInfo(vocabularyName, languageCode, "READY",
                Instant.now().getEpochSecond(), tags == null || tags.isEmpty() ? null : new LinkedHashMap<>(tags));
        synchronized (tagLock) {
            vocabularies.putForAccount(regionResolver.getAccountId(), vocabularyKey(vocabularyName), vocab);
        }
        return vocab.withTags(null);
    }

    public VocabularyInfo getVocabulary(String vocabularyName) {
        requireNonBlank(vocabularyName, "VocabularyName");
        VocabularyInfo vocab = getStoredVocabulary(vocabularyName).orElse(null);
        if (vocab == null) {
            throw new AwsException("NotFoundException",
                    "The requested vocabulary couldn't be found. Check the vocabulary name and try your request again.",
                    400);
        }
        return vocab.withTags(null);
    }

    public ListVocabulariesResult listVocabularies(String stateEquals, String nameContains,
                                                   String nextToken, Integer maxResults) {
        int limit = maxResults != null ? Math.min(maxResults, 100) : 100;

        migrateDefaultScopeVocabularies();

        String currentPrefix = currentVocabularyPrefix();
        List<VocabularyInfo> filtered = vocabularies.scanForAccount(regionResolver.getAccountId(),
                        key -> key.startsWith(currentPrefix))
                .stream()
                .filter(v -> stateEquals == null || stateEquals.equals(v.vocabularyState()))
                .filter(v -> nameContains == null || v.vocabularyName().contains(nameContains))
                .sorted(Comparator.comparing(VocabularyInfo::vocabularyName))
                .map(vocabulary -> vocabulary.withTags(null))
                .toList();

        int startIndex = vocabularyStartIndex(filtered, nextToken);
        int endIndex = Math.min(startIndex + limit, filtered.size());
        List<VocabularyInfo> page = filtered.subList(startIndex, endIndex);
        String resultNextToken = endIndex < filtered.size()
                ? page.get(page.size() - 1).vocabularyName() : null;

        return new ListVocabulariesResult(page, stateEquals, resultNextToken);
    }

    public void deleteVocabulary(String vocabularyName) {
        requireNonBlank(vocabularyName, "VocabularyName");
        if (getStoredVocabulary(vocabularyName).isEmpty()) {
            throw new AwsException("NotFoundException",
                    "The requested vocabulary couldn't be found. Check the vocabulary name and try your request again.",
                    400);
        }
        synchronized (tagLock) {
            vocabularies.deleteForAccount(regionResolver.getAccountId(), vocabularyKey(vocabularyName));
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
        boolean exists = inScope && switch (taggable.type()) {
            case JOB_RESOURCE -> transcriptionJobs.containsKey(jobKey(taggable.name()));
            case VOCABULARY_RESOURCE -> getStoredVocabulary(taggable.name()).isPresent();
            default -> false;
        };
        if (!exists) {
            throw new AwsException("NotFoundException",
                    "The requested resource couldn't be found. Check the resource ARN and try your request again.",
                    400);
        }
        return taggable;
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
        return Optional.of(new Taggable(arn.resource().substring(0, separator), arn.accountId(), arn.region(),
                arn.resource().substring(separator + 1)));
    }

    private Map<String, String> readTags(Taggable taggable) {
        Map<String, String> tags = new LinkedHashMap<>();
        String scopedName = taggable.region() + "/" + taggable.name();
        if (JOB_RESOURCE.equals(taggable.type())) {
            TranscriptionJob job = transcriptionJobs.get(taggable.accountId() + "/" + scopedName);
            if (job != null && job.tags() != null) {
                job.tags().forEach(tag -> tags.put(tag.key(), tag.value()));
            }
        } else if (VOCABULARY_RESOURCE.equals(taggable.type())) {
            vocabularies.getForAccount(taggable.accountId(), scopedName)
                    .map(VocabularyInfo::tags)
                    .ifPresent(tags::putAll);
        }
        return tags;
    }

    private void writeTags(Taggable taggable, Map<String, String> tags) {
        if (JOB_RESOURCE.equals(taggable.type())) {
            transcriptionJobs.computeIfPresent(jobKey(taggable.name()),
                    (ignored, job) -> job.withTags(toTagList(tags)));
            return;
        }
        String key = vocabularyKey(taggable.name());
        vocabularies.getForAccount(regionResolver.getAccountId(), key).ifPresent(vocabulary ->
                vocabularies.putForAccount(regionResolver.getAccountId(), key,
                        vocabulary.withTags(tags.isEmpty() ? null : tags)));
    }

    private void validateTags(Map<String, String> tags) {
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

    private void requireWithinTagLimit(Map<String, String> tags) {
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

    private String vocabularyKey(String vocabularyName) {
        return regionResolver.getRegion() + "/" + vocabularyName;
    }

    private String currentJobPrefix() {
        return regionResolver.getAccountId() + "/" + regionResolver.getRegion() + "/";
    }

    private String currentVocabularyPrefix() {
        return regionResolver.getRegion() + "/";
    }

    private Optional<VocabularyInfo> getStoredVocabulary(String vocabularyName) {
        String accountId = regionResolver.getAccountId();
        String region = regionResolver.getRegion();
        boolean isDefaultScope = regionResolver.getDefaultAccountId().equals(accountId)
                && regionResolver.getDefaultRegion().equals(region);
        return vocabularies.getForAccountMigratingLegacyKeys(
                accountId,
                region + "/" + vocabularyName,
                List.of(vocabularyName),
                ignored -> true,
                isDefaultScope);
    }

    private void migrateDefaultScopeVocabularies() {
        boolean isDefaultAccount = regionResolver.getDefaultAccountId().equals(regionResolver.getAccountId());
        if (isDefaultAccount && regionResolver.getDefaultRegion().equals(regionResolver.getRegion())) {
            vocabularies.scanUnscopedLegacy(ignored -> true).stream()
                    .map(VocabularyInfo::vocabularyName)
                    .forEach(this::getStoredVocabulary);
        }
        vocabularies.keysForAccount(regionResolver.getAccountId()).stream()
                .filter(key -> !key.contains("/"))
                .forEach(this::getStoredVocabulary);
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

    private int vocabularyStartIndex(List<VocabularyInfo> vocabularyList, String nextToken) {
        if (nextToken == null) {
            return 0;
        }
        for (int index = 0; index < vocabularyList.size(); index++) {
            if (vocabularyList.get(index).vocabularyName().compareTo(nextToken) > 0) {
                return index;
            }
        }
        return vocabularyList.size();
    }

    private void requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw SmithyValidationErrors.badRequest(
                    SmithyValidationErrors.notNull(fieldName));
        }
    }

    private record Taggable(String type, String accountId, String region, String name) {}

    public record ListTranscriptionJobsResult(
            List<TranscriptionJobSummary> summaries, String status, String nextToken) {}

    public record ListVocabulariesResult(
            List<VocabularyInfo> vocabularies, String status, String nextToken) {}
}
