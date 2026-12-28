package io.floci.aws.services.codebuild;

import java.util.Map;

/** What started a build: a caller, or a webhook event with the commit and the variables it gives the build. */
record BuildTrigger(String initiator, String resolvedSourceVersion, Map<String, String> variables) {

    static final BuildTrigger USER = new BuildTrigger("user", null, Map.of());
}
