package io.floci.aws.services.translate;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.s3.PreSignedUrlGenerator;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.translate.model.Terminology;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** The custom terminologies of Amazon Translate, with their tags. */
@ApplicationScoped
public class TerminologyService {

    private static final Logger LOG = Logger.getLogger(TerminologyService.class);
    private static final int DEFAULT_PAGE_SIZE = 100;
    private static final int MAX_TERMINOLOGIES = 100;
    private static final int MAX_TAGS = 50;
    private static final int MAX_PARSED = 8;
    private static final int MAX_FILE_BYTES = 10_485_760;
    /** AWS presigns a terminology's file for 30 minutes. */
    private static final int LOCATION_EXPIRY_SECONDS = 1800;
    private static final String MULTI_DIRECTIONAL = "MULTI";
    private static final String RESOURCE_PREFIX = "terminology/";
    private static final String RESOURCE_SUFFIX = "/LATEST";

    private final StorageBackend<String, Terminology> terminologies;
    private final RegionResolver regionResolver;
    private final S3Service s3Service;
    private final PreSignedUrlGenerator presignedUrls;
    private final Clock clock;
    private final String baseUrl;
    /** The files read last, by their terminology's ARN: a file can have 10 MB, and each translation needs its terms. */
    private final Map<String, Parsed> parsed = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Parsed> eldest) {
            return size() > MAX_PARSED;
        }
    });

    private record Parsed(Instant importedAt, Glossary glossary, Map<String, TerminologyMatcher> matchers) {
    }

    /** What an ImportTerminology request asks for. {@code file} is Base64 text. */
    record Import(String name, String description, String format, String directionality, String encryptionKeyId,
                  String file, Map<String, String> tags) {
    }

    @Inject
    public TerminologyService(StorageFactory storageFactory, RegionResolver regionResolver, S3Service s3Service,
                              PreSignedUrlGenerator presignedUrls, Clock clock, EmulatorConfig config) {
        this(storageFactory.create("translate", "translate-terminologies.json",
                        new TypeReference<Map<String, Terminology>>() {}),
                regionResolver, s3Service, presignedUrls, clock, config.effectiveBaseUrl());
    }

    TerminologyService(StorageBackend<String, Terminology> terminologies, RegionResolver regionResolver,
                       S3Service s3Service, PreSignedUrlGenerator presignedUrls, Clock clock, String baseUrl) {
        this.terminologies = terminologies;
        this.regionResolver = regionResolver;
        this.s3Service = s3Service;
        this.presignedUrls = presignedUrls;
        this.clock = clock;
        this.baseUrl = baseUrl;
    }

    /**
     * Creates the terminology, or replaces the terms of the one with this name. The tags of a replaced terminology
     * stay, and the request's are added to them.
     */
    synchronized Terminology importTerminology(Import request, String region) {
        byte[] file = decoded(request.file());
        Glossary glossary = Glossary.parse(request.format(), file, MULTI_DIRECTIONAL.equals(request.directionality()));
        String key = key(region, request.name());
        Terminology replaced = terminologies.get(key).orElse(null);
        if (replaced == null
                && terminologies.scan(stored -> stored.startsWith(key(region, ""))).size() >= MAX_TERMINOLOGIES) {
            throw new AwsException("LimitExceededException", "An account can have at most " + MAX_TERMINOLOGIES
                    + " terminologies in a Region.", 400);
        }
        Instant now = clock.instant();
        Terminology imported = new Terminology(request.name(),
                arn(request.name(), region), region, request.description(), request.format(),
                request.directionality(), request.encryptionKeyId(),
                request.file(), file.length, glossary.languages().getFirst(),
                List.copyOf(glossary.languages().subList(1, glossary.languages().size())), glossary.rows().size(),
                glossary.skipped(), replaced == null ? now : replaced.createdAt(), now,
                merged(replaced == null ? Map.of() : replaced.tags(), request.tags()));
        terminologies.put(key, imported);
        parsed.remove(imported.arn());
        LOG.infov("Imported terminology {0} with {1} terms", imported.arn(), imported.termCount());
        return imported;
    }

    Terminology getTerminology(String name, String region) {
        return terminologies.get(key(region, name)).orElseThrow(() -> notFound("Terminology", name));
    }

    /**
     * A presigned URL of the terminology's file, in {@code format} or, when that is null, as it was imported. A
     * multi-directional terminology is only available in the format of its import.
     */
    String location(Terminology terminology, String format) {
        String wanted = format == null ? terminology.format() : format;
        byte[] file = Base64.getDecoder().decode(terminology.file());
        if (!wanted.equals(terminology.format())) {
            if (MULTI_DIRECTIONAL.equals(terminology.directionality())) {
                throw new AwsException("InvalidParameterValueException", "A multi-directional terminology is only"
                        + " available in the format it was imported in, " + terminology.format() + ".", 400);
            }
            file = parsed(terminology).glossary().write(wanted);
        }
        String account = AwsArnUtils.parse(terminology.arn()).accountId();
        String bucket = bucket(account, terminology.region());
        String object = terminology.name() + "/" + terminology.name() + "." + wanted.toLowerCase(Locale.ROOT);
        synchronized (this) {
            if (!s3Service.ownsBucket(bucket)) {
                if (s3Service.bucketExists(bucket)) {
                    throw new AwsException("InternalServerException", "The bucket " + bucket
                            + " for terminology files belongs to another account.", 500);
                }
                s3Service.createBucket(bucket, terminology.region());
            }
            s3Service.putObject(bucket, object, file, "application/octet-stream", Map.of());
        }
        return presignedUrls.generatePresignedUrl(baseUrl, bucket, object, "GET", LOCATION_EXPIRY_SECONDS,
                terminology.region(), account);
    }

    PaginatedResult<Terminology> listTerminologies(Integer maxResults, String nextToken, String region) {
        return Pagination.paginate(terminologies.scan(stored -> stored.startsWith(key(region, ""))), Terminology::name,
                maxResults == null ? DEFAULT_PAGE_SIZE : maxResults, nextToken,
                "ListTerminologies:" + regionResolver.getAccountId() + ":" + region,
                token -> new AwsException("ValidationException",
                        "Pagination token exception in operation 'ListTerminologies': invalid payload", 400));
    }

    synchronized void deleteTerminology(String name, String region) {
        String key = key(region, name);
        if (terminologies.get(key).isEmpty()) {
            throw notFound("TerminologyMetadata", name);
        }
        terminologies.delete(key);
        parsed.remove(arn(name, region));
        String bucket = bucket(regionResolver.getAccountId(), region);
        if (s3Service.ownsBucket(bucket)) {
            s3Service.deleteObjectsWithPrefix(bucket, name + "/", object -> { });
        }
    }

    private static String bucket(String account, String region) {
        return "floci-" + account + "-" + region + "-translate-terminologies";
    }

    /** What replaces this terminology's terms in a translation between the two languages. */
    TerminologyMatcher matcher(Terminology terminology, String source, String target) {
        boolean multiDirectional = MULTI_DIRECTIONAL.equals(terminology.directionality());
        Parsed parsed = parsed(terminology);
        return parsed.matchers().computeIfAbsent(source + ">" + target, pair ->
                new TerminologyMatcher(parsed.glossary().terms(source, target, multiDirectional), target));
    }

    synchronized void tagResource(String arn, Map<String, String> tags) {
        Terminology terminology = tagged(arn);
        terminologies.put(key(terminology.region(), terminology.name()),
                terminology.withTags(merged(terminology.tags(), tags)));
    }

    synchronized void untagResource(String arn, List<String> keys) {
        Terminology terminology = tagged(arn);
        Map<String, String> left = new LinkedHashMap<>(terminology.tags());
        keys.forEach(left::remove);
        terminologies.put(key(terminology.region(), terminology.name()), terminology.withTags(left));
    }

    Map<String, String> listTags(String arn) {
        return tagged(arn).tags();
    }

    /** The tags of the caller's terminology {@code arn} names, empty when there is none. */
    Map<String, String> storedTags(String arn) {
        Terminology terminology = find(arn);
        return terminology == null ? Map.of() : terminology.tags();
    }

    /** The ARN of the caller's terminology of this name, whether there is one or not. */
    String arn(String name, String region) {
        return regionResolver.buildArn("translate", region, RESOURCE_PREFIX + name + RESOURCE_SUFFIX);
    }

    private Terminology tagged(String arn) {
        Terminology terminology = find(arn);
        if (terminology == null) {
            // AWS answers this one without a message.
            throw new AwsException("ResourceNotFoundException", null, 400);
        }
        return terminology;
    }

    private Terminology find(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "translate")) {
            return null;
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String resource = parsed.resource();
        if (!resource.startsWith(RESOURCE_PREFIX) || !resource.endsWith(RESOURCE_SUFFIX)
                || resource.length() <= RESOURCE_PREFIX.length() + RESOURCE_SUFFIX.length()) {
            return null;
        }
        String name = resource.substring(RESOURCE_PREFIX.length(), resource.length() - RESOURCE_SUFFIX.length());
        return terminologies.get(key(parsed.region(), name)).filter(found -> found.arn().equals(arn)).orElse(null);
    }

    private static Map<String, String> merged(Map<String, String> held, Map<String, String> added) {
        Map<String, String> tags = new LinkedHashMap<>(held);
        tags.putAll(added);
        if (tags.size() > MAX_TAGS) {
            throw new AwsException("TooManyTagsException", "Allowable tag limit for resource exceeded", 400);
        }
        return tags;
    }

    /** The file as it was read, kept while the terminology stays the one that was imported at that time. */
    private Parsed parsed(Terminology terminology) {
        Parsed held = parsed.get(terminology.arn());
        if (held != null && held.importedAt().equals(terminology.lastUpdatedAt())) {
            return held;
        }
        Parsed read = new Parsed(terminology.lastUpdatedAt(), read(terminology), new ConcurrentHashMap<>());
        parsed.put(terminology.arn(), read);
        return read;
    }

    private static Glossary read(Terminology terminology) {
        return Glossary.parse(terminology.format(), Base64.getDecoder().decode(terminology.file()),
                MULTI_DIRECTIONAL.equals(terminology.directionality()));
    }

    private static byte[] decoded(String file) {
        try {
            byte[] bytes = Base64.getDecoder().decode(file);
            if (bytes.length <= MAX_FILE_BYTES) {
                return bytes;
            }
        } catch (IllegalArgumentException e) {
            throw new AwsException("SerializationException", "TerminologyData.File is not valid Base64.", 400);
        }
        throw new AwsException("LimitExceededException", "A terminology file can have at most " + MAX_FILE_BYTES
                + " bytes.", 400);
    }

    private AwsException notFound(String kind, String name) {
        return new AwsException("ResourceNotFoundException",
                "The " + kind + " for " + regionResolver.getAccountId() + " " + name + " was not found", 400);
    }

    private static String key(String region, String name) {
        return region + "::" + name;
    }
}
