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

import java.util.LinkedHashMap;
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
 * Glue Data Catalog" gives it, on the resources the same Glue request made directly needs them on. A chain, a
 * {@code CATALOG_ROLE} or a role of another account is always checked to be one Redshift can assume, as the
 * {@code IAM_ROLE} of a read is.
 */
@ApplicationScoped
public class ExternalGlueCatalog {

    private static final Logger LOG = Logger.getLogger(ExternalGlueCatalog.class);
    private static final String NOT_AUTHORIZED = "42501";

    /** The tables of a schema's Glue database its role may list, with the partitions of each it may list. */
    record Listing(List<Table> tables, Map<String, List<Partition>> partitions) {
    }

    /** Why a schema's catalog role may not be used, or nothing when it may. */
    private interface Access {

        /** Why Redshift cannot assume the role. */
        Optional<String> chainRefusal(ExternalSchemaBinding binding, RedshiftRoleCaller caller);

        /** Why the role, once assumed, may not make {@code request}. */
        Optional<String> requestRefusal(ExternalSchemaBinding binding, String operation, Map<String, ?> request);
    }

    private final GlueService glue;
    private final Access access;

    @Inject
    public ExternalGlueCatalog(GlueService glue, IamService iamService, RoleResourceAccessAuthorizer roleAccess,
                               RegionResolver regionResolver, EmulatorConfig config) {
        this(glue, new IamAccess(iamService, roleAccess, regionResolver, config));
    }

    private ExternalGlueCatalog(GlueService glue, Access access) {
        this.glue = glue;
        this.access = access;
    }

    /** A catalog whose roles are not checked, for tests: the beans are all given the checked one. */
    static ExternalGlueCatalog unchecked(GlueService glue) {
        return new ExternalGlueCatalog(glue, new Access() {
            @Override
            public Optional<String> chainRefusal(ExternalSchemaBinding binding, RedshiftRoleCaller caller) {
                return Optional.empty();
            }

            @Override
            public Optional<String> requestRefusal(ExternalSchemaBinding binding, String operation,
                                                   Map<String, ?> request) {
                return Optional.empty();
            }
        });
    }

    public Database getDatabase(ExternalSchemaBinding binding, RedshiftRoleCaller caller) {
        authorize(binding, caller, "GetDatabase", Map.of("Name", databaseName(binding)));
        return unchecked(binding, catalog -> catalog.getDatabase(binding.glueDatabase()));
    }

    public void createDatabase(ExternalSchemaBinding binding, RedshiftRoleCaller caller) {
        authorize(binding, caller, "CreateDatabase", Map.of("DatabaseInput", Map.of("Name", databaseName(binding))));
        Database database = new Database();
        database.setName(binding.glueDatabase());
        unchecked(binding, catalog -> {
            catalog.createDatabase(database);
            return null;
        });
    }

    public Table getTable(ExternalSchemaBinding binding, RedshiftRoleCaller caller, String tableName) {
        authorize(binding, caller, "GetTable", Map.of("DatabaseName", databaseName(binding), "Name", GlueService.normalizeName(tableName)));
        return unchecked(binding, catalog -> catalog.getTable(binding.glueDatabase(), tableName));
    }

    public void createTable(ExternalSchemaBinding binding, RedshiftRoleCaller caller, Table table) {
        authorize(binding, caller, "CreateTable",
                Map.of("DatabaseName", databaseName(binding), "TableInput", Map.of("Name", GlueService.normalizeName(table.getName()))));
        unchecked(binding, catalog -> {
            catalog.createTable(binding.glueDatabase(), table);
            return null;
        });
    }

    public List<Partition> getPartitions(ExternalSchemaBinding binding, RedshiftRoleCaller caller, String tableName) {
        authorize(binding, caller, "GetPartitions", partitionsRequest(binding, tableName));
        return unchecked(binding, catalog -> catalog.getPartitions(binding.glueDatabase(), tableName));
    }

