package io.floci.aws.services.amplify;

import io.floci.aws.services.acm.AcmCertificateReferenceProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/** The {@code CUSTOM} certificates of Amplify's domain associations, which ACM keeps while one names them. */
@ApplicationScoped
public class AmplifyAcmCertificateReferences implements AcmCertificateReferenceProvider {

    private final AmplifyDomainStore domains;

    @Inject
    public AmplifyAcmCertificateReferences(AmplifyDomainStore domains) {
        this.domains = domains;
    }

    @Override
    public List<CertificateReference> acmCertificateReferences() {
        return domains.withCustomCertificate().stream()
                .map(domain -> new CertificateReference(domain.customCertificateArn(), domain.arn())).toList();
    }

    /** A host is served with the certificate Floci issues for it, not ACM's, so there is nothing to refresh. */
    @Override
    public void certificateReimported(String certificateArn, String region) {
    }
}
