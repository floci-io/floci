package io.floci.aws.services.glue.iceberg;

import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.services.s3tables.S3TablesRouteFilter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.Encoded;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Amazon S3 Tables' Iceberg REST endpoint ({@code https://s3tables.<region>.amazonaws.com/iceberg}), under the
 * {@code /v1/{prefix}} prefix, {@code {prefix}} being a table bucket's URL-encoded ARN. {@code S3TablesRouteFilter}
 * moves requests signed for S3 Tables onto its internal prefix.
 *
 * <p>Under IAM enforcement each route is checked as the S3 Tables action AWS's S3 User Guide documents for it, from
 * the routes vendored in {@code aws/rest-routes.json}, before it reaches this controller.
 */
@Path(S3TablesRouteFilter.INTERNAL_PREFIX + GlueIcebergRouteFilter.ICEBERG_PATH + "/v1")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class S3TablesIcebergController {

    private final S3TablesIcebergCatalog catalog;

    @Inject
    public S3TablesIcebergController(S3TablesIcebergCatalog catalog) {
        this.catalog = catalog;
    }

    @GET
    @Path("/config")
    public ObjectNode getConfig(@QueryParam("warehouse") String warehouse) {
        return catalog.config(warehouse);
    }

    @GET
    @Path("/{prefix}/namespaces")
    public ObjectNode listNamespaces(@Encoded @PathParam("prefix") String prefix,
                                     @QueryParam("parent") String parent) {
        return catalog.listNamespaces(prefix, parent);
    }

    @POST
    @Path("/{prefix}/namespaces")
    public ObjectNode createNamespace(@Encoded @PathParam("prefix") String prefix, JsonNode request) {
        return catalog.createNamespace(prefix, request);
    }

    @GET
    @Path("/{prefix}/namespaces/{namespace}")
    public ObjectNode loadNamespaceMetadata(@Encoded @PathParam("prefix") String prefix,
                                            @PathParam("namespace") String namespace) {
        return catalog.loadNamespace(prefix, namespace);
    }

    @HEAD
    @Path("/{prefix}/namespaces/{namespace}")
    public Response namespaceExists(@Encoded @PathParam("prefix") String prefix,
                                    @PathParam("namespace") String namespace) {
        catalog.namespaceExists(prefix, namespace);
        return Response.noContent().build();
    }

    @DELETE
    @Path("/{prefix}/namespaces/{namespace}")
    public Response dropNamespace(@Encoded @PathParam("prefix") String prefix,
                                  @PathParam("namespace") String namespace) {
        catalog.dropNamespace(prefix, namespace);
        return Response.noContent().build();
    }

    @GET
    @Path("/{prefix}/namespaces/{namespace}/tables")
    public ObjectNode listTables(@Encoded @PathParam("prefix") String prefix,
                                 @PathParam("namespace") String namespace) {
        return catalog.listTables(prefix, namespace);
    }

    @POST
    @Path("/{prefix}/namespaces/{namespace}/tables")
    public ObjectNode createTable(@Encoded @PathParam("prefix") String prefix,
                                  @PathParam("namespace") String namespace, JsonNode request) {
        return catalog.createTable(prefix, namespace, request);
    }

    @GET
    @Path("/{prefix}/namespaces/{namespace}/tables/{table}")
    public ObjectNode loadTable(@Encoded @PathParam("prefix") String prefix, @PathParam("namespace") String namespace,
                                @PathParam("table") String table, @QueryParam("snapshots") String snapshots) {
        return catalog.loadTable(prefix, namespace, table, snapshots);
    }

    @HEAD
    @Path("/{prefix}/namespaces/{namespace}/tables/{table}")
    public Response tableExists(@Encoded @PathParam("prefix") String prefix, @PathParam("namespace") String namespace,
                                @PathParam("table") String table) {
        catalog.tableExists(prefix, namespace, table);
        return Response.noContent().build();
    }

    @POST
    @Path("/{prefix}/namespaces/{namespace}/tables/{table}")
    public ObjectNode updateTable(@Encoded @PathParam("prefix") String prefix, @PathParam("namespace") String namespace,
                                  @PathParam("table") String table, JsonNode request) {
        return catalog.commitTable(prefix, namespace, table, request);
    }

    @DELETE
    @Path("/{prefix}/namespaces/{namespace}/tables/{table}")
    public Response dropTable(@Encoded @PathParam("prefix") String prefix, @PathParam("namespace") String namespace,
                              @PathParam("table") String table, @QueryParam("purgeRequested") String purgeRequested) {
        catalog.dropTable(prefix, namespace, table, purgeRequested);
        return Response.noContent().build();
    }

    @POST
    @Path("/{prefix}/tables/rename")
    public Response renameTable(@Encoded @PathParam("prefix") String prefix, JsonNode request) {
        catalog.renameTable(prefix, request);
        return Response.noContent().build();
    }
}
