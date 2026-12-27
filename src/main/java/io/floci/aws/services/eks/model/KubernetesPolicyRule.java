package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * A rule of Kubernetes RBAC, keyed as its {@code PolicyRule}: the verbs it allows on the resources of its API groups,
 * or on its non-resource URLs.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record KubernetesPolicyRule(List<String> apiGroups, List<String> resources, List<String> verbs,
                                   List<String> nonResourceURLs) {

    public KubernetesPolicyRule {
        apiGroups = apiGroups == null ? List.of() : List.copyOf(apiGroups);
        resources = resources == null ? List.of() : List.copyOf(resources);
        verbs = verbs == null ? List.of() : List.copyOf(verbs);
        nonResourceURLs = nonResourceURLs == null ? List.of() : List.copyOf(nonResourceURLs);
    }
}
