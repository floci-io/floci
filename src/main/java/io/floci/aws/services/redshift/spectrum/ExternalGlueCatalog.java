package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.glue.model.Partition;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.redshift.proxy.RedshiftRoleAccess;
import io.floci.aws.services.redshift.proxy.RedshiftRoleCaller;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * The Glue Data Catalog behind an external schema, reached as its {@code CATALOG_ROLE}, or its {@code IAM_ROLE} when it
 * names none. No statement gives Redshift a catalog ID with a role ARN, so the catalog is the one of the account the
 * last role of the chain belongs to ({@link ExternalSchemaBinding#catalogAccountId}), which may be another than the
 * cluster's.
 *
 * <p>With IAM enforcement on, a statement needs the Glue actions the Redshift guide's "Controlling access to the AWS
 * Glue Data Catalog" gives it, on the resources the same Glue request made directly needs them on. A chain, or a
 * {@code CATALOG_ROLE}, is always checked to be one Redshift can assume, as the {@code IAM_ROLE} of a read is.
 */
@ApplicationScoped
public class ExternalGlueCatalog {

    private static final Logger LOG = Logger.getLogger(ExternalGlueCatalog.class);
    private static final String NOT_AUTHORIZED = "42501";

    /** Why a role may not make a Glue request, or nothing when it may. */
    @FunctionalInterface
    interface Access {
        Optional<String> refusal(ExternalSchemaBinding binding, RedshiftRoleCaller caller, String operation,
                                 Map<String, ?> request);
    }

    private final GlueService glue;
    private final Access access;

    @Inject
    public ExternalGlueCatalog(GlueService glue, IamService iamService, RoleResourceAccessAuthorizer roleAccess,
                               RegionResolver regionResolver, EmulatorConfig config) {
        this(glue, (binding, caller, operation, request) ->
                refusal(iamService, roleAccess, regionResolver, config, binding, caller, operation, request));
    }

    private ExternalGlueCatalog(GlueService glue, Access access) {
        this.glue = glue;
        this.access = access;
    }

    /** A catalog whose roles are not checked. */
    static ExternalGlueCatalog unchecked(GlueService glue) {
        return new ExternalGlueCatalog(glue, (binding, caller, operation, request) -> Optional.empty());
    }

    public Database getDatabase(ExternalSchemaBinding binding, RedshiftRoleCaller caller) {
        authorize(binding, caller, "GetDatabase", Map.of("Name", binding.glueDatabase()));
        return unchecked(binding, catalog -> catalog.getDatabase(binding.glueDatabase()));
    }

    public void createDatabase(ExternalSchemaBinding binding, RedshiftRoleCaller caller) {
        authorize(binding, caller, "CreateDatabase", Map.of("DatabaseInput", Map.of("Name", binding.glueDatabase())));
        Database database = new Database();
        database.setName(binding.glueDatabase());
        unchecked(binding, catalog -> {
            catalog.createDatabase(database);
            return null;
        });
    }

    public Table getTable(ExternalSchemaBinding binding, RedshiftRoleCaller caller, String tableName) {
        authorize(binding, caller, "GetTable", Map.of("DatabaseName", binding.glueDatabase(), "Name", tableName));
        return unchecked(binding, catalog -> catalog.getTable(binding.glueDatabase(), tableName));
    }

    public void createTable(ExternalSchemaBinding binding, RedshiftRoleCaller caller, Table table) {
        authorize(binding, caller, "CreateTable",
                Map.of("DatabaseName", binding.glueDatabase(), "TableInput", Map.of("Name", table.getName())));
        unchecked(binding, catalog -> {
            catalog.createTable(binding.glueDatabase(), table);
            return null;
        });
    }

    public List<Partition> getPartitions(ExternalSchemaBinding binding, RedshiftRoleCaller caller, String tableName) {
        authorize(binding, caller, "GetPartitions", partitionsRequest(binding, tableName));
        return unchecked(binding, catalog -> catalog.getPartitions(binding.glueDatabase(), tableName));
    }

    /** The tables the role may list, none when it may not. */
    public List<Table> listableTables(ExternalSchemaBinding binding, RedshiftRoleCaller caller) {
        return refusal(binding, caller, "GetTables", Map.of("DatabaseName", binding.glueDatabase())).isPresent()
                ? List.of() : unchecked(binding, catalog -> catalog.getTables(binding.glueDatabase()));
    }

    /** The partitions of a table the role may list, none when it may not. */
    public List<Partition> listablePartitions(ExternalSchemaBinding binding, RedshiftRoleCaller caller,
                                              String tableName) {
        return refusal(binding, caller, "GetPartitions", partitionsRequest(binding, tableName)).isPresent()
                ? List.of() : unchecked(binding, catalog -> catalog.getPartitions(binding.glueDatabase(), tableName));
    }

    public void requireMayDeleteTable(ExternalSchemaBinding binding, RedshiftRoleCaller caller, String tableName) {
        authorize(binding, caller, "DeleteTable", Map.of("DatabaseName", binding.glueDatabase(), "Name", tableName));
    }

    public void requireMayCreatePartitions(ExternalSchemaBinding binding, RedshiftRoleCaller caller, String tableName,
                                           List<Partition> partitions) {
        authorize(binding, caller, "BatchCreatePartition", Map.of("DatabaseName", binding.glueDatabase(),
                "TableName", tableName, "PartitionInputList",
                partitions.stream().map(partition -> Map.of("Values", partition.getValues())).toList()));
    }

    /**
     * Runs {@code body} on the schema's catalog without checking its role: for a request already authorized, or one
     * Floci makes for its own bookkeeping that Redshift asks no permission for, such as undoing a failed statement.
     */
    <T> T unchecked(ExternalSchemaBinding binding, Function<GlueService, T> body) {
        return RequestScopes.callAs(binding.catalogAccountId(), () -> body.apply(glue));
    }

    private static Map<String, ?> partitionsRequest(ExternalSchemaBinding binding, String tableName) {
        return Map.of("DatabaseName", binding.glueDatabase(), "TableName", tableName);
    }

    private void authorize(ExternalSchemaBinding binding, RedshiftRoleCaller caller, String operation,
                           Map<String, ?> request) {
        Optional<String> refusal = refusal(binding, caller, operation, request);
        if (refusal.isPresent()) {
            throw new SpectrumSqlException(NOT_AUTHORIZED, refusal.get());
        }
    }

    private Optional<String> refusal(ExternalSchemaBinding binding, RedshiftRoleCaller caller, String operation,
                                     Map<String, ?> request) {
        Optional<String> refusal = RequestScopes.callAs(binding.catalogAccountId(),
                () -> access.refusal(binding, caller, operation, request));
        refusal.ifPresent(reason -> LOG.infov("Redshift may not call Glue {0} for external schema {1}: {2}",
                operation, binding.schemaName(), reason));
        return refusal;
    }

    private static Optional<String> refusal(IamService iamService, RoleResourceAccessAuthorizer roleAccess,
                                            RegionResolver regionResolver, EmulatorConfig config,
                                            ExternalSchemaBinding binding, RedshiftRoleCaller caller,
                                            String operation, Map<String, ?> request) {
        boolean enforced = config.services().iam().enforcementEnabled();
        String roles = binding.catalogAccessRoleArn();
        String lastRole = RedshiftRoleAccess.RoleChain.terminalRoleArn(roles);
        if (enforced || binding.catalogRoleArn() != null || !lastRole.equals(roles)) {
            Optional<String> chainRefusal = RedshiftRoleAccess.chainRefusal(roles, iamService, caller);
            if (chainRefusal.isPresent()) {
                return chainRefusal;
            }
        }
        if (!enforced) {
            return Optional.empty();
        }
        return roleAccess.requestRefusal(lastRole, "glue:" + operation,
                SentRequest.json(JacksonConfig.jsonMapper().valueToTree(request)),
                AwsArnUtils.parse(lastRole).partition(), regionResolver.getRegion(), binding.catalogAccountId());
    }
}
