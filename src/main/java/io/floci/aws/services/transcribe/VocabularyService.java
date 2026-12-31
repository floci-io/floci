package io.floci.aws.services.transcribe;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.s3.S3HttpUrl;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.ServiceFiles;
import io.floci.aws.services.transcribe.model.VocabularyInfo;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * The custom vocabularies, medical vocabularies and vocabulary filters of Amazon Transcribe. A vocabulary is processed
 * by the time its request is answered, so the {@code PENDING} AWS answers it with is over at once.
 */
@ApplicationScoped
public class VocabularyService {

    private static final Logger LOG = Logger.getLogger(VocabularyService.class);
    private static final String BAD_REQUEST = "BadRequestException";
    private static final String READY = "READY";
    private static final String FAILED = "FAILED";
    private static final int DEFAULT_PAGE_SIZE = 5;
    private static final int MAX_OF_A_KIND = 100;
    private static final int MAX_FILE_BYTES = 50 * 1024;
    /** "Temporary URIs for service-managed Amazon S3 buckets are only valid for 15 minutes" (API Reference). */
    private static final int LINK_EXPIRY_SECONDS = 900;

    private final Map<VocabularyKind, AccountAwareStorageBackend<VocabularyInfo>> stores =
            new EnumMap<>(VocabularyKind.class);
    private final RegionResolver regionResolver;
    private final S3Service s3Service;
    private final ServiceFiles files;
    private final Clock clock;
    private final String hostnameSuffix;

    /** The terms of a request: in the request itself, or in the file {@code fileUri} names. */
    record Terms(List<String> terms, String fileUri, String dataAccessRoleArn, VocabularyInfo.Encryption encryption) {
    }

    @Inject
    public VocabularyService(StorageFactory storageFactory, RegionResolver regionResolver, S3Service s3Service,
                             ServiceFiles files, Clock clock, EmulatorConfig config) {
        for (VocabularyKind kind : VocabularyKind.values()) {
            stores.put(kind, storageFactory.create("transcribe", kind.store() + ".json",
                    new TypeReference<Map<String, VocabularyInfo>>() {}));
        }
        this.regionResolver = regionResolver;
        this.s3Service = s3Service;
        this.files = files;
        this.clock = clock;
        this.hostnameSuffix = config.hostname().orElse(EmbeddedDnsServer.DEFAULT_SUFFIX);
    }

    VocabularyInfo create(VocabularyKind kind, String name, String languageCode, Terms terms,
                          Map<String, String> tags) {
        TranscribeService.validateTags(tags);
        requireOneSource(kind, terms);
        if (find(kind, name).isPresent()) {
            throw conflict(kind);
        }
        VocabularyInfo created = processed(kind, name, languageCode, terms, tags.isEmpty() ? null : tags);
        synchronized (this) {
            if (find(kind, name).isPresent()) {
                throw conflict(kind);
            }
            if (inScope(kind, stored -> true).size() >= MAX_OF_A_KIND) {
                throw new AwsException("LimitExceededException", "An account can have at most " + MAX_OF_A_KIND
                        + " custom " + (kind == VocabularyKind.FILTER ? "vocabulary filters" : "vocabularies") + ".",
                        400);
            }
            put(kind, created);
        }
        LOG.infov("Created {0} {1}", kind.resourceType(), name);
        return created;
    }

    /** Replaces the terms, and the language unless {@code languageCode} is null; the tags stay. */
    VocabularyInfo update(VocabularyKind kind, String name, String languageCode, Terms terms) {
        get(kind, name);
        requireOneSource(kind, terms);
        VocabularyInfo processed = processed(kind, name, languageCode, terms, null);
        synchronized (this) {
            VocabularyInfo updated = processed.replacing(get(kind, name));
            put(kind, updated);
            return updated;
        }
    }

    VocabularyInfo get(VocabularyKind kind, String name) {
        return find(kind, name).orElseThrow(() -> notFound(kind));
    }

    /** Deletes it, if there is one: AWS answers the same when there is none. */
    synchronized void delete(VocabularyKind kind, String name) {
        if (find(kind, name).isPresent()) {
            stores.get(kind).deleteForAccount(regionResolver.getAccountId(), key(name));
            files.delete(kind.files(), regionResolver.getAccountId(), regionResolver.getRegion(), name + "/");
        }
    }

