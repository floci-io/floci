package io.floci.aws.services.glue.iceberg;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.s3tables.S3TablesService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Supplier;

/**
 * The Iceberg REST catalog Amazon S3 Tables serves at {@code /iceberg}: the warehouse is a table bucket's ARN, and the
 * path prefix that ARN URL-encoded. The bucket's namespaces and tables are its own ({@link S3TablesIcebergStore}), in
 * the caller's account and the Region the request is signed for, as S3 Tables' API reads a table bucket ARN, and every
 * operation but a rename, which AWS Glue's endpoint does not serve, is {@link GlueIcebergCatalog}'s, which checks and
 * writes commits for AWS Glue's endpoint too.
 *
 * <p>S3 Tables decides where a table lives and deletes its data with it, so a create is never staged, a commit never
 * creates the table, and a drop always purges; a request asking otherwise is refused rather than half served. Its
 * errors are S3 Tables' own where they differ from Glue's: a missing table is {@code no_such_table}, with S3 Tables'
 * message.
 */
@ApplicationScoped
public class S3TablesIcebergCatalog {

    static final String SINGLE_LEVEL_NAMESPACES = "Amazon S3 Tables supports single-level namespaces only";

    private static final String S3TABLES = "s3tables";
    private static final String NO_SUCH_TABLE = "no_such_table";
    private static final String BUCKET_RESOURCE = "bucket/";
    static final String NO_STAGED_CREATE = "Amazon S3 Tables does not support staged table creation "
            + "(stage-create): create the table, then commit to it";
    /** The REST routes the endpoint answers, as {@code GetConfig}'s {@code endpoints} names them. */
    private static final List<String> ENDPOINTS = GlueIcebergCatalog.endpoints(
            "HEAD /v1/{prefix}/namespaces/{namespace}",
            "POST /v1/{prefix}/tables/rename");

    private final GlueIcebergCatalog catalog;
    private final S3TablesService s3Tables;
    private final RegionResolver regionResolver;
    private final ObjectMapper mapper;

    @Inject
    public S3TablesIcebergCatalog(GlueIcebergCatalog catalog, S3TablesService s3Tables, RegionResolver regionResolver,
                                  ObjectMapper mapper) {
        this.catalog = catalog;
        this.s3Tables = s3Tables;
        this.regionResolver = regionResolver;
        this.mapper = mapper;
    }

    /** The configuration of the table bucket {@code warehouse} names: its URL-encoded ARN as the prefix. */
    ObjectNode config(String warehouse) {
        if (warehouse == null || warehouse.isBlank()) {
            throw IcebergRestException.badRequest("The warehouse is required: the ARN of a table bucket");
        }
        AwsArnUtils.Arn bucket = existingBucket(bucketArn(warehouse));
        ObjectNode config = mapper.createObjectNode();
        config.putObject("defaults");
        config.putObject("overrides").put("prefix", arnPrefix(bucket.toString()));
        ArrayNode endpoints = config.putArray("endpoints");
        ENDPOINTS.forEach(endpoints::add);
        return config;
    }

    ObjectNode listNamespaces(String prefix, String parent) {
        return catalog.listNamespaces(store(prefix), SINGLE_LEVEL_NAMESPACES, parent);
    }

    ObjectNode createNamespace(String prefix, JsonNode request) {
        return catalog.createNamespace(store(prefix), SINGLE_LEVEL_NAMESPACES, request);
    }

    ObjectNode loadNamespace(String prefix, String namespace) {
        return catalog.loadNamespace(store(prefix), SINGLE_LEVEL_NAMESPACES, namespace);
    }

    void namespaceExists(String prefix, String namespace) {
        catalog.namespaceExists(store(prefix), SINGLE_LEVEL_NAMESPACES, namespace);
    }

    void dropNamespace(String prefix, String namespace) {
        catalog.dropNamespace(store(prefix), SINGLE_LEVEL_NAMESPACES, namespace);
    }

    ObjectNode listTables(String prefix, String namespace) {
        return catalog.listTables(store(prefix), SINGLE_LEVEL_NAMESPACES, namespace);
    }

    ObjectNode createTable(String prefix, String namespace, JsonNode request) {
        IcebergCatalogStore store = store(prefix);
        GlueIcebergCatalog.requireBody(request);
        JsonNode stageCreate = request.path("stage-create");
        if (stageCreate.isMissingNode() || stageCreate.isNull()) {
            throw new IcebergRestException(400, "required_field_is_null",
                    "stage-create is a required field and cannot be null");
        }
        if (!stageCreate.isBoolean()) {
            throw IcebergRestException.badRequest("Cannot parse to a boolean value: stage-create: " + stageCreate);
        }
        if (stageCreate.booleanValue()) {
            throw IcebergRestException.badRequest(NO_STAGED_CREATE);
        }
        return catalog.createTable(store, SINGLE_LEVEL_NAMESPACES, namespace, request);
    }

    /** Loads the table; one S3 Tables holds without a metadata location yet is refused as an invalid location. */
    ObjectNode loadTable(String prefix, String namespace, String table, String snapshots) {
        IcebergCatalogStore store = store(prefix);
        try {
            return s3TablesErrors(() -> catalog.loadTable(store, SINGLE_LEVEL_NAMESPACES, namespace, table,
                    snapshots));
        } catch (IcebergRestException e) {
            if (NO_SUCH_TABLE.equals(e.type()) && store.table(namespace, table)
                    .filter(stored -> stored.metadataLocation() == null)
                    .isPresent()) {
                throw new IcebergRestException(400, "invalid_metadata_location",
                        "The specified metadata location is not valid.");
            }
            throw e;
        }
    }

