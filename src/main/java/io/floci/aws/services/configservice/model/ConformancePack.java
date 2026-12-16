package io.floci.aws.services.configservice.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record ConformancePack(
        @JsonProperty("ConformancePackName") String conformancePackName,
        @JsonProperty("ConformancePackArn") String conformancePackArn,
        @JsonProperty("ConformancePackId") String conformancePackId,
        @JsonProperty("TemplateS3Uri") String templateS3Uri,
        @JsonProperty("TemplateBody") String templateBody,
        @JsonProperty("DeliveryS3Bucket") String deliveryS3Bucket,
        @JsonProperty("DeliveryS3KeyPrefix") String deliveryS3KeyPrefix,
        @JsonProperty("ConformancePackInputParameters") List<ConformancePackInputParameter> conformancePackInputParameters) {
}
