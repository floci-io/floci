package io.floci.aws.services.s3vectors;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.s3vectors.model.TextSearchConfiguration;
import io.floci.aws.services.s3vectors.model.VectorBucket;
import io.floci.aws.services.s3vectors.model.VectorBucketLogging;
import io.floci.aws.services.s3vectors.model.VectorData;
import io.floci.aws.services.s3vectors.model.VectorIndex;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class S3VectorsController {

    private static final Logger LOG = Logger.getLogger(S3VectorsController.class);

    private final S3VectorsService service;
    private final S3VectorsAccessLogs accessLogs;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public S3VectorsController(S3VectorsService service, S3VectorsAccessLogs accessLogs, RegionResolver regionResolver,
                               ObjectMapper objectMapper) {
        this.service = service;
        this.accessLogs = accessLogs;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @RegisterForReflection
    public record CreateVectorBucketRequest(
            String vectorBucketName,
            Object encryptionConfiguration,
            Map<String, String> tags
    ) {}

    @RegisterForReflection
    public record CreateVectorBucketResponse(
            String vectorBucketArn
    ) {}

    @RegisterForReflection
    public record GetVectorBucketRequest(
            String vectorBucketName,
            String vectorBucketArn
    ) {}

    @RegisterForReflection
    public record GetVectorBucketResponse(
            VectorBucketRepresentation vectorBucket
    ) {}

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record VectorBucketRepresentation(
            String vectorBucketName,
            String vectorBucketArn,
            double creationTime,
            Object encryptionConfiguration,
            String defaultIndexMode
    ) {}

    @RegisterForReflection
    public record PutVectorBucketDefaultIndexModeRequest(
            String vectorBucketName,
            String vectorBucketArn,
            String defaultIndexMode
    ) {}

    @RegisterForReflection
    public record UpdateIndexModeRequest(
            String vectorBucketName,
            String indexName,
            String indexArn,
            String indexMode
    ) {}

    @RegisterForReflection
    public record VectorBucketSummary(
            String vectorBucketName,
            String vectorBucketArn,
            double creationTime
    ) {}

    @RegisterForReflection
    public record ListVectorBucketsRequest(
            Integer maxResults,
            String nextToken,
            String prefix
    ) {}

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ListVectorBucketsResponse(
            List<VectorBucketSummary> vectorBuckets,
            String nextToken
    ) {}

    @RegisterForReflection
    public record DeleteVectorBucketRequest(
            String vectorBucketName,
            String vectorBucketArn
    ) {}

    @RegisterForReflection
    public record PutVectorBucketPolicyRequest(
            String vectorBucketName,
            String vectorBucketArn,
            String policy
    ) {}

    @RegisterForReflection
    public record GetVectorBucketPolicyRequest(
            String vectorBucketName,
            String vectorBucketArn
    ) {}

    @RegisterForReflection
    public record GetVectorBucketPolicyResponse(
            String policy
    ) {}

    @RegisterForReflection
    public record DeleteVectorBucketPolicyRequest(
            String vectorBucketName,
            String vectorBucketArn
    ) {}

    @RegisterForReflection
    public record PutVectorBucketLoggingRequest(
            String vectorBucketName,
            String vectorBucketArn,
            Object vectorBucketLoggingStatus
    ) {}

    @RegisterForReflection
    public record GetVectorBucketLoggingRequest(
            String vectorBucketName,
            String vectorBucketArn
    ) {}

    @RegisterForReflection
    public record CreateIndexRequest(
            String vectorBucketName,
            String vectorBucketArn,
            String indexName,
            String dataType,
            int dimension,
            String distanceMetric,
            MetadataConfiguration metadataConfiguration,
            Object encryptionConfiguration,
            Map<String, String> tags
    ) {}

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MetadataConfiguration(
            List<String> nonFilterableMetadataKeys,
            List<TextSearchRepresentation> textSearchConfigurations
    ) {
        /** The metadata configuration of {@code index}, null when it has none. */
        private static MetadataConfiguration of(VectorIndex index) {
            List<String> keys = index.getNonFilterableMetadataKeys();
            List<TextSearchRepresentation> searched = index.getTextSearchConfigurations().stream()
                    .map(c -> new TextSearchRepresentation(c.metadataKey(), c.language(), "ACTIVE")).toList();
            return keys.isEmpty() && searched.isEmpty() ? null : new MetadataConfiguration(
                    keys.isEmpty() ? null : keys, searched.isEmpty() ? null : searched);
        }
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TextSearchRepresentation(
            String metadataKey,
            String language,
            String status
    ) {
        private static List<TextSearchConfiguration> configurations(List<TextSearchRepresentation> given) {
            return given == null ? List.of() : given.stream()
                    .map(c -> new TextSearchConfiguration(c.metadataKey(), c.language())).toList();
        }
    }

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TextSearchChange(List<TextSearchRepresentation> textSearchConfigurations) {}

    @RegisterForReflection
    public record UpdateMetadataConfigurationRequest(
            String vectorBucketName,
            String indexName,
            String indexArn,
            TextSearchChange add,
            TextSearchChange delete
    ) {}

    @RegisterForReflection
    public record UpdateMetadataConfigurationResponse(
            String indexArn
    ) {}

    @RegisterForReflection
    public record CreateIndexResponse(
            String indexArn
    ) {}

    @RegisterForReflection
    public record GetIndexRequest(
            String vectorBucketName,
            String indexName,
            String indexArn
    ) {}

    @RegisterForReflection
    public record GetIndexResponse(
            IndexRepresentation index
    ) {}

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record IndexRepresentation(
            double creationTime,
            String vectorBucketName,
            String indexName,
            String indexArn,
            String dataType,
            int dimension,
            String distanceMetric,
            Object metadataConfiguration,
            Object encryptionConfiguration,
            String indexMode
    ) {}

    @RegisterForReflection
    public record IndexSummary(
            double creationTime,
            String vectorBucketName,
            String indexName,
            String indexArn
    ) {}

    @RegisterForReflection
    public record ListIndexesRequest(
            String vectorBucketName,
            String vectorBucketArn,
            Integer maxResults,
            String nextToken,
            String prefix
    ) {}

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ListIndexesResponse(
            List<IndexSummary> indexes,
            String nextToken
    ) {}

    @RegisterForReflection
    public record DeleteIndexRequest(
            String vectorBucketName,
            String indexName,
            String indexArn
    ) {}

    @RegisterForReflection
    public record PutVectorsRequest(
            String vectorBucketName,
            String indexName,
            String indexArn,
            List<VectorRepresentation> vectors
    ) {}

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record VectorRepresentation(
            String key,
            VectorDataRepresentation data,
            Map<String, Object> metadata
    ) {}

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record VectorDataRepresentation(
            List<Float> float32
    ) {}

    @RegisterForReflection
    public record GetVectorsRequest(
            String vectorBucketName,
            String indexName,
            String indexArn,
            List<String> keys,
            Boolean returnData,
            Boolean returnMetadata
    ) {}

    @RegisterForReflection
    public record GetVectorsResponse(
            List<VectorGetResponseRepresentation> vectors
    ) {}

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record VectorGetResponseRepresentation(
            String key,
            VectorDataRepresentation data,
            Map<String, Object> metadata
    ) {}

    @RegisterForReflection
    public record ListVectorsRequest(
            String vectorBucketName,
            String indexName,
            String indexArn,
            Integer maxResults,
            String nextToken,
            Boolean returnData,
            Boolean returnMetadata
    ) {}

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ListVectorsResponse(
            List<VectorGetResponseRepresentation> vectors,
            String nextToken
    ) {}

    @RegisterForReflection
    public record DeleteVectorsRequest(
            String vectorBucketName,
            String indexName,
            String indexArn,
            List<String> keys
    ) {}

    @RegisterForReflection
    public record QueryVectorsRequest(
            String vectorBucketName,
            String indexName,
            String indexArn,
            Integer topK,
            VectorDataRepresentation queryVector,
            Object filter,
            String queryMode,
            Boolean returnMetadata,
            Boolean returnDistance,
            List<QueryText> queryTexts,
            Boolean returnScores,
            String nextToken
    ) {}

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record QueryText(
            String metadataKey,
            String text
    ) {}

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record QueryVectorsResponse(
            List<QueryResultRepresentation> vectors,
            String distanceMetric,
            String nextToken
    ) {}

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record QueryScores(
            List<Bm25Score> bm25Scores,
            Double fused,
            Double vectorDistance
    ) {
        /** The scores of a result of a query by text, null for one of a query by vector alone. */
        private static QueryScores of(S3VectorsQuery.Match match, boolean byText) {
            return !byText ? null : new QueryScores(match.textScores().entrySet().stream()
                    .map(score -> new Bm25Score(score.getKey(), score.getValue())).toList(), match.fused(),
                    match.fused() == null ? null : match.distance());
        }
    }

    @RegisterForReflection
    public record Bm25Score(
            String metadataKey,
            double score
    ) {}

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record QueryResultRepresentation(
            String key,
            Double distance,
            Map<String, Object> metadata,
            QueryScores scores
    ) {}

    @POST
    @Path("/CreateVectorBucket")
    public Response createVectorBucket(@Context HttpHeaders headers, CreateVectorBucketRequest request) {
        S3VectorsRequestShapes.checkBucketEncryption(request.encryptionConfiguration());
        String region = regionResolver.resolveRegion(headers);
        VectorBucket bucket = service.createVectorBucket(request.vectorBucketName(), request.encryptionConfiguration(),
                request.tags() != null ? request.tags() : Map.of(), region);
        return Response.ok(new CreateVectorBucketResponse(bucket.getVectorBucketArn())).build();
    }

    @POST
    @Path("/GetVectorBucket")
    public Response getVectorBucket(@Context HttpHeaders headers, GetVectorBucketRequest request) {
        S3VectorsService.ResolvedBucket target = bucketOf(headers, request.vectorBucketName(),
                request.vectorBucketArn());
        VectorBucket bucket = service.getVectorBucket(target.bucketName(), target.region());
        VectorBucketRepresentation rep = new VectorBucketRepresentation(bucket.getVectorBucketName(),
                bucket.getVectorBucketArn(), EpochSeconds.fromInstant(bucket.getCreationTime()),
                bucket.getEncryptionConfiguration(), bucket.getDefaultIndexMode());
        return Response.ok(new GetVectorBucketResponse(rep)).build();
    }

    @POST
    @Path("/ListVectorBuckets")
    public Response listVectorBuckets(@Context HttpHeaders headers, ListVectorBucketsRequest request) {
        String region = regionResolver.resolveRegion(headers);
        List<VectorBucket> buckets = service.listVectorBuckets(region);
        List<VectorBucketSummary> reps = buckets.stream()
                .map(b -> new VectorBucketSummary(b.getVectorBucketName(), b.getVectorBucketArn(),
                        EpochSeconds.fromInstant(b.getCreationTime())))
                .toList();
        return Response.ok(new ListVectorBucketsResponse(reps, null)).build();
    }

    @POST
    @Path("/PutVectorBucketDefaultIndexMode")
    public Response putVectorBucketDefaultIndexMode(@Context HttpHeaders headers,
                                                    PutVectorBucketDefaultIndexModeRequest request) {
        S3VectorsRequestShapes.checkIndexMode("PutVectorBucketDefaultIndexMode", "defaultIndexMode",
                request.defaultIndexMode(), true);
        S3VectorsService.ResolvedBucket target = bucketOf(headers, request.vectorBucketName(),
                request.vectorBucketArn());
        service.putDefaultIndexMode(target.bucketName(), request.defaultIndexMode(), target.region());
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @POST
    @Path("/UpdateIndexMode")
    public Response updateIndexMode(@Context HttpHeaders headers, UpdateIndexModeRequest request) {
        S3VectorsRequestShapes.checkIndexMode("UpdateIndexMode", "indexMode", request.indexMode(), true);
        S3VectorsService.ResolvedIndex target = indexOf(headers, request.vectorBucketName(), request.indexName(),
                request.indexArn());
        service.updateIndexMode(target.bucketName(), target.indexName(), request.indexMode(), target.region());
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @POST
    @Path("/DeleteVectorBucket")
    public Response deleteVectorBucket(@Context HttpHeaders headers, DeleteVectorBucketRequest request) {
        S3VectorsService.ResolvedBucket target = bucketOf(headers, request.vectorBucketName(),
                request.vectorBucketArn());
        service.deleteVectorBucket(target.bucketName(), target.region());
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @POST
    @Path("/PutVectorBucketPolicy")
    public Response putVectorBucketPolicy(@Context HttpHeaders headers, PutVectorBucketPolicyRequest request) {
        String region = regionResolver.resolveRegion(headers);
        service.putVectorBucketPolicy(
                request != null ? request.vectorBucketName() : null,
                request != null ? request.vectorBucketArn() : null,
                request != null ? request.policy() : null,
                region
        );
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @POST
    @Path("/GetVectorBucketPolicy")
    public Response getVectorBucketPolicy(@Context HttpHeaders headers, GetVectorBucketPolicyRequest request) {
        String region = regionResolver.resolveRegion(headers);
        String policy = service.getVectorBucketPolicy(
                request != null ? request.vectorBucketName() : null,
                request != null ? request.vectorBucketArn() : null,
                region
        );
        return Response.ok(new GetVectorBucketPolicyResponse(policy)).build();
    }

    @POST
    @Path("/DeleteVectorBucketPolicy")
    public Response deleteVectorBucketPolicy(@Context HttpHeaders headers, DeleteVectorBucketPolicyRequest request) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteVectorBucketPolicy(
                request != null ? request.vectorBucketName() : null,
                request != null ? request.vectorBucketArn() : null,
                region
        );
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @POST
    @Path("/PutVectorBucketLogging")
    public Response putVectorBucketLogging(@Context HttpHeaders headers, PutVectorBucketLoggingRequest request) {
        VectorBucketLogging logging = S3VectorsAccessLogs.loggingOf(request.vectorBucketLoggingStatus());
        S3VectorsService.ResolvedBucket target = bucketOf(headers, request.vectorBucketName(),
                request.vectorBucketArn());
        accessLogs.putLoggingAsCaller(target.bucketName(), logging, target.region());
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @POST
    @Path("/GetVectorBucketLogging")
    public Response getVectorBucketLogging(@Context HttpHeaders headers, GetVectorBucketLoggingRequest request) {
        S3VectorsService.ResolvedBucket target = bucketOf(headers, request.vectorBucketName(),
                request.vectorBucketArn());
        VectorBucketLogging logging = service.getVectorBucket(target.bucketName(), target.region()).getLogging();
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode status = response.putObject("vectorBucketLoggingStatus");
        if (logging != null) {
            ObjectNode enabled = status.putObject("loggingEnabled");
            enabled.put("targetBucket", logging.targetBucket());
            enabled.put("targetPrefix", logging.targetPrefix());
            enabled.putObject("targetObjectKeyFormat").putObject("partitionedPrefix")
                    .put("partitionDateSource", logging.partitionDateSource());
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/CreateIndex")
    public Response createIndex(@Context HttpHeaders headers, CreateIndexRequest request) {
        S3VectorsRequestShapes.checkIndexEncryption(request.encryptionConfiguration());
        List<TextSearchRepresentation> textSearch = request.metadataConfiguration() == null ? null
                : request.metadataConfiguration().textSearchConfigurations();
        // The service checks the non-filterable keys.
        S3VectorsRequestShapes.checkGiven("CreateIndex", "metadataConfiguration",
                new MetadataConfiguration(null, textSearch));
        S3VectorsService.ResolvedBucket target = bucketOf(headers, request.vectorBucketName(),
                request.vectorBucketArn());
        VectorIndex index = service.createIndex(
                target.bucketName(),
                request.indexName(),
                request.dimension(),
                request.dataType() != null ? request.dataType() : "float32",
                request.distanceMetric() != null ? request.distanceMetric() : "cosine",
                request.metadataConfiguration() != null && request.metadataConfiguration().nonFilterableMetadataKeys() != null
                        ? request.metadataConfiguration().nonFilterableMetadataKeys() : List.of(),
                TextSearchRepresentation.configurations(textSearch),
                request.encryptionConfiguration(),
                request.tags() != null ? request.tags() : Map.of(),
                target.region()
        );
        return Response.ok(new CreateIndexResponse(index.getIndexArn())).build();
    }

    @POST
    @Path("/GetIndex")
    public Response getIndex(@Context HttpHeaders headers, GetIndexRequest request) {
        S3VectorsService.ResolvedIndex target = indexOf(headers, request.vectorBucketName(), request.indexName(),
                request.indexArn());
        VectorIndex index = service.getIndex(target.bucketName(), target.indexName(), target.region());
        IndexRepresentation rep = new IndexRepresentation(
                EpochSeconds.fromInstant(index.getCreationTime()),
                index.getVectorBucketName(),
                index.getIndexName(),
                index.getIndexArn(),
                index.getDataType(),
                index.getDimension(),
                index.getDistanceMetric(),
                MetadataConfiguration.of(index),
                index.getEncryptionConfiguration(),
                index.getIndexMode()
        );
        return Response.ok(new GetIndexResponse(rep)).build();
    }

    @POST
    @Path("/UpdateMetadataConfiguration")
    public Response updateMetadataConfiguration(@Context HttpHeaders headers,
                                                UpdateMetadataConfigurationRequest request) {
        S3VectorsRequestShapes.checkGiven("UpdateMetadataConfiguration", "add", request.add());
        S3VectorsRequestShapes.checkGiven("UpdateMetadataConfiguration", "delete", request.delete());
        S3VectorsService.ResolvedIndex target = indexOf(headers, request.vectorBucketName(), request.indexName(),
                request.indexArn());
        VectorIndex index = service.updateTextSearch(target.bucketName(), target.indexName(),
                request.add() == null ? null
                        : TextSearchRepresentation.configurations(request.add().textSearchConfigurations()),
                request.delete() == null ? null
                        : TextSearchRepresentation.configurations(request.delete().textSearchConfigurations()).stream()
                                .map(TextSearchConfiguration::metadataKey).toList(),
                target.region());
        return Response.ok(new UpdateMetadataConfigurationResponse(index.getIndexArn())).build();
    }

    @POST
    @Path("/ListIndexes")
    public Response listIndexes(@Context HttpHeaders headers, ListIndexesRequest request) {
        S3VectorsService.ResolvedBucket target = bucketOf(headers, request.vectorBucketName(),
                request.vectorBucketArn());
        List<VectorIndex> indexes = service.listIndexes(target.bucketName(), target.region());
        List<IndexSummary> reps = indexes.stream()
                .map(i -> new IndexSummary(
                        EpochSeconds.fromInstant(i.getCreationTime()),
                        i.getVectorBucketName(),
                        i.getIndexName(),
                        i.getIndexArn()
                ))
                .toList();
        return Response.ok(new ListIndexesResponse(reps, null)).build();
    }

    @POST
    @Path("/DeleteIndex")
    public Response deleteIndex(@Context HttpHeaders headers, DeleteIndexRequest request) {
        S3VectorsService.ResolvedIndex target = indexOf(headers, request.vectorBucketName(), request.indexName(),
                request.indexArn());
        service.deleteIndex(target.bucketName(), target.indexName(), target.region());
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @POST
    @Path("/PutVectors")
    public Response putVectors(@Context HttpHeaders headers, PutVectorsRequest request) {
        S3VectorsService.ResolvedIndex target = indexOf(headers, request.vectorBucketName(), request.indexName(),
                request.indexArn());
        List<VectorData> vectors = new ArrayList<>();
        if (request.vectors() != null) {
            for (VectorRepresentation vRep : request.vectors()) {
                List<Float> floatList = (vRep.data() != null && vRep.data().float32() != null)
                        ? vRep.data().float32()
                        : List.of();
                Map<String, Object> metadata = vRep.metadata() != null ? vRep.metadata() : Map.of();
                vectors.add(new VectorData(vRep.key(), floatList, metadata));
            }
        }
        service.putVectors(target.bucketName(), target.indexName(), vectors, target.region());
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @POST
    @Path("/GetVectors")
    public Response getVectors(@Context HttpHeaders headers, GetVectorsRequest request) {
        S3VectorsService.ResolvedIndex target = indexOf(headers, request.vectorBucketName(), request.indexName(),
                request.indexArn());
        List<VectorData> vectors = service.getVectors(target.bucketName(), target.indexName(), request.keys(),
                target.region());

        boolean returnData = request.returnData() != null && request.returnData();
        boolean returnMetadata = request.returnMetadata() != null && request.returnMetadata();

        List<VectorGetResponseRepresentation> reps = vectors.stream()
                .map(v -> {
                    VectorDataRepresentation data = returnData ? new VectorDataRepresentation(v.getData()) : null;
                    Map<String, Object> metadata = returnMetadata ? v.getMetadata() : null;
                    return new VectorGetResponseRepresentation(v.getKey(), data, metadata);
                })
                .toList();

        return Response.ok(new GetVectorsResponse(reps)).build();
    }

    @POST
    @Path("/ListVectors")
    public Response listVectors(@Context HttpHeaders headers, ListVectorsRequest request) {
        String region = regionResolver.resolveRegion(headers);
        S3VectorsService.ListVectorsResult result = service.listVectors(
                request.vectorBucketName(), request.indexName(), request.indexArn(),
                request.maxResults(), request.nextToken(), region);

        boolean returnData = request.returnData() != null && request.returnData();
        boolean returnMetadata = request.returnMetadata() != null && request.returnMetadata();

        List<VectorGetResponseRepresentation> reps = result.vectors().stream()
                .map(v -> {
                    VectorDataRepresentation data = returnData ? new VectorDataRepresentation(v.getData()) : null;
                    Map<String, Object> metadata = returnMetadata ? v.getMetadata() : null;
                    return new VectorGetResponseRepresentation(v.getKey(), data, metadata);
                })
                .toList();

        return Response.ok(new ListVectorsResponse(reps, result.nextToken())).build();
    }

    @POST
    @Path("/DeleteVectors")
    public Response deleteVectors(@Context HttpHeaders headers, DeleteVectorsRequest request) {
        S3VectorsService.ResolvedIndex target = indexOf(headers, request.vectorBucketName(), request.indexName(),
                request.indexArn());
        service.deleteVectors(target.bucketName(), target.indexName(), request.keys(), target.region());
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @POST
    @Path("/QueryVectors")
    public Response queryVectors(@Context HttpHeaders headers, QueryVectorsRequest request) {
        S3VectorsRequestShapes.checkIndexMode("QueryVectors", "queryMode", request.queryMode(), false);
        S3VectorsRequestShapes.checkRequired("QueryVectors", "topK", request.topK());
        S3VectorsRequestShapes.checkGiven("QueryVectors", "queryTexts", request.queryTexts());
        S3VectorsRequestShapes.checkGiven("QueryVectors", "nextToken", request.nextToken());
        S3VectorsService.ResolvedIndex target = indexOf(headers, request.vectorBucketName(), request.indexName(),
                request.indexArn());
        List<Float> vector = request.queryVector() == null ? null
                : request.queryVector().float32() == null ? List.of() : request.queryVector().float32();
        List<VectorQuery.Text> texts = request.queryTexts() == null ? List.of() : request.queryTexts().stream()
                .map(text -> new VectorQuery.Text(text.metadataKey(), text.text())).toList();
        S3VectorsQuery.Page page = service.queryVectors(target.bucketName(), target.indexName(),
                new VectorQuery(vector, texts, request.filter(), request.topK(), request.queryMode()),
                request.nextToken(), target.region());

        List<QueryResultRepresentation> results = page.matches().stream()
                .map(match -> new QueryResultRepresentation(
                        match.vector().getKey(),
                        Boolean.TRUE.equals(request.returnDistance()) ? match.distance() : null,
                        Boolean.TRUE.equals(request.returnMetadata()) ? match.vector().getMetadata() : null,
                        Boolean.TRUE.equals(request.returnScores()) ? QueryScores.of(match, !texts.isEmpty()) : null))
                .toList();

        VectorIndex index = service.getIndex(target.bucketName(), target.indexName(), target.region());
        return Response.ok(new QueryVectorsResponse(results, index.getDistanceMetric(), page.nextToken())).build();
    }

    /** The vector bucket a request names by its name or by its ARN. */
    private S3VectorsService.ResolvedBucket bucketOf(HttpHeaders headers, String bucketName, String bucketArn) {
        return service.bucketTarget(bucketName, bucketArn, regionResolver.resolveRegion(headers));
    }

    /** The index a request names by its bucket's name and its own, or by its ARN. */
    private S3VectorsService.ResolvedIndex indexOf(HttpHeaders headers, String bucketName, String indexName,
                                                   String indexArn) {
        return service.resolveIndexTarget(bucketName, indexName, indexArn, regionResolver.resolveRegion(headers));
    }
}