    PaginatedResult<VocabularyInfo> list(VocabularyKind kind, String state, String nameContains, Integer maxResults,
                                         String nextToken) {
        String contained = nameContains == null ? "" : nameContains.toLowerCase(Locale.ROOT);
        List<VocabularyInfo> found = inScope(kind, vocabulary ->
                (state == null || state.equals(vocabulary.vocabularyState()))
                        && vocabulary.vocabularyName().toLowerCase(Locale.ROOT).contains(contained));
        String scope = String.join(":", kind.store(), regionResolver.getAccountId(), regionResolver.getRegion(),
                state == null ? "" : state, contained);
        return Pagination.paginate(found, VocabularyInfo::vocabularyName,
                maxResults == null ? DEFAULT_PAGE_SIZE : maxResults, nextToken, scope,
                token -> new AwsException(BAD_REQUEST, "The NextToken is not one this request returned.", 400));
    }

    /** A presigned URL of its file, empty when Transcribe did not accept it or it was stored without its text. */
    synchronized Optional<String> downloadUri(VocabularyKind kind, String name) {
        VocabularyInfo vocabulary = get(kind, name);
        if (vocabulary.content() == null || FAILED.equals(vocabulary.vocabularyState())) {
            return Optional.empty();
        }
        return Optional.of(files.link(kind.files(), regionResolver.getAccountId(), regionResolver.getRegion(),
                name + "/" + name + ".txt", vocabulary.content().getBytes(StandardCharsets.UTF_8),
                "text/plain; charset=utf-8", LINK_EXPIRY_SECONDS, "InternalFailureException"));
    }

    synchronized void setTags(VocabularyKind kind, String name, Map<String, String> tags) {
        put(kind, get(kind, name).withTags(tags.isEmpty() ? null : tags));
    }

    /** The tags of the vocabulary of this name in the account and Region given, empty when there is none. */
    Map<String, String> storedTags(VocabularyKind kind, String account, String region, String name) {
        return stores.get(kind).getForAccount(account, region + "/" + name).map(VocabularyInfo::tags)
                .orElse(Map.of());
    }

    static AwsException notFound(VocabularyKind kind) {
        return new AwsException(BAD_REQUEST, "The requested " + kind.noun() + " couldn't be found. Check the "
                + kind.noun() + " name and try your request again.", 400);
    }

    private static AwsException conflict(VocabularyKind kind) {
        return new AwsException("ConflictException", "The requested " + kind.noun()
                + " name already exists. Use a different " + kind.noun() + " name.", 400);
    }

    private static void requireOneSource(VocabularyKind kind, Terms terms) {
        if (terms.terms() == null && terms.fileUri() == null) {
            throw new AwsException(BAD_REQUEST, "Either " + kind.termsMember() + " or " + kind.fileMember()
                    + " field should be provided.", 400);
        }
        if (terms.terms() != null && terms.fileUri() != null) {
            throw new AwsException(BAD_REQUEST, "Only one of " + kind.termsMember() + " and " + kind.fileMember()
                    + " can be provided.", 400);
        }
    }

