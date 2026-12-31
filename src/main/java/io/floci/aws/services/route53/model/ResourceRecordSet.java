package io.floci.aws.services.route53.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

@RegisterForReflection
public class ResourceRecordSet {

    private String name;
    private String type;
    private Long ttl;
    private List<ResourceRecord> records;
    private AliasTarget aliasTarget;
    private Long weight;
    private String region;
    private String setIdentifier;
    private String failover;
    private String healthCheckId;
    private Boolean multiValueAnswer;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private CidrRoutingConfig cidrRoutingConfig;

    public ResourceRecordSet() {}

    public ResourceRecordSet(ResourceRecordSet source) {
        name = source.name;
        type = source.type;
        ttl = source.ttl;
        records = source.records;
        aliasTarget = source.aliasTarget;
        weight = source.weight;
        region = source.region;
        setIdentifier = source.setIdentifier;
        failover = source.failover;
        healthCheckId = source.healthCheckId;
        multiValueAnswer = source.multiValueAnswer;
        cidrRoutingConfig = source.cidrRoutingConfig;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getType() { return type; }
    public void setType(String type) { this.type = type; }

    public Long getTtl() { return ttl; }
    public void setTtl(Long ttl) { this.ttl = ttl; }

    public List<ResourceRecord> getRecords() { return records; }
    public void setRecords(List<ResourceRecord> records) { this.records = records; }

    public AliasTarget getAliasTarget() { return aliasTarget; }
    public void setAliasTarget(AliasTarget aliasTarget) { this.aliasTarget = aliasTarget; }

    public Long getWeight() { return weight; }
    public void setWeight(Long weight) { this.weight = weight; }

    public String getRegion() { return region; }
    public void setRegion(String region) { this.region = region; }

    public String getSetIdentifier() { return setIdentifier; }
    public void setSetIdentifier(String setIdentifier) { this.setIdentifier = setIdentifier; }

    public String getFailover() { return failover; }
    public void setFailover(String failover) { this.failover = failover; }

    public String getHealthCheckId() { return healthCheckId; }
    public void setHealthCheckId(String healthCheckId) { this.healthCheckId = healthCheckId; }

    public Boolean getMultiValueAnswer() { return multiValueAnswer; }
    public void setMultiValueAnswer(Boolean multiValueAnswer) { this.multiValueAnswer = multiValueAnswer; }

    public CidrRoutingConfig getCidrRoutingConfig() { return cidrRoutingConfig; }
    public void setCidrRoutingConfig(CidrRoutingConfig cidrRoutingConfig) {
        this.cidrRoutingConfig = cidrRoutingConfig;
    }
}
