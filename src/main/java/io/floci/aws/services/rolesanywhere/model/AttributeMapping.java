package io.floci.aws.services.rolesanywhere.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class AttributeMapping {

    private String certificateField;
    private List<MappingRule> mappingRules = new ArrayList<>();

    public AttributeMapping() {
    }

    public AttributeMapping(String certificateField, List<MappingRule> mappingRules) {
        this.certificateField = certificateField;
        this.mappingRules = mappingRules;
    }

    public String getCertificateField() {
        return certificateField;
    }

    public void setCertificateField(String certificateField) {
        this.certificateField = certificateField;
    }

    public List<MappingRule> getMappingRules() {
        return mappingRules;
    }

    public void setMappingRules(List<MappingRule> mappingRules) {
        this.mappingRules = mappingRules;
    }
}
