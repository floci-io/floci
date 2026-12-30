package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SentRequest;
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
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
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
    private final RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
    private final RegionResolver regions = mock(RegionResolver.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
    private final ExternalGlueCatalog catalog = new ExternalGlueCatalog(glue, iam, roleAccess, regions, config);

    @BeforeEach
    void setUp() {
        when(regions.getRegion()).thenReturn("us-east-1");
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
        when(roleAccess.requestRefusal(any(), any(), any(), any(), any(), any())).thenReturn(Optional.empty());
    }

    @Test
    void withoutEnforcementTheDataRoleNeedsNoGluePermission() {
        Table table = new Table();
        when(glue.getTable("sales", "orders")).thenReturn(table);

        assertEquals(table, catalog.getTable(binding(null), caller(), "orders"));

        verifyNoInteractions(roleAccess);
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
        assertRefused(() -> catalog.requireMayDeleteTable(crossAccount, caller, "orders"));
        assertRefused(() -> catalog.requireMayCreatePartitions(crossAccount, caller, "orders", List.of()));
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
    void withEnforcementTheCatalogRoleMakesTheRequest() {
        enforce();

        catalog.getTable(binding(CATALOG_ROLE), CALLER, "orders");

        ArgumentCaptor<SentRequest> request = ArgumentCaptor.forClass(SentRequest.class);
        verify(roleAccess).requestRefusal(eq(CATALOG_ROLE), eq("glue:GetTable"), request.capture(), eq("aws"),
                eq("us-east-1"), eq(ACCOUNT));
        assertEquals("sales", request.getValue().body().path("DatabaseName").asString());
        assertEquals("orders", request.getValue().body().path("Name").asString());
    }

    @Test
    void theRequestNamesTheDatabaseAndTableAsGlueStoresThem() {
        enforce();
        ExternalSchemaBinding mixedCase = new ExternalSchemaBinding(ACCOUNT, ACCOUNT + ":c", "dev", "lake", "Sales",
                ROLE, CATALOG_ROLE);

        catalog.getTable(mixedCase, CALLER, "Orders");

        ArgumentCaptor<SentRequest> request = ArgumentCaptor.forClass(SentRequest.class);
        verify(roleAccess).requestRefusal(eq(CATALOG_ROLE), eq("glue:GetTable"), request.capture(), any(), any(),
                any());
        assertEquals("sales", request.getValue().body().path("DatabaseName").asString());
        assertEquals("orders", request.getValue().body().path("Name").asString());
    }

    @Test
    void withEnforcementTheDataRoleMakesTheRequestOfASchemaWithoutACatalogRole() {
        enforce();

        catalog.getDatabase(binding(null), CALLER);

        verify(roleAccess).requestRefusal(eq(ROLE), eq("glue:GetDatabase"), any(), any(), any(), eq(ACCOUNT));
    }

    @Test
    void aRefusedRequestNeverReachesGlue() {
        enforce();
        refuse("glue:DeleteTable");
        refuse("glue:BatchCreatePartition");
        refuse("glue:CreateTable");
        Partition partition = new Partition();
        partition.setValues(List.of("2026-12-29"));
        Table table = new Table();
        table.setName("orders");

        assertRefused(() -> catalog.requireMayDeleteTable(binding(CATALOG_ROLE), CALLER, "orders"));
        assertRefused(() -> catalog.requireMayCreatePartitions(binding(CATALOG_ROLE), CALLER, "orders",
                List.of(partition)));
        assertRefused(() -> catalog.createTable(binding(CATALOG_ROLE), CALLER, table));
        verifyNoInteractions(glue);
    }

    @Test
    void listingShowsNothingToARoleThatMayNotList() {
        enforce();
        Partition partition = new Partition();
        listTables("orders");
        when(glue.getPartitions("sales", "orders")).thenReturn(List.of(partition));

        ExternalGlueCatalog.Listing listing = catalog.listing(binding(CATALOG_ROLE), CALLER);
        assertEquals(1, listing.tables().size());
        assertEquals(Map.of("orders", List.of(partition)), listing.partitions());

        refuse("glue:GetPartitions");
        ExternalGlueCatalog.Listing withoutPartitions = catalog.listing(binding(CATALOG_ROLE), CALLER);
        assertEquals(1, withoutPartitions.tables().size());
        assertEquals(Map.of("orders", List.of()), withoutPartitions.partitions());

        refuse("glue:GetTables");
        assertEquals(List.of(), catalog.listing(binding(CATALOG_ROLE), CALLER).tables());
    }

    @Test
    void listingVerifiesTheRoleOnceHoweverManyTablesThereAre() {
        enforce();
        listTables("orders", "customers", "returns");

        catalog.listing(binding(CATALOG_ROLE), CALLER);

        verify(iam, times(1)).findRole(ACCOUNT, "Catalog");
        verify(roleAccess, times(3)).requestRefusal(any(), eq("glue:GetPartitions"), any(), any(), any(), any());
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

    private void refuse(String operation) {
        when(roleAccess.requestRefusal(any(), eq(operation), any(), any(), any(), any()))
                .thenReturn(Optional.of("not authorized to perform: " + operation));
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
