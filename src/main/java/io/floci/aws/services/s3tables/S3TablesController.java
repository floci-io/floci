package io.floci.aws.services.s3tables;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.s3tables.model.Namespace;
import io.floci.aws.services.s3tables.model.S3Table;
import io.floci.aws.services.s3tables.model.TableBucket;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.Encoded;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Path(S3TablesRouteFilter.INTERNAL_PREFIX)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class S3TablesController {
    private final S3TablesService service;
    private final RegionResolver regionResolver;

    @Inject
    public S3TablesController(S3TablesService service, RegionResolver regionResolver) {
        this.service = service;
        this.regionResolver = regionResolver;
    }

    @PUT
    @Path("/buckets")
    public Response createTableBucket(@Context HttpHeaders headers, Map<String, Object> request) {
        TableBucket bucket = service.createTableBucket(string(request, "name"), request.get("encryptionConfiguration"),
                request.get("storageClassConfiguration"), tags(request.get("tags")), region(headers));
        return Response.ok(Map.of("arn", bucket.getArn())).build();
    }

    @GET
    @Path("/buckets")
    public Response listTableBuckets(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                                     @QueryParam("prefix") String prefix) {
        PaginatedResult<TableBucket> page = service.listTableBuckets(prefix,
                listingPageSize(uriInfo, "maxBuckets"), Pagination.rawQueryToken(uriInfo, "continuationToken"),
                region(headers));
        List<Map<String, Object>> buckets = page.items().stream().map(this::bucketRepresentation).toList();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("tableBuckets", buckets);
        putIfNotNull(response, "continuationToken", page.nextToken());
        return Response.ok(response).build();
    }

    @GET
    @Path("/buckets/{tableBucketARN}")
    public Response getTableBucket(@Context HttpHeaders headers, @Encoded @PathParam("tableBucketARN") String tableBucketArn) {
        return Response.ok(bucketRepresentation(service.getTableBucket(decode(tableBucketArn), region(headers)))).build();
    }

    @GET
    @Path("/buckets/{tableBucketARN}/encryption")
    public Response getTableBucketEncryption(@Context HttpHeaders headers,
                                             @Encoded @PathParam("tableBucketARN") String tableBucketArn) {
        return Response.ok(Map.of("encryptionConfiguration",
                service.getTableBucketEncryption(decode(tableBucketArn), region(headers)))).build();
    }

    @PUT
    @Path("/buckets/{tableBucketARN}/encryption")
    public Response putTableBucketEncryption(@Context HttpHeaders headers,
                                             @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                                             Map<String, Object> request) {
        service.putTableBucketEncryption(decode(tableBucketArn),
                request == null ? null : request.get("encryptionConfiguration"), region(headers));
        return Response.ok().build();
    }

    @DELETE
    @Path("/buckets/{tableBucketARN}/encryption")
    public Response deleteTableBucketEncryption(@Context HttpHeaders headers,
                                                @Encoded @PathParam("tableBucketARN") String tableBucketArn) {
        service.deleteTableBucketEncryption(decode(tableBucketArn), region(headers));
        return Response.noContent().build();
    }

    @DELETE
    @Path("/buckets/{tableBucketARN}")
    public Response deleteTableBucket(@Context HttpHeaders headers, @Encoded @PathParam("tableBucketARN") String tableBucketArn) {
        service.deleteTableBucket(decode(tableBucketArn), region(headers));
        return Response.noContent().build();
    }

    @GET
    @Path("/buckets/{tableBucketARN}/storage-class")
    public Response getTableBucketStorageClass(@Context HttpHeaders headers,
                                               @Encoded @PathParam("tableBucketARN") String tableBucketArn) {
        return Response.ok(Map.of("storageClassConfiguration",
                service.getTableBucketStorageClass(decode(tableBucketArn), region(headers)))).build();
    }

    @PUT
    @Path("/buckets/{tableBucketARN}/metrics")
    public Response putTableBucketMetricsConfiguration(@Context HttpHeaders headers,
            @Encoded @PathParam("tableBucketARN") String tableBucketArn) {
        service.putTableBucketMetricsConfiguration(decode(tableBucketArn), region(headers));
        return Response.noContent().build();
    }

    @GET
    @Path("/buckets/{tableBucketARN}/metrics")
    public Response getTableBucketMetricsConfiguration(@Context HttpHeaders headers,
            @Encoded @PathParam("tableBucketARN") String tableBucketArn) {
        return Response.ok(service.getTableBucketMetricsConfiguration(decode(tableBucketArn), region(headers))).build();
    }

    @DELETE
    @Path("/buckets/{tableBucketARN}/metrics")
    public Response deleteTableBucketMetricsConfiguration(@Context HttpHeaders headers,
            @Encoded @PathParam("tableBucketARN") String tableBucketArn) {
        service.deleteTableBucketMetricsConfiguration(decode(tableBucketArn), region(headers));
        return Response.noContent().build();
    }

    @PUT
    @Path("/buckets/{tableBucketARN}/policy")
    public Response putTableBucketPolicy(@Context HttpHeaders headers, @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                                         Map<String, Object> request) {
        service.putTableBucketPolicy(decode(tableBucketArn), string(request, "resourcePolicy"), region(headers));
        return Response.ok().build();
    }

    @GET
    @Path("/buckets/{tableBucketARN}/policy")
    public Response getTableBucketPolicy(@Context HttpHeaders headers, @Encoded @PathParam("tableBucketARN") String tableBucketArn) {
        return Response.ok(Map.of("resourcePolicy", service.getTableBucketPolicy(decode(tableBucketArn), region(headers)))).build();
    }

    @DELETE
    @Path("/buckets/{tableBucketARN}/policy")
    public Response deleteTableBucketPolicy(@Context HttpHeaders headers, @Encoded @PathParam("tableBucketARN") String tableBucketArn) {
        service.deleteTableBucketPolicy(decode(tableBucketArn), region(headers));
        return Response.noContent().build();
    }

    @PUT
    @Path("/buckets/{tableBucketARN}/maintenance/{type}")
    public Response putTableBucketMaintenanceConfiguration(@Context HttpHeaders headers,
                                                            @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                                                            @PathParam("type") String type, Map<String, Object> request) {
        service.putTableBucketMaintenance(decode(tableBucketArn), type, request.get("value"), region(headers));
        return Response.ok().build();
    }

    @GET
    @Path("/buckets/{tableBucketARN}/maintenance")
    public Response getTableBucketMaintenanceConfiguration(@Context HttpHeaders headers,
                                                            @Encoded @PathParam("tableBucketARN") String tableBucketArn) {
        String arn = decode(tableBucketArn);
        return Response.ok(Map.of("tableBucketARN", arn,
                "configuration", service.getTableBucketMaintenanceConfigurations(arn, region(headers)))).build();
    }

    @PUT
    @Path("/namespaces/{tableBucketARN}")
    public Response createNamespace(@Context HttpHeaders headers, @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                                    Map<String, Object> request) {
        String arn = decode(tableBucketArn);
        Namespace namespace = service.createNamespace(arn, stringList(request.get("namespace")), region(headers));
        return Response.ok(namespaceRepresentation(arn, namespace)).build();
    }

    @GET
    @Path("/namespaces/{tableBucketARN}")
    public Response listNamespaces(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                                   @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                                   @QueryParam("prefix") String prefix) {
        String arn = decode(tableBucketArn);
        PaginatedResult<Namespace> page = service.listNamespaces(arn, prefix,
                listingPageSize(uriInfo, "maxNamespaces"), Pagination.rawQueryToken(uriInfo, "continuationToken"),
                region(headers));
        List<Map<String, Object>> namespaces = page.items().stream()
                .map(namespace -> namespaceSummary(arn, namespace)).toList();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("namespaces", namespaces);
        putIfNotNull(response, "continuationToken", page.nextToken());
        return Response.ok(response).build();
    }

    @GET
    @Path("/namespaces/{tableBucketARN}/{namespace}")
    public Response getNamespace(@Context HttpHeaders headers, @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                                 @PathParam("namespace") String namespace) {
        String arn = decode(tableBucketArn);
        return Response.ok(namespaceSummary(arn, service.getNamespace(arn, namespace, region(headers)))).build();
    }

    @DELETE
    @Path("/namespaces/{tableBucketARN}/{namespace}")
    public Response deleteNamespace(@Context HttpHeaders headers, @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                                    @PathParam("namespace") String namespace) {
        service.deleteNamespace(decode(tableBucketArn), namespace, region(headers));
        return Response.noContent().build();
    }

    @PUT
    @Path("/tables/{tableBucketARN}/{namespace}")
    public Response createTable(@Context HttpHeaders headers, @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                                @PathParam("namespace") String namespace, Map<String, Object> request) {
        S3Table table = service.createTable(decode(tableBucketArn), namespace, string(request, "name"), string(request, "format"),
                request.get("metadata"), request.get("encryptionConfiguration"), request.get("storageClassConfiguration"),
                tags(request.get("tags")), region(headers));
        return Response.ok(Map.of("tableARN", table.getArn(), "versionToken", table.getVersionToken())).build();
    }

    @GET
    @Path("/get-table")
    public Response getTable(@Context HttpHeaders headers, @QueryParam("tableBucketARN") String tableBucketArn,
                             @QueryParam("namespace") String namespace, @QueryParam("name") String name,
                             @QueryParam("tableArn") String tableArn) {
        // A table ARN names the table whatever else the request gives, as IAM checks the request on it. Query
        // parameters arrive decoded, as IAM reads them, so they are not decoded again: a double-encoded ARN would
        // name one table to IAM and another here.
        S3Table table = tableArn != null
                ? service.getTableByArn(tableArn, region(headers))
                : service.getTable(tableBucketArn, namespace, name, region(headers));
        return Response.ok(tableRepresentation(table)).build();
    }

    @GET
    @Path("/tables/{tableBucketARN}")
    public Response listTables(@Context HttpHeaders headers, @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                               @QueryParam("namespace") String namespace, @QueryParam("prefix") String prefix,
                               @QueryParam("continuationToken") String continuationToken,
                               @QueryParam("maxTables") String maxTables) {
        PaginatedResult<S3Table> page = service.listTables(decode(tableBucketArn), namespace, prefix,
                Pagination.parseMaxResults(maxTables, "maxTables", "BadRequestException"), continuationToken,
                region(headers));
        List<Map<String, Object>> tables = page.items().stream().map(this::tableRepresentation).toList();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("tables", tables);
        putIfNotNull(response, "continuationToken", page.nextToken());
        return Response.ok(response).build();
    }

    @DELETE
    @Path("/tables/{tableBucketARN}/{namespace}/{name}")
    public Response deleteTable(@Context HttpHeaders headers, @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                                @PathParam("namespace") String namespace, @PathParam("name") String name) {
        service.deleteTable(decode(tableBucketArn), namespace, name, region(headers));
        return Response.noContent().build();
    }

    @PUT
    @Path("/tables/{tableBucketARN}/{namespace}/{name}/rename")
    public Response renameTable(@Context HttpHeaders headers, @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                                @PathParam("namespace") String namespace, @PathParam("name") String name,
                                Map<String, Object> request) {
        service.renameTable(decode(tableBucketArn), namespace, name, string(request, "newNamespaceName"),
                string(request, "newName"), string(request, "versionToken"), region(headers));
        return Response.noContent().build();
    }

    @GET
    @Path("/tables/{tableBucketARN}/{namespace}/{name}/metadata-location")
    public Response getTableMetadataLocation(@Context HttpHeaders headers, @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                                             @PathParam("namespace") String namespace, @PathParam("name") String name) {
        S3Table table = service.getTable(decode(tableBucketArn), namespace, name, region(headers));
        return Response.ok(metadataLocationRepresentation(table)).build();
    }

    @PUT
    @Path("/tables/{tableBucketARN}/{namespace}/{name}/metadata-location")
    public Response updateTableMetadataLocation(@Context HttpHeaders headers,
                                                @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                                                @PathParam("namespace") String namespace, @PathParam("name") String name,
                                                Map<String, Object> request) {
        S3Table table = service.updateTableMetadataLocation(decode(tableBucketArn), namespace, name,
                string(request, "metadataLocation"), string(request, "versionToken"), region(headers));
        Map<String, Object> response = metadataLocationRepresentation(table);
        response.put("name", table.getName());
        response.put("namespace", List.of(table.getNamespace()));
        response.put("tableARN", table.getArn());
        return Response.ok(response).build();
    }

    @GET
    @Path("/tables/{tableBucketARN}/{namespace}/{name}/encryption")
    public Response getTableEncryption(@Context HttpHeaders headers, @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                                       @PathParam("namespace") String namespace, @PathParam("name") String name) {
        return Response.ok(Map.of("encryptionConfiguration",
                service.getTableEncryption(decode(tableBucketArn), namespace, name, region(headers)))).build();
    }

    @PUT
    @Path("/tables/{tableBucketARN}/{namespace}/{name}/policy")
    public Response putTablePolicy(@Context HttpHeaders headers, @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                                   @PathParam("namespace") String namespace, @PathParam("name") String name,
                                   Map<String, Object> request) {
        service.putTablePolicy(decode(tableBucketArn), namespace, name, string(request, "resourcePolicy"), region(headers));
        return Response.ok().build();
    }

    @GET
    @Path("/tables/{tableBucketARN}/{namespace}/{name}/policy")
    public Response getTablePolicy(@Context HttpHeaders headers, @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                                   @PathParam("namespace") String namespace, @PathParam("name") String name) {
        return Response.ok(Map.of("resourcePolicy", service.getTablePolicy(decode(tableBucketArn), namespace, name, region(headers)))).build();
    }

    @DELETE
    @Path("/tables/{tableBucketARN}/{namespace}/{name}/policy")
    public Response deleteTablePolicy(@Context HttpHeaders headers, @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                                      @PathParam("namespace") String namespace, @PathParam("name") String name) {
        service.deleteTablePolicy(decode(tableBucketArn), namespace, name, region(headers));
        return Response.noContent().build();
    }

    @PUT
    @Path("/tables/{tableBucketARN}/{namespace}/{name}/maintenance/{type}")
    public Response putTableMaintenanceConfiguration(@Context HttpHeaders headers,
                                                      @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                                                      @PathParam("namespace") String namespace, @PathParam("name") String name,
                                                      @PathParam("type") String type, Map<String, Object> request) {
        service.putTableMaintenance(decode(tableBucketArn), namespace, name, type, request.get("value"), region(headers));
        return Response.ok().build();
    }

    @GET
    @Path("/tables/{tableBucketARN}/{namespace}/{name}/maintenance")
    public Response getTableMaintenanceConfiguration(@Context HttpHeaders headers,
                                                      @Encoded @PathParam("tableBucketARN") String tableBucketArn,
                                                      @PathParam("namespace") String namespace, @PathParam("name") String name) {
        String arn = decode(tableBucketArn);
        return Response.ok(Map.of("tableARN", service.getTable(arn, namespace, name, region(headers)).getArn(),
                "configuration", service.getTableMaintenanceConfigurations(arn, namespace, name, region(headers)))).build();
    }

    @POST
    @Path("/tag/{resourceArn}")
    public Response tagResource(@Context HttpHeaders headers, @Encoded @PathParam("resourceArn") String resourceArn,
                                Map<String, Object> request) {
        service.tagResource(decode(resourceArn), request == null ? null : tags(request.get("tags")), region(headers));
        return Response.ok(Map.of()).build();
    }

    @DELETE
    @Path("/tag/{resourceArn}")
    public Response untagResource(@Context HttpHeaders headers, @Encoded @PathParam("resourceArn") String resourceArn,
                                  @QueryParam("tagKeys") List<String> tagKeys) {
        service.untagResource(decode(resourceArn), tagKeys, region(headers));
        return Response.noContent().build();
    }

    @GET
    @Path("/tag/{resourceArn}")
    public Response listTagsForResource(@Context HttpHeaders headers,
                                        @Encoded @PathParam("resourceArn") String resourceArn) {
        return Response.ok(Map.of("tags", service.listTagsForResource(decode(resourceArn), region(headers)))).build();
    }

    private Map<String, Object> bucketRepresentation(TableBucket bucket) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("arn", bucket.getArn());
        response.put("name", bucket.getName());
        response.put("createdAt", bucket.getCreatedAt());
        response.put("ownerAccountId", bucket.getOwnerAccountId());
        response.put("tableBucketId", bucket.getTableBucketId());
        putIfNotNull(response, "encryptionConfiguration", bucket.getEncryptionConfiguration());
        putIfNotNull(response, "storageClassConfiguration", bucket.getStorageClassConfiguration());
        return response;
    }

    private Map<String, Object> namespaceRepresentation(String tableBucketArn, Namespace namespace) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("namespace", List.of(namespace.getName()));
        response.put("tableBucketARN", tableBucketArn);
        response.put("createdAt", namespace.getCreatedAt());
        return response;
    }

    private Map<String, Object> namespaceSummary(String tableBucketArn, Namespace namespace) {
        Map<String, Object> response = namespaceRepresentation(tableBucketArn, namespace);
        response.put("createdBy", namespace.getOwnerAccountId());
        response.put("ownerAccountId", namespace.getOwnerAccountId());
        response.put("namespaceId", namespace.getNamespaceId());
        response.put("tableBucketId", namespace.getTableBucketId());
        return response;
    }

    private Map<String, Object> tableRepresentation(S3Table table) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("name", table.getName());
        response.put("type", "customer");
        response.put("tableARN", table.getArn());
        response.put("namespace", List.of(table.getNamespace()));
        response.put("versionToken", table.getVersionToken());
        putIfNotNull(response, "metadataLocation", table.getMetadataLocation());
        putIfNotNull(response, "warehouseLocation", table.getWarehouseLocation());
        response.put("createdAt", table.getCreatedAt());
        response.put("createdBy", table.getOwnerAccountId());
        response.put("modifiedAt", table.getModifiedAt());
        response.put("modifiedBy", table.getOwnerAccountId());
        response.put("ownerAccountId", table.getOwnerAccountId());
        response.put("format", table.getFormat());
        response.put("namespaceId", table.getNamespaceId());
        response.put("tableBucketId", table.getTableBucketId());
        return response;
    }

    private Map<String, Object> metadataLocationRepresentation(S3Table table) {
        Map<String, Object> response = new LinkedHashMap<>();
        putIfNotNull(response, "metadataLocation", table.getMetadataLocation());
        response.put("versionToken", table.getVersionToken());
        putIfNotNull(response, "warehouseLocation", table.getWarehouseLocation());
        return response;
    }

    private void putIfNotNull(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    /** Unlike an absent parameter, an explicitly blank page size is not an integer. */
    private static Integer listingPageSize(UriInfo uriInfo, String field) {
        String value = Pagination.rawQueryToken(uriInfo, field);
        if (value != null && value.isBlank()) {
            throw new AwsException("BadRequestException", field + " must be an integer.", 400);
        }
        return Pagination.parseMaxResults(value, field, "BadRequestException");
    }

    private String region(HttpHeaders headers) { return regionResolver.resolveRegion(headers); }
    private String decode(String value) { return value == null ? null : URLDecoder.decode(value, StandardCharsets.UTF_8); }
    private String string(Map<String, Object> value, String key) { return value == null ? null : (String) value.get(key); }

    private Map<String, String> tags(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }
        Map<String, String> result = new LinkedHashMap<>();
        map.forEach((key, entry) -> result.put(String.valueOf(key), entry instanceof String text ? text : null));
        return result;
    }

    private List<String> stringList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        list.forEach(entry -> result.add(String.valueOf(entry)));
        return result;
    }
}
