package io.floci.aws.services.backup.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/** What a report plan reports on. Each list is empty, never null, when it was not sent. */
@RegisterForReflection
public record ReportSetting(
        @JsonProperty("ReportTemplate") String reportTemplate,
        @JsonProperty("FrameworkArns") List<String> frameworkArns,
        @JsonProperty("Accounts") List<String> accounts,
        @JsonProperty("OrganizationUnits") List<String> organizationUnits,
        @JsonProperty("Regions") List<String> regions) {
}