    /**
     * What the role may list, empty where it may not. The role is assumed once for the whole listing, while each
     * table's partitions are a request of their own.
     */
    Listing listing(ExternalSchemaBinding binding, RedshiftRoleCaller caller) {
        Optional<String> chainRefusal = RequestScopes.callAs(binding.catalogAccountId(),
                () -> access.chainRefusal(binding, caller));
        if (chainRefusal.isPresent()) {
            LOG.debugv("External schema {0} lists nothing: {1}", binding.schemaName(), chainRefusal.get());
            return new Listing(List.of(), Map.of());
        }
        if (!mayList(binding, "GetTables", Map.of("DatabaseName", databaseName(binding)))) {
            return new Listing(List.of(), Map.of());
        }
        List<Table> tables = unchecked(binding, catalog -> catalog.getTables(binding.glueDatabase()));
        Map<String, List<Partition>> partitions = new LinkedHashMap<>();
        for (Table table : tables) {
            String name = table.getName();
            partitions.put(name, mayList(binding, "GetPartitions", partitionsRequest(binding, name))
                    ? unchecked(binding, catalog -> catalog.getPartitions(binding.glueDatabase(), name)) : List.of());
        }
        return new Listing(tables, partitions);
    }

    public void requireMayDeleteTable(ExternalSchemaBinding binding, RedshiftRoleCaller caller, String tableName) {
        authorize(binding, caller, "DeleteTable", Map.of("DatabaseName", databaseName(binding), "Name", GlueService.normalizeName(tableName)));
    }

    public void requireMayCreatePartitions(ExternalSchemaBinding binding, RedshiftRoleCaller caller, String tableName,
                                           List<Partition> partitions) {
        authorize(binding, caller, "BatchCreatePartition", Map.of("DatabaseName", databaseName(binding),
                "TableName", GlueService.normalizeName(tableName), "PartitionInputList",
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
        return Map.of("DatabaseName", databaseName(binding), "TableName", GlueService.normalizeName(tableName));
    }

    /** The database's name as Glue stores it, which is the one an ARN in a policy carries. */
    private static String databaseName(ExternalSchemaBinding binding) {
        return GlueService.normalizeName(binding.glueDatabase());
    }

    private boolean mayList(ExternalSchemaBinding binding, String operation, Map<String, ?> request) {
        Optional<String> refusal = RequestScopes.callAs(binding.catalogAccountId(),
                () -> access.requestRefusal(binding, operation, request));
        refusal.ifPresent(reason -> LOG.debugv("Glue {0} lists nothing for external schema {1}: {2}",
                operation, binding.schemaName(), reason));
        return refusal.isEmpty();
    }

    private void authorize(ExternalSchemaBinding binding, RedshiftRoleCaller caller, String operation,
                           Map<String, ?> request) {
        Optional<String> refusal = RequestScopes.callAs(binding.catalogAccountId(),
                () -> access.chainRefusal(binding, caller)
                        .or(() -> access.requestRefusal(binding, operation, request)));
        if (refusal.isPresent()) {
            LOG.infov("Redshift may not call Glue {0} for external schema {1}: {2}",
                    operation, binding.schemaName(), refusal.get());
            throw new SpectrumSqlException(NOT_AUTHORIZED, refusal.get());
        }
    }

    private record IamAccess(IamService iamService, RoleResourceAccessAuthorizer roleAccess,
                             RegionResolver regionResolver, EmulatorConfig config) implements Access {

        @Override
        public Optional<String> chainRefusal(ExternalSchemaBinding binding, RedshiftRoleCaller caller) {
            String roles = binding.catalogAccessRoleArn();
            boolean chained = !RedshiftRoleAccess.RoleChain.terminalRoleArn(roles).equals(roles);
            boolean crossAccount = !binding.catalogAccountId().equals(binding.accountId());
            if (!enforced() && binding.catalogRoleArn() == null && !chained && !crossAccount) {
                return Optional.empty();
            }
            return RedshiftRoleAccess.chainRefusal(roles, iamService, caller);
        }

        @Override
        public Optional<String> requestRefusal(ExternalSchemaBinding binding, String operation,
                                               Map<String, ?> request) {
            if (!enforced()) {
                return Optional.empty();
            }
            String lastRole = RedshiftRoleAccess.RoleChain.terminalRoleArn(binding.catalogAccessRoleArn());
            return roleAccess.requestRefusal(lastRole, "glue:" + operation,
                    SentRequest.json(JacksonConfig.jsonMapper().valueToTree(request)),
                    AwsArnUtils.parse(lastRole).partition(), regionResolver.getRegion(), binding.catalogAccountId());
        }

        private boolean enforced() {
            return config.services().iam().enforcementEnabled();
        }
    }
}
