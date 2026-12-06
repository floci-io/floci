package io.floci.aws.services.cloudfront.model;

import java.util.List;

/**
 * What GetManagedCertificateDetails answers. Every member is absent for a tenant that never requested a managed
 * certificate.
 */
public record ManagedCertificateDetails(String certificateArn, String certificateStatus, String validationTokenHost,
                                        List<ValidationTokenDetail> validationTokenDetails) {

    /** The redirect HTTP validation of one domain asks for. */
    public record ValidationTokenDetail(String domain, String redirectFrom, String redirectTo) {
    }
}
