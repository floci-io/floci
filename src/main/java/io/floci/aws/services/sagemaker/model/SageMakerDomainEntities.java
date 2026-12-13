package io.floci.aws.services.sagemaker.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
public final class SageMakerDomainEntities {
    private SageMakerDomainEntities() {
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DomainResource {
        public String domainId;
        public String domainArn;
        public String domainName;
        public String authMode;
        public String status;
        public long creationTime;
        public long lastModifiedTime;
        public String region;
        public String accountId;
        public String vpcId;
        public List<String> subnetIds = new ArrayList<>();
        public String appNetworkAccessType;
        public String homeEfsFileSystemKmsKeyId;
        public String kmsKeyId;
        public String appSecurityGroupManagement;
        public String homeEfsFileSystemCreation;
        public String tagPropagation;
        public Map<String, Object> defaultUserSettings = new LinkedHashMap<>();
        public Map<String, Object> domainSettings = new LinkedHashMap<>();
        public Map<String, Object> defaultSpaceSettings = new LinkedHashMap<>();
        public Map<String, String> tags = new LinkedHashMap<>();
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class UserProfileResource {
        public String domainId;
        public String userProfileName;
        public String userProfileArn;
        public String status;
        public long creationTime;
        public long lastModifiedTime;
        public String region;
        public String accountId;
        public String singleSignOnUserIdentifier;
        public String singleSignOnUserValue;
        public Map<String, Object> userSettings = new LinkedHashMap<>();
        public Map<String, String> tags = new LinkedHashMap<>();
    }
}
