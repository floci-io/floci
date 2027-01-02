package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Partition;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.redshift.proxy.RedshiftRoleCaller;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ExternalGlueCatalogTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/R";
    private static final String CATALOG_ROLE = "arn:aws:iam::000000000000:role/Catalog";
    private static final RedshiftRoleCaller CALLER = caller(ROLE, CATALOG_ROLE);

    private final GlueService glue = mock(GlueService.class);
    private final IamService iam = mock(IamService.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
    private final RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
    private final RegionResolver regionResolver = mock(RegionResolver.class);
    private final ExternalGlueCatalog catalog = new ExternalGlueCatalog(glue, iam, config, roleAccess, regionResolver,
            new ExternalStatementParser());

    @BeforeEach
    void setUp() {
        IamRole role = mock(IamRole.class);
        when(role.getArn()).thenReturn(ROLE);
        IamRole catalogRole = mock(IamRole.class);
        when(catalogRole.getArn()).thenReturn(CATALOG_ROLE);
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Service\":\"redshift.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";
        when(role.getAssumeRolePolicyDocument()).thenReturn(trust);
        when(catalogRole.getAssumeRolePolicyDocument()).thenReturn(trust);
        when(iam.findRole(ACCOUNT, "R")).thenReturn(Optional.of(role));
        when(iam.findRole(ACCOUNT, "Catalog")).thenReturn(Optional.of(catalogRole));
    }

    @Test
    void withoutEnforcementASingleDataRoleOfTheClustersAccountIsNotChecked() {
        Table table = new Table();
        when(glue.getTable("sales", "orders")).thenReturn(table);

        assertEquals(table, catalog.getTable(binding(null), caller(), "orders"));

        verifyNoInteractions(iam);
    }

    @Test
    void aSingleRoleOfAnotherAccountNeverReachesThatAccountsCatalogWithoutEnforcement() {
        String otherRole = "arn:aws:iam::111122223333:role/R";
        ExternalSchemaBinding crossAccount = new ExternalSchemaBinding(ACCOUNT, ACCOUNT + ":c", "dev", "lake", "sales",
                otherRole);
        RedshiftRoleCaller caller = caller(otherRole);
        Table table = new Table();
        table.setName("orders");

        assertRefused(() -> catalog.getDatabase(crossAccount, caller));
        assertRefused(() -> catalog.createDatabase(crossAccount, caller));
        assertRefused(() -> catalog.createTable(crossAccount, caller, table));
        assertRefused(() -> catalog.getTable(crossAccount, caller, "orders"));
        assertRefused(() -> catalog.getPartitions(crossAccount, caller, "orders"));
        assertEquals(List.of(), catalog.listing(crossAccount, caller).tables());
        verifyNoInteractions(glue);
    }

    @Test
    void aCatalogRoleTheClusterDoesNotHaveIsRefusedWithoutEnforcement() {
        SpectrumSqlException refused = assertThrows(SpectrumSqlException.class,
                () -> catalog.getTable(binding(CATALOG_ROLE), caller(ROLE), "orders"));

        assertEquals("42501", refused.sqlState());
        assertThat(refused.getMessage(), containsString("not associated"));
        verifyNoInteractions(glue);
    }

    @Test
    void withEnforcementTheDataRoleOfASchemaWithoutACatalogRoleIsChecked() {
        enforce();

        catalog.getDatabase(binding(null), CALLER);

        verify(iam).findRole(ACCOUNT, "R");
        assertRefused(() -> catalog.getDatabase(binding(null), caller(CATALOG_ROLE)));
    }

    @Test
    void withEnforcementTheCatalogRoleMustBeAllowedTheGlueActionsTheGuideGivesTheStatement() {
        enforce();
        when(regionResolver.getRegion()).thenReturn("us-east-1");
        when(regionResolver.partitionForRegion("us-east-1")).thenReturn("aws");
        when(roleAccess.resourceRefusal(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Optional.empty());
        String table = "arn:aws:glue:us-east-1:" + ACCOUNT + ":table/sales/orders";
        when(roleAccess.resourceRefusal(CATALOG_ROLE, "glue:DeleteTable", table, "us-east-1"))
                .thenReturn(Optional.of("not allowed glue:DeleteTable"));
        ExternalStatement.DropTable drop = new ExternalStatement.DropTable("lake", "orders", false, false);

        SpectrumSqlException refused = assertThrows(SpectrumSqlException.class,
                () -> catalog.authorizeStatement(drop, binding(CATALOG_ROLE), CALLER));

        assertEquals("42501", refused.sqlState());
        assertThat(refused.getMessage(), containsString("glue:DeleteTable"));
        verify(roleAccess).resourceRefusal(CATALOG_ROLE, "glue:DeleteTable",
                "arn:aws:glue:us-east-1:" + ACCOUNT + ":catalog", "us-east-1");
        verifyNoInteractions(glue);
    }

    @Test
    void withoutEnforcementNoGlueActionOfAStatementIsChecked() {
        catalog.authorizeStatement(new ExternalStatement.DropTable("lake", "orders", false, false), binding(null),
                caller());

        verifyNoInteractions(roleAccess, glue);
    }

    @Test
    void theRoleIsCheckedToBeOneRedshiftCanAssumeBeforeItsGlueActions() {
        assertRefused(() -> catalog.authorizeStatement(new ExternalStatement.DropTable("lake", "orders", false, false),
                binding(CATALOG_ROLE), caller(ROLE)));

        verifyNoInteractions(roleAccess);
    }

    @Test
    void listingHoldsTheTablesAndTheirPartitions() {
        Partition partition = new Partition();
        listTables("orders");
        when(glue.getPartitions("sales", "orders")).thenReturn(List.of(partition));

        ExternalGlueCatalog.Listing listing = catalog.listing(binding(CATALOG_ROLE), CALLER);

        assertEquals(1, listing.tables().size());
        assertEquals(Map.of("orders", List.of(partition)), listing.partitions());
    }

    @Test
    void listingVerifiesTheRoleOnceHoweverManyTablesThereAre() {
        enforce();
        listTables("orders", "customers", "returns");

        catalog.listing(binding(CATALOG_ROLE), CALLER);

        verify(iam, times(1)).findRole(ACCOUNT, "Catalog");
    }

    @Test
    void listingShowsNothingWhenTheRoleCannotBeAssumed() {
        assertEquals(List.of(), catalog.listing(binding(CATALOG_ROLE), caller(ROLE)).tables());
        verifyNoInteractions(glue);
    }

    private void listTables(String... names) {
        List<Table> tables = Stream.of(names).map(name -> {
            Table table = new Table();
            table.setName(name);
            return table;
        }).toList();
        when(glue.getTables("sales")).thenReturn(tables);
    }

    private void enforce() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
    }

    private static void assertRefused(Runnable statement) {
        SpectrumSqlException refused = assertThrows(SpectrumSqlException.class, statement::run);
        assertEquals("42501", refused.sqlState());
    }

    private static RedshiftRoleCaller caller(String... associated) {
        return new SpectrumSession(ACCOUNT, ACCOUNT + ":c", "dev", List.of(associated), false).roleCaller();
    }

    private static ExternalSchemaBinding binding(String catalogRole) {
        return new ExternalSchemaBinding(ACCOUNT, ACCOUNT + ":c", "dev", "lake", "sales", ROLE, catalogRole);
    }
}
