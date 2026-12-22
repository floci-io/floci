package io.floci.aws.services.firehose.model;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.BufferingHints;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.CloudWatchLoggingOptions;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.ProcessingConfiguration;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription.S3Destination;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * One class for the Configuration, Update and Description shapes of an HTTP endpoint destination,
 * the way {@link RedshiftDestination} serves all of its shapes. The backup S3 location is read from
 * {@code S3Configuration} or {@code S3Update} and written as {@code S3DestinationDescription}.
 * The access key is kept as stored state; the describe handler strips it.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class HttpEndpointDestination {

    @JsonProperty("EndpointConfiguration")
    private EndpointConfiguration endpointConfiguration;
    @JsonProperty("BufferingHints")
    private BufferingHints bufferingHints;
    @JsonProperty("CloudWatchLoggingOptions")
    private CloudWatchLoggingOptions cloudWatchLoggingOptions;
    @JsonProperty("RequestConfiguration")
    private RequestConfiguration requestConfiguration;
    @JsonProperty("ProcessingConfiguration")
    private ProcessingConfiguration processingConfiguration;
    @JsonProperty("RoleARN")
    private String roleArn;
    @JsonProperty("RetryOptions")
    private RedshiftDestination.RetryOptions retryOptions;
    @JsonProperty("S3BackupMode")
    private String s3BackupMode;
    @JsonProperty("S3DestinationDescription")
    @JsonAlias({"S3Configuration", "S3Update"})
    private S3Destination s3;
    @JsonProperty("SecretsManagerConfiguration")
    private RedshiftDestination.SecretsManagerConfiguration secretsManagerConfiguration;

    public HttpEndpointDestination() {}

    public EndpointConfiguration getEndpointConfiguration() { return endpointConfiguration; }
    public void setEndpointConfiguration(EndpointConfiguration configuration) {
        this.endpointConfiguration = configuration;
    }
    public BufferingHints getBufferingHints() { return bufferingHints; }
    public void setBufferingHints(BufferingHints bufferingHints) { this.bufferingHints = bufferingHints; }
    public CloudWatchLoggingOptions getCloudWatchLoggingOptions() { return cloudWatchLoggingOptions; }
    public void setCloudWatchLoggingOptions(CloudWatchLoggingOptions options) { this.cloudWatchLoggingOptions = options; }
    public RequestConfiguration getRequestConfiguration() { return requestConfiguration; }
    public void setRequestConfiguration(RequestConfiguration configuration) {
        this.requestConfiguration = configuration;
    }
    public ProcessingConfiguration getProcessingConfiguration() { return processingConfiguration; }
    public void setProcessingConfiguration(ProcessingConfiguration processingConfiguration) {
        this.processingConfiguration = processingConfiguration;
    }
    public String getRoleArn() { return roleArn; }
    public void setRoleArn(String roleArn) { this.roleArn = roleArn; }
    public RedshiftDestination.RetryOptions getRetryOptions() { return retryOptions; }
    public void setRetryOptions(RedshiftDestination.RetryOptions retryOptions) { this.retryOptions = retryOptions; }
    public String getS3BackupMode() { return s3BackupMode; }
    public void setS3BackupMode(String s3BackupMode) { this.s3BackupMode = s3BackupMode; }
    public S3Destination getS3() { return s3; }
    public void setS3(S3Destination s3) { this.s3 = s3; }
    public RedshiftDestination.SecretsManagerConfiguration getSecretsManagerConfiguration() {
        return secretsManagerConfiguration;
    }
    public void setSecretsManagerConfiguration(RedshiftDestination.SecretsManagerConfiguration configuration) {
        this.secretsManagerConfiguration = configuration;
    }

    /** The backup location as the plain {@code S3DestinationDescription}, without the extended-only members. */
    @JsonProperty("S3DestinationDescription")
    S3Destination s3DestinationDescription() {
        return s3 == null ? null : s3.standardView();
    }

    /** Fills the documented buffering defaults (5 MiB, 300 seconds) and those of the backup location. */
    public void applyDefaults() {
        // Validation keeps partial hints out, so a missing size means an empty or absent object.
        if (bufferingHints == null || bufferingHints.getSizeInMBs() == null) {
            bufferingHints = BufferingHints.defaults();
        }
        if (s3 != null) {
            s3.applyDefaults();
        }
    }

    /** Defaults a Lambda processor's parameters, as for an S3 destination. */
    public void canonicalizeProcessors() {
        S3Destination.canonicalizeProcessors(processingConfiguration, roleArn);
    }

    /** Shallow copy without the access key, for responses. Nested objects are shared and must not be mutated. */
    public HttpEndpointDestination copyWithoutAccessKey() {
        HttpEndpointDestination copy = new HttpEndpointDestination();
        if (endpointConfiguration != null) {
            copy.endpointConfiguration = new EndpointConfiguration();
            copy.endpointConfiguration.url = endpointConfiguration.url;
            copy.endpointConfiguration.name = endpointConfiguration.name;
        }
        copy.bufferingHints = bufferingHints;
        copy.cloudWatchLoggingOptions = cloudWatchLoggingOptions;
        copy.requestConfiguration = requestConfiguration;
        copy.processingConfiguration = processingConfiguration;
        copy.roleArn = roleArn;
        copy.retryOptions = retryOptions;
        copy.s3BackupMode = s3BackupMode;
        copy.s3 = s3;
        copy.secretsManagerConfiguration = secretsManagerConfiguration;
        return copy;
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class EndpointConfiguration {
        @JsonProperty("Url")
        private String url;
        @JsonProperty("Name")
        private String name;
        @JsonProperty("AccessKey")
        private String accessKey;

        public EndpointConfiguration() {}

        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getAccessKey() { return accessKey; }
        public void setAccessKey(String accessKey) { this.accessKey = accessKey; }
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class RequestConfiguration {
        @JsonProperty("ContentEncoding")
        private String contentEncoding;
        @JsonProperty("CommonAttributes")
        private List<CommonAttribute> commonAttributes;

        public RequestConfiguration() {}

        public String getContentEncoding() { return contentEncoding; }
        public void setContentEncoding(String contentEncoding) { this.contentEncoding = contentEncoding; }
        public List<CommonAttribute> getCommonAttributes() { return commonAttributes; }
        public void setCommonAttributes(List<CommonAttribute> commonAttributes) {
            this.commonAttributes = commonAttributes;
        }
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class CommonAttribute {
        @JsonProperty("AttributeName")
        private String attributeName;
        @JsonProperty("AttributeValue")
        private String attributeValue;

        public CommonAttribute() {}

        public String getAttributeName() { return attributeName; }
        public void setAttributeName(String attributeName) { this.attributeName = attributeName; }
        public String getAttributeValue() { return attributeValue; }
        public void setAttributeValue(String attributeValue) { this.attributeValue = attributeValue; }
    }
}
