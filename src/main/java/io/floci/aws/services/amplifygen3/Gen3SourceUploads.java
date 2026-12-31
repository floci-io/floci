package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amplify.AmplifyJobStore;
import io.floci.aws.services.amplifygen3.model.Gen3SourceUpload;
import io.floci.aws.services.s3.PreSignedUrlGenerator;
import io.floci.aws.services.s3.S3Service;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * The zips an account uploads for its deployments, in the bucket Floci keeps for its Amplify files. As in AWS's own
 * CLI, the digest is the zip's SHA-256 in base64, and the upload carries it as S3's checksum.
 */
@ApplicationScoped
public class Gen3SourceUploads implements Resettable {

    /** Floci's own: AWS documents no lifetime for the URL. */
    private static final Duration LIFETIME = Duration.ofHours(1);
    private static final String FOLDER = "gen3/source-uploads/";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AccountAwareStorageBackend<Gen3SourceUpload> uploads;
    private final AmplifyJobStore files;
    private final S3Service s3Service;
    private final PreSignedUrlGenerator urls;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final String baseUrl;

    @Inject
    public Gen3SourceUploads(StorageFactory storageFactory, AmplifyJobStore files, S3Service s3Service,
                             PreSignedUrlGenerator urls, RegionResolver regionResolver, Clock clock,
                             EmulatorConfig config) {
        this(storageFactory.create(AmplifyGen3Service.SERVICE, "amplifygen3-source-uploads.json",
                new TypeReference<Map<String, Gen3SourceUpload>>() {}), files, s3Service, urls, regionResolver, clock,
                config.effectiveBaseUrl());
    }

    Gen3SourceUploads(AccountAwareStorageBackend<Gen3SourceUpload> uploads, AmplifyJobStore files, S3Service s3Service,
                      PreSignedUrlGenerator urls, RegionResolver regionResolver, Clock clock, String baseUrl) {
        this.uploads = uploads;
        this.files = files;
        this.s3Service = s3Service;
        this.urls = urls;
        this.regionResolver = regionResolver;
        this.clock = clock;
        this.baseUrl = baseUrl;
    }

    public Gen3SourceUpload create(JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("CreateSourceUpload", request);
        String digest = request.get("ZipUpload").get("Digest").stringValue();
        String id = UUID.randomUUID().toString();
        String account = regionResolver.getAccountId();
        String url = urls.generatePresignedUploadUrl(baseUrl, files.ensureBucket(account, region), objectKey(id),
                (int) LIFETIME.toSeconds(), region, account, digest);
        double now = EpochSeconds.fromInstant(clock.instant());
        Gen3SourceUpload upload = new Gen3SourceUpload(id, digest, url, now, now + LIFETIME.toSeconds());
        uploads.put(key(region, id), upload);
        return upload;
    }

    public Gen3SourceUpload get(String id, String region) {
        AmplifyGen3RequestShapes.check("GetSourceUpload", identified(id));
        return require(id, region);
    }

    public PaginatedResult<Gen3SourceUpload> list(Integer maxResults, String nextToken, String region) {
        AmplifyGen3RequestShapes.check("ListSourceUploads",
                AmplifyGen3Service.paged(MAPPER.createObjectNode(), maxResults, nextToken));
        return AmplifyGen3Service.page(uploads.scan(key -> key.startsWith(region + "/")), Gen3SourceUpload::id,
                maxResults, nextToken);
    }

    /** Deletes the upload with its zip. */
    public void delete(String id, String region) {
        AmplifyGen3RequestShapes.check("DeleteSourceUpload", identified(id));
        require(id, region);
        uploads.delete(key(region, id));
        String bucket = bucket(region);
        if (s3Service.ownsBucket(bucket)) {
            s3Service.deleteObject(bucket, objectKey(id));
        }
    }

    /** The size of the zip that was put to the upload's URL, 0 before there is one. */
    public long size(Gen3SourceUpload upload, String region) {
        String bucket = bucket(region);
        if (!s3Service.ownsBucket(bucket)) {
            return 0;
        }
        try {
            return s3Service.headObject(bucket, objectKey(upload.id())).getSize();
        } catch (AwsException e) {
            if (e.getHttpStatus() == 404) {
                return 0;
            }
            throw e;
        }
    }

    Gen3SourceUpload require(String id, String region) {
        return uploads.get(key(region, id)).orElseThrow(() ->
                AmplifyGen3Service.notFound("Source upload with id '" + id + "' not found"));
    }

    private String bucket(String region) {
        return AmplifyJobStore.bucket(regionResolver.getAccountId(), region);
    }

    static String objectKey(String id) {
        return FOLDER + id + ".zip";
    }

    private static ObjectNode identified(String id) {
        return MAPPER.createObjectNode().put("SourceUploadId", id);
    }

    private static String key(String region, String id) {
        return region + "/" + id;
    }

    @Override
    public void clear() {
        uploads.clear();
    }
}