    void tableExists(String prefix, String namespace, String table) {
        IcebergCatalogStore store = store(prefix);
        s3TablesErrors(() -> catalog.tableExists(store, SINGLE_LEVEL_NAMESPACES, namespace, table));
    }

    /**
     * Commits to the table. A commit requiring {@code assert-create} of a table S3 Tables does not hold is the second
     * half of a staged create, and is refused as one: only a create makes a table, a commit fills one.
     */
    ObjectNode commitTable(String prefix, String namespace, String table, JsonNode request) {
        IcebergCatalogStore store = store(prefix);
        return s3TablesErrors(() -> catalog.commitTable(store, SINGLE_LEVEL_NAMESPACES, NO_STAGED_CREATE, namespace,
                table, request));
    }

    /** Drops the table with its data and metadata, as S3 Tables' DeleteTable does; only a purge asks for that. */
    void dropTable(String prefix, String namespace, String table, String purgeRequested) {
        IcebergCatalogStore store = store(prefix);
        if (!Boolean.parseBoolean(purgeRequested)) {
            throw IcebergRestException.badRequest("Amazon S3 Tables deletes a table's data with the table: drop it "
                    + "with purgeRequested=true");
        }
        s3TablesErrors(() -> catalog.dropTable(store, SINGLE_LEVEL_NAMESPACES, namespace, table));
    }

    /**
     * Renames the table a {@code RenameTableRequest}'s {@code source} names to its {@code destination}, in the same
     * namespace or another of the bucket's, as S3 Tables' {@code RenameTable} does: the table keeps its warehouse, and
     * so its metadata.
     */
    void renameTable(String prefix, JsonNode request) {
        S3TablesIcebergStore store = store(prefix);
        GlueIcebergCatalog.requireBody(request);
        TableIdentifier source = identifier(request, "source");
        TableIdentifier destination = identifier(request, "destination");
        s3TablesErrors(() -> store.rename(source.namespace(), source.name(), destination.namespace(),
                destination.name()));
    }

    private record TableIdentifier(String namespace, String name) {
    }

    /** The table {@code field} of a request names: a namespace of one level and a name. */
    private static TableIdentifier identifier(JsonNode request, String field) {
        JsonNode namespace = request.path(field).path("namespace");
        JsonNode name = request.path(field).path("name");
        if (namespace.isArray() && namespace.size() > 1) {
            throw IcebergRestException.badRequest(SINGLE_LEVEL_NAMESPACES);
        }
        if (!namespace.isArray() || namespace.size() != 1 || !namespace.get(0).isString()
                || JsonNodes.asText(namespace.get(0)).isBlank() || !name.isString() || JsonNodes.asText(name).isBlank()) {
            throw IcebergRestException.badRequest("Invalid " + field + " table: a namespace and a name are required");
        }
        return new TableIdentifier(GlueIcebergCatalog.namespace(JsonNodes.asText(namespace.get(0)),
                SINGLE_LEVEL_NAMESPACES), JsonNodes.asText(name));
    }

    private static void s3TablesErrors(Runnable operation) {
        s3TablesErrors(() -> {
            operation.run();
            return null;
        });
    }

    /** {@code operation}'s result, a missing table answered as S3 Tables' {@code no_such_table}. */
    private static <T> T s3TablesErrors(Supplier<T> operation) {
        try {
            return operation.get();
        } catch (IcebergRestException e) {
            if (IcebergRestException.NO_SUCH_TABLE.equals(e.type())) {
                throw new IcebergRestException(404, NO_SUCH_TABLE, "The specified table does not exist.");
            }
            throw e;
        }
    }

    /** The store of the table bucket a request's {@code {prefix}}, its URL-encoded ARN, names. */
    private S3TablesIcebergStore store(String prefix) {
        AwsArnUtils.Arn bucket = existingBucket(prefixArn(prefix));
        return new S3TablesIcebergStore(s3Tables, bucket.toString(), regionResolver.getRegion(), true);
    }

    /** The table bucket ARN a path's {@code {prefix}} encodes. */
    static AwsArnUtils.Arn prefixArn(String prefix) {
        try {
            return bucketArn(URLDecoder.decode(prefix, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw notABucket(prefix);
        }
    }

    /** The path {@code {prefix}} that names the table bucket {@code arn}: the ARN URL-encoded. */
    public static String arnPrefix(String arn) {
        return URLEncoder.encode(arn, StandardCharsets.UTF_8);
    }

    /** The table bucket ARN {@code value} is, refused when it is no table bucket's ARN. */
    static AwsArnUtils.Arn bucketArn(String value) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(value);
        } catch (IllegalArgumentException e) {
            throw notABucket(value);
        }
        String bucket = arn.resource().startsWith(BUCKET_RESOURCE)
                ? arn.resource().substring(BUCKET_RESOURCE.length()) : "";
        if (!S3TABLES.equals(arn.service()) || arn.region().isBlank() || arn.accountId().isBlank()
                || bucket.isEmpty() || bucket.indexOf('/') >= 0) {
            throw notABucket(value);
        }
        return arn;
    }

    /**
     * {@code bucket}, once S3 Tables holds it for the caller in the Region the request is signed for; an Iceberg error
     * otherwise, an ARN naming another Region or account included.
     */
    private AwsArnUtils.Arn existingBucket(AwsArnUtils.Arn bucket) {
        try {
            s3Tables.getTableBucket(bucket.toString(), regionResolver.getRegion());
        } catch (AwsException e) {
            if ("NotFoundException".equals(e.getErrorCode())) {
                throw new IcebergRestException(404, "NoSuchWarehouseException",
                        "Table bucket does not exist: " + bucket);
            }
            throw e;
        }
        return bucket;
    }

    private static IcebergRestException notABucket(String value) {
        return IcebergRestException.badRequest("Not a table bucket ARN: " + value);
    }
}
