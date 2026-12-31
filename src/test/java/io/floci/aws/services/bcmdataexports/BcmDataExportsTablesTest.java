package io.floci.aws.services.bcmdataexports;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.bcmdataexports.BcmDataExportsTables.Column;
import io.floci.aws.services.bcmdataexports.BcmDataExportsTables.Table;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BcmDataExportsTablesTest {

    private static final Table REPORT = BcmDataExportsTables.table("COST_AND_USAGE_REPORT");

    @Test
    void aRequestWithoutPropertiesGetsTheDefaultsAwsDocuments() {
        assertEquals(Map.of("TIME_GRANULARITY", "HOURLY", "INCLUDE_RESOURCES", "FALSE",
                "INCLUDE_SPLIT_COST_ALLOCATION_DATA", "FALSE", "INCLUDE_MANUAL_DISCOUNT_COMPATIBILITY", "FALSE"),
                REPORT.configured(Map.of()));
    }

    @Test
    void aConfigurationAddsAndRemovesItsColumns() {
        List<String> standard = columns(Map.of());
        assertTrue(standard.contains("identity_line_item_id"));
        assertTrue(standard.contains("discount_total_discount"));
        assertFalse(standard.contains("line_item_resource_id"));
        assertFalse(standard.contains("line_item_iam_principal"));

        assertTrue(columns(Map.of("INCLUDE_RESOURCES", "TRUE")).contains("line_item_resource_id"));
        assertTrue(columns(Map.of("INCLUDE_IAM_PRINCIPAL_DATA", "TRUE")).contains("line_item_iam_principal"));
        assertEquals(standard.size() + 14, columns(Map.of("INCLUDE_STANDARDIZED_COST_AND_RATE", "TRUE")).size());
        List<String> manual = columns(Map.of("INCLUDE_MANUAL_DISCOUNT_COMPATIBILITY", "TRUE"));
        assertEquals(standard.size() - 2, manual.size());
        assertFalse(manual.contains("discount_total_discount"));
    }

    @Test
    void anUnknownTablePropertyOrValueIsRefused() {
        assertRefused(() -> BcmDataExportsTables.table("cost_and_usage_report"));
        assertRefused(() -> REPORT.configured(Map.of("INCLUDE_EVERYTHING", "TRUE")));
        assertRefused(() -> REPORT.configured(Map.of("TIME_GRANULARITY", "WEEKLY")));
        assertRefused(() -> BcmDataExportsTables.table("CARBON_EMISSIONS").configured(Map.of("TIME_GRANULARITY", "DAILY")));
    }

    @Test
    void aPropertyOfFreeTextTakesAnyValue() {
        String view = "arn:aws:billing::000000000000:billingview/primary";
        assertEquals(view, REPORT.configured(Map.of("BILLING_VIEW_ARN", view)).get("BILLING_VIEW_ARN"));
    }

    @Test
    void theDashboardHasColumnsWithoutATypeAsAwsGivesNone() {
        Table dashboard = BcmDataExportsTables.table("COST_AND_USAGE_DASHBOARD");
        assertTrue(dashboard.properties().isEmpty());
        assertFalse(dashboard.columns().isEmpty());
        dashboard.columns().forEach(column -> assertNull(column.type()));
    }

    @Test
    void thePagesGiveEveryTableOnce() {
        List<String> all = names(BcmDataExportsTables.list(null, ""));
        List<String> paged = new ArrayList<>();
        String token = null;
        do {
            PaginatedResult<Table> page = BcmDataExportsTables.list(2, token);
            paged.addAll(names(page));
            token = page.nextToken();
        } while (token != null);
        assertEquals(all, paged);
        assertTrue(all.contains("FOCUS_1_2_AWS"));
        assertRefused(() -> BcmDataExportsTables.list(301, null));
        assertRefused(() -> BcmDataExportsTables.list(1, "not-a-token"));
    }

    private static List<String> columns(Map<String, String> requested) {
        return REPORT.schema(REPORT.configured(requested)).stream().map(Column::name).toList();
    }

    private static List<String> names(PaginatedResult<Table> page) {
        return page.items().stream().map(Table::name).toList();
    }

    private static void assertRefused(Executable call) {
        assertEquals("ValidationException", assertThrows(AwsException.class, call).getErrorCode());
    }
}
