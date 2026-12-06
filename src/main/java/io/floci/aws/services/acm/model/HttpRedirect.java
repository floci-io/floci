package io.floci.aws.services.acm.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * Where HTTP validation of a domain looks for its token: a request for {@code redirectFrom} on the domain has to
 * reach {@code redirectTo}, an ACM location holding the token.
 *
 * @see <a href="https://docs.aws.amazon.com/acm/latest/APIReference/API_HttpRedirect.html">AWS ACM HttpRedirect</a>
 */
@RegisterForReflection
public record HttpRedirect(String redirectFrom, String redirectTo) {}
