package io.floci.aws.services.iam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;

/**
 * Trusted identity propagation context provider configuration stored on an IAM identity provider.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class ContextProvider {

    private String subjectSourceKey;
    private String subjectTypeValue;
    private String subjectTypeSourceKey;
    private List<ContextProviderKeyDefinition> keyDefinitionList = new ArrayList<>();

    public ContextProvider() {}

    public ContextProvider(String subjectSourceKey, String subjectTypeValue,
                           String subjectTypeSourceKey,
                           List<ContextProviderKeyDefinition> keyDefinitionList) {
        this.subjectSourceKey = subjectSourceKey;
        this.subjectTypeValue = subjectTypeValue;
        this.subjectTypeSourceKey = subjectTypeSourceKey;
        setKeyDefinitionList(keyDefinitionList);
    }

    public ContextProvider copy() {
        List<ContextProviderKeyDefinition> definitions = new ArrayList<>(keyDefinitionList.size());
        for (ContextProviderKeyDefinition definition : keyDefinitionList) {
            definitions.add(new ContextProviderKeyDefinition(
                    definition.getSourceKey(), definition.getTargetKey()));
        }
        return new ContextProvider(subjectSourceKey, subjectTypeValue, subjectTypeSourceKey, definitions);
    }

    public String getSubjectSourceKey() { return subjectSourceKey; }
    public void setSubjectSourceKey(String subjectSourceKey) { this.subjectSourceKey = subjectSourceKey; }

    public String getSubjectTypeValue() { return subjectTypeValue; }
    public void setSubjectTypeValue(String subjectTypeValue) { this.subjectTypeValue = subjectTypeValue; }

    public String getSubjectTypeSourceKey() { return subjectTypeSourceKey; }
    public void setSubjectTypeSourceKey(String subjectTypeSourceKey) {
        this.subjectTypeSourceKey = subjectTypeSourceKey;
    }

    public List<ContextProviderKeyDefinition> getKeyDefinitionList() { return keyDefinitionList; }

    public void setKeyDefinitionList(List<ContextProviderKeyDefinition> keyDefinitionList) {
        this.keyDefinitionList = keyDefinitionList == null
                ? new ArrayList<>()
                : new ArrayList<>(keyDefinitionList);
    }
}
