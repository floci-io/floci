package io.floci.aws.services.cognito.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * One terms document of an app client, which stores it. {@code links} maps a language, such as
 * {@code cognito:french}, to the URL of the document in it, and always has {@code cognito:default}.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record TermsDocument(String termsId, String termsName, String termsSource, String enforcement,
                            Map<String, String> links, long creationDate, long lastModifiedDate) {
}
