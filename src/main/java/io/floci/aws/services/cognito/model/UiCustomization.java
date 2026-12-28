package io.floci.aws.services.cognito.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * Classic hosted UI branding, stored on the user pool or app client it was set for. {@code css} and
 * {@code image} (the logo, base64) are null when the last SetUICustomization left them out.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record UiCustomization(String css, String image, String cssVersion, long creationDate, long lastModifiedDate) {

    /** Whether there is branding to apply: a customization set to nothing has none. */
    public boolean brands() {
        return css != null || image != null;
    }
}