    /** Reads and checks the terms. A filter has no state to report a refused file in, so its request is refused. */
    private VocabularyInfo processed(VocabularyKind kind, String name, String languageCode, Terms terms,
                                     Map<String, String> tags) {
        byte[] file = terms.fileUri() == null ? written(kind, terms.terms()) : read(terms.fileUri());
        if (file.length > MAX_FILE_BYTES) {
            throw new AwsException("LimitExceededException", "A custom " + kind.noun() + " can have at most "
                    + MAX_FILE_BYTES + " bytes.", 400);
        }
        String content = null;
        String refusal;
        try {
            content = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(file)).toString();
            refusal = (kind == VocabularyKind.FILTER ? VocabularyText.filterRefusal(content)
                    : VocabularyText.refusal(content, kind == VocabularyKind.MEDICAL)).orElse(null);
        } catch (CharacterCodingException e) {
            LOG.debugv("The file of {0} {1} is not UTF-8: {2}", kind.resourceType(), name, e.getMessage());
            refusal = "The file is not in UTF-8.";
        }
        if (refusal != null && kind == VocabularyKind.FILTER) {
            throw new AwsException(BAD_REQUEST, refusal, 400);
        }
        return new VocabularyInfo(name, languageCode, refusal == null ? READY : FAILED,
                EpochSeconds.fromInstant(clock.instant()), tags, content, refusal, terms.dataAccessRoleArn(),
                terms.encryption());
    }

    private static byte[] written(VocabularyKind kind, List<String> terms) {
        String text = kind == VocabularyKind.FILTER ? String.join("\n", terms) + "\n" : VocabularyText.table(terms);
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private byte[] read(String uri) {
        S3Uri object;
        try {
            object = uri.startsWith("s3://") ? S3Uri.parse(uri) : decoded(S3HttpUrl.parse(uri, hostnameSuffix));
        } catch (IllegalArgumentException e) {
            LOG.debugv("Not the URI of an S3 object: {0}", e.getMessage());
            throw noObject();
        }
        if (!s3Service.ownsBucket(object.bucket())) {
            throw noObject();
        }
        String bucketRegion = s3Service.findBucketRegion(object.bucket()).orElseThrow(VocabularyService::noObject);
        if (!bucketRegion.equals(regionResolver.getRegion())) {
            throw new AwsException(BAD_REQUEST, "The bucket of the file must be in the Region of the request, "
                    + regionResolver.getRegion() + ", but is in " + bucketRegion + ".", 400);
        }
        try {
            return s3Service.getObject(object.bucket(), object.key()).getData();
        } catch (AwsException e) {
            LOG.debugv("Could not read {0}/{1}: {2}", object.bucket(), object.key(), e.getMessage());
            throw noObject();
        }
    }

    /** The key of a URL is percent-encoded, and a plus sign in it is a plus sign. */
    private static S3Uri decoded(S3Uri object) {
        return new S3Uri(object.bucket(),
                URLDecoder.decode(object.key().replace("+", "%2B"), StandardCharsets.UTF_8));
    }

    private static AwsException noObject() {
        return new AwsException(BAD_REQUEST, "The URI that you provided doesn't point to an S3 object. Make sure that"
                + " the object exists and try your request again.", 400);
    }

    private void put(VocabularyKind kind, VocabularyInfo vocabulary) {
        stores.get(kind).putForAccount(regionResolver.getAccountId(), key(vocabulary.vocabularyName()), vocabulary);
    }

    private String key(String name) {
        return regionResolver.getRegion() + "/" + name;
    }

    private List<VocabularyInfo> inScope(VocabularyKind kind, Predicate<VocabularyInfo> wanted) {
        if (kind == VocabularyKind.VOCABULARY) {
            migrateLegacyKeys();
        }
        return stores.get(kind).scanForAccount(regionResolver.getAccountId(), stored -> stored.startsWith(key("")))
                .stream().filter(wanted).sorted(Comparator.comparing(VocabularyInfo::vocabularyName)).toList();
    }

    /** Vocabularies were once stored under their name alone; medical ones and filters never were. */
    private Optional<VocabularyInfo> find(VocabularyKind kind, String name) {
        AccountAwareStorageBackend<VocabularyInfo> store = stores.get(kind);
        String account = regionResolver.getAccountId();
        return kind == VocabularyKind.VOCABULARY
                ? store.getForAccountMigratingLegacyKeys(account, key(name), List.of(name), ignored -> true,
                        isDefaultScope())
                : store.getForAccount(account, key(name));
    }

    private void migrateLegacyKeys() {
        AccountAwareStorageBackend<VocabularyInfo> store = stores.get(VocabularyKind.VOCABULARY);
        if (isDefaultScope()) {
            store.scanUnscopedLegacy(ignored -> true)
                    .forEach(vocabulary -> find(VocabularyKind.VOCABULARY, vocabulary.vocabularyName()));
        }
        store.keysForAccount(regionResolver.getAccountId()).stream().filter(stored -> !stored.contains("/"))
                .forEach(name -> find(VocabularyKind.VOCABULARY, name));
    }

    private boolean isDefaultScope() {
        return regionResolver.getDefaultAccountId().equals(regionResolver.getAccountId())
                && regionResolver.getDefaultRegion().equals(regionResolver.getRegion());
    }
}
