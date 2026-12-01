package io.floci.aws.services.iam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;

/**
 * A trusted identity propagation context provider stored on an IAM OIDC provider. It names the
 * claim that supplies the subject, an optional static or claim-sourced subject type, and up to ten
 * source-to-target key mappings. AWS also accepts the type on SAML providers; Floci does not
 * implement that half yet.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class ContextProvider {

    private String subjectSourceKey;
    private String subjectTypeValue;
    private String subjectTypeSourceKey;
    private List<ContextProviderKeyDefinition> keyDefinitionList = new ArrayList<>();

    public ContextProvider() {}

    public ContextProvider(String subjectSourceKey, String subjectTypeValue, String subjectTypeSourceKey,
                           List<ContextProviderKeyDefinition> keyDefinitionList) {
        this.subjectSourceKey = subjectSourceKey;
        this.subjectTypeValue = subjectTypeValue;
        this.subjectTypeSourceKey = subjectTypeSourceKey;
        setKeyDefinitionList(keyDefinitionList);
    }

    public String getSubjectSourceKey() { return subjectSourceKey; }
    public void setSubjectSourceKey(String subjectSourceKey) { this.subjectSourceKey = subjectSourceKey; }

    /**
     * The static subject type. An empty value is stored as sent: the model lets it be empty and
     * says an empty value means no static subject type is set.
     */
    public String getSubjectTypeValue() { return subjectTypeValue; }
    public void setSubjectTypeValue(String subjectTypeValue) { this.subjectTypeValue = subjectTypeValue; }

    public String getSubjectTypeSourceKey() { return subjectTypeSourceKey; }
    public void setSubjectTypeSourceKey(String subjectTypeSourceKey) {
        this.subjectTypeSourceKey = subjectTypeSourceKey;
    }

    public List<ContextProviderKeyDefinition> getKeyDefinitionList() { return keyDefinitionList; }
    public void setKeyDefinitionList(List<ContextProviderKeyDefinition> keyDefinitionList) {
        this.keyDefinitionList = keyDefinitionList == null
                ? new ArrayList<>() : new ArrayList<>(keyDefinitionList);
    }
}
