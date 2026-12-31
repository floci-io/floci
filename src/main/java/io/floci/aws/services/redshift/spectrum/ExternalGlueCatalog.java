package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.glue.model.Partition;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.iam.IamService;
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
 * names none. Floci does not support {@code CATALOG_ID}, so the catalog is the one of the account the last role of the
 * chain belongs to ({@link ExternalSchemaBinding#catalogAccountId}), which may be another than the cluster's.
 *
 * <p>A chain, a {@code CATALOG_ROLE} or a role of another account is always checked to be one Redshift can assume, as
 * the {@code IAM_ROLE} of a read is; with IAM enforcement on, so is any other role. Whether the role's policies allow
 * the Glue actions of a statement is not checked.
 */
@ApplicationScoped
public class ExternalGlueCatalog {

    private static final Logger LOG = Logger.getLogger(ExternalGlueCatalog.class);
    private static final String NOT_AUTHORIZED = "42501";

    /** The tables of a schema's Glue database, with the partitions of each. */
    record Listing(List<Table> tables, Map<String, List<Partition>> partitions) {
    }

    /** Why Redshift cannot assume a schema's catalog role, or nothing when it can. */
    @FunctionalInterface
    interface Access {

        Optional<String> refusal(ExternalSchemaBinding binding, RedshiftRoleCaller caller);
    }

    private final GlueService glue;
    private final Access access;

    @Inject
    public ExternalGlueCatalog(GlueService glue, IamService iamService, EmulatorConfig config) {
        this(glue, new IamAccess(iamService, config));
    }

    ExternalGlueCatalog(GlueService glue, Access access) {
        this.glue = glue;
        this.access = access;
    }

    public Database getDatabase(ExternalSchemaBinding binding, RedshiftRoleCaller caller) {
        authorize(binding, caller);
        return unchecked(binding, catalog -> catalog.getDatabase(binding.glueDatabase()));
    }

    public void createDatabase(ExternalSchemaBinding binding, RedshiftRoleCaller caller) {
        authorize(binding, caller);
        Database database = new Database();
        database.setName(binding.glueDatabase());
        unchecked(binding, catalog -> {
            catalog.createDatabase(database);
            return null;
        });
    }

    public Table getTable(ExternalSchemaBinding binding, RedshiftRoleCaller caller, String tableName) {
        authorize(binding, caller);
        return unchecked(binding, catalog -> catalog.getTable(binding.glueDatabase(), tableName));
    }

    public void createTable(ExternalSchemaBinding binding, RedshiftRoleCaller caller, Table table) {
        authorize(binding, caller);
        unchecked(binding, catalog -> {
            catalog.createTable(binding.glueDatabase(), table);
            return null;
        });
    }

    public List<Partition> getPartitions(ExternalSchemaBinding binding, RedshiftRoleCaller caller, String tableName) {
        authorize(binding, caller);
        return unchecked(binding, catalog -> catalog.getPartitions(binding.glueDatabase(), tableName));
    }

    /** The schema's tables and partitions, empty when Redshift cannot assume the role, which is checked once. */
    Listing listing(ExternalSchemaBinding binding, RedshiftRoleCaller caller) {
        Optional<String> refusal = refusal(binding, caller);
        if (refusal.isPresent()) {
            LOG.debugv("External schema {0} lists nothing: {1}", binding.schemaName(), refusal.get());
            return new Listing(List.of(), Map.of());
        }
        List<Table> tables = unchecked(binding, catalog -> catalog.getTables(binding.glueDatabase()));
        Map<String, List<Partition>> partitions = new LinkedHashMap<>();
        for (Table table : tables) {
            partitions.put(table.getName(),
                    unchecked(binding, catalog -> catalog.getPartitions(binding.glueDatabase(), table.getName())));
        }
        return new Listing(tables, partitions);
    }

    /**
     * Runs {@code body} on the schema's catalog without checking its role: for a statement whose role is already
     * checked, or for Floci's own bookkeeping, such as undoing a failed statement.
     */
    <T> T unchecked(ExternalSchemaBinding binding, Function<GlueService, T> body) {
        return RequestScopes.callAs(binding.catalogAccountId(), () -> body.apply(glue));
    }

    private Optional<String> refusal(ExternalSchemaBinding binding, RedshiftRoleCaller caller) {
        return RequestScopes.callAs(binding.catalogAccountId(), () -> access.refusal(binding, caller));
    }

    private void authorize(ExternalSchemaBinding binding, RedshiftRoleCaller caller) {
        Optional<String> refusal = refusal(binding, caller);
        if (refusal.isPresent()) {
            LOG.infov("Redshift may not read the Data Catalog for external schema {0}: {1}",
                    binding.schemaName(), refusal.get());
            throw new SpectrumSqlException(NOT_AUTHORIZED, refusal.get());
        }
    }

    private record IamAccess(IamService iamService, EmulatorConfig config) implements Access {

        @Override
        public Optional<String> refusal(ExternalSchemaBinding binding, RedshiftRoleCaller caller) {
            String roles = binding.catalogAccessRoleArn();
            boolean chained = !RedshiftRoleAccess.RoleChain.terminalRoleArn(roles).equals(roles);
            boolean crossAccount = !binding.catalogAccountId().equals(binding.accountId());
            if (!config.services().iam().enforcementEnabled() && binding.catalogRoleArn() == null && !chained
                    && !crossAccount) {
                return Optional.empty();
            }
            return RedshiftRoleAccess.chainRefusal(roles, iamService, caller);
        }
    }
}
