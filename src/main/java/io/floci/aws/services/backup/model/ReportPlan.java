package io.floci.aws.services.backup.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.HashMap;
import java.util.Map;

/** An AWS Backup Audit Manager report plan, as stored. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class ReportPlan {

    @JsonProperty("ReportPlanName")
    private String reportPlanName;

    @JsonProperty("ReportPlanArn")
    private String reportPlanArn;

    @JsonProperty("ReportPlanDescription")
    private String reportPlanDescription;

    @JsonProperty("ReportDeliveryChannel")
    private ReportDeliveryChannel reportDeliveryChannel;

    @JsonProperty("ReportSetting")
    private ReportSetting reportSetting;

    @JsonProperty("CreationTimeMillis")
    private long creationTimeMillis;

    @JsonProperty("IdempotencyToken")
    private String idempotencyToken;

    @JsonProperty("Tags")
    private Map<String, String> tags = new HashMap<>();

    public String getReportPlanName() {
        return reportPlanName;
    }

    public void setReportPlanName(String reportPlanName) {
        this.reportPlanName = reportPlanName;
    }

    public String getReportPlanArn() {
        return reportPlanArn;
    }

    public void setReportPlanArn(String reportPlanArn) {
        this.reportPlanArn = reportPlanArn;
    }

    public String getReportPlanDescription() {
        return reportPlanDescription;
    }

    public void setReportPlanDescription(String reportPlanDescription) {
        this.reportPlanDescription = reportPlanDescription;
    }

    public ReportDeliveryChannel getReportDeliveryChannel() {
        return reportDeliveryChannel;
    }

    public void setReportDeliveryChannel(ReportDeliveryChannel reportDeliveryChannel) {
        this.reportDeliveryChannel = reportDeliveryChannel;
    }

    public ReportSetting getReportSetting() {
        return reportSetting;
    }

    public void setReportSetting(ReportSetting reportSetting) {
        this.reportSetting = reportSetting;
    }

    public long getCreationTimeMillis() {
        return creationTimeMillis;
    }

    public void setCreationTimeMillis(long creationTimeMillis) {
        this.creationTimeMillis = creationTimeMillis;
    }

    public String getIdempotencyToken() {
        return idempotencyToken;
    }

    public void setIdempotencyToken(String idempotencyToken) {
        this.idempotencyToken = idempotencyToken;
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags;
    }
}
