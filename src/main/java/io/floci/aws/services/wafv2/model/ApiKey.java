package io.floci.aws.services.wafv2.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

/** A CAPTCHA API key: the token domains it was made for, sorted, and when. */
@RegisterForReflection
public record ApiKey(String key, List<String> tokenDomains, Instant createdAt) {

    public ApiKey {
        tokenDomains = List.copyOf(tokenDomains);
    }
}
