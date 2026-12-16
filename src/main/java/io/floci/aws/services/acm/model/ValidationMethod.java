package io.floci.aws.services.acm.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * Domain validation method for certificate issuance.
 *
 * @see <a href="https://docs.aws.amazon.com/acm/latest/APIReference/API_RequestCertificate.html">AWS ACM RequestCertificate</a>
 */
@RegisterForReflection
public enum ValidationMethod {
    DNS,
    EMAIL,
    /** Only for the certificates CloudFront requests for a distribution tenant. */
    HTTP;

    /**
     * The method a RequestCertificate call or a template names. HTTP is not one of them: ACM offers it only
     * through CloudFront distribution tenants.
     *
     * @throws IllegalArgumentException for any other name, HTTP included
     */
    public static ValidationMethod requestable(String name) {
        ValidationMethod method = valueOf(name);
        if (method == HTTP) {
            throw new IllegalArgumentException("HTTP validation is requested through CloudFront");
        }
        return method;
    }
}
