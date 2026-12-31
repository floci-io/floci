package io.floci.aws.services.amplify.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.floci.aws.core.common.DomainNames;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * A custom domain of an Amplify app, as it is stored. Its status is not: it follows from the DNS records and the
 * certificate wait when it is read.
 *
 * @param verification the record that proves the domain is the caller's, for a certificate Amplify manages, else null
 * @param target       the host every subdomain's record points at
 * @param records      the records Amplify wrote for it, each its type and full name, which it removes again
 * @param since        when the current certificate was asked for, in seconds
 * @param issuance     what became of the certificate Amplify manages: {@link #ISSUED} or why it failed, null until then
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record DomainAssociation(String accountId, String region, String appId, String arn, String domainName,
                                boolean enableAutoSubDomain, List<String> autoSubDomainCreationPatterns,
                                String autoSubDomainIAMRole, String certificateType, String customCertificateArn,
                                Verification verification, String target, List<SubDomain> subDomains,
                                List<String> records, double since, boolean updated, String issuance) {

    public static final String ISSUED = "ISSUED";

    /** A subdomain: an empty prefix is the domain itself, and {@code *} every other name in it. */
    @RegisterForReflection
    public record SubDomain(String prefix, String branchName) {
    }

    /** The CNAME of the certificate: its full name and what it points at, both with the final dot. */
    @RegisterForReflection
    public record Verification(String name, String target) {
    }

    /** The host {@code subDomain} is served under. */
    public String hostOf(SubDomain subDomain) {
        String domain = DomainNames.withoutTrailingDot(domainName);
        return subDomain.prefix().isEmpty() ? domain : subDomain.prefix() + "." + domain;
    }

    public DomainAssociation withSubDomains(List<SubDomain> changed) {
        return new DomainAssociation(accountId, region, appId, arn, domainName, enableAutoSubDomain,
                autoSubDomainCreationPatterns, autoSubDomainIAMRole, certificateType, customCertificateArn,
                verification, target, changed, records, since, updated, issuance);
    }

    public DomainAssociation withRecords(List<String> written) {
        return new DomainAssociation(accountId, region, appId, arn, domainName, enableAutoSubDomain,
                autoSubDomainCreationPatterns, autoSubDomainIAMRole, certificateType, customCertificateArn,
                verification, target, subDomains, written, since, updated, issuance);
    }

    public DomainAssociation withIssuance(String settled) {
        return new DomainAssociation(accountId, region, appId, arn, domainName, enableAutoSubDomain,
                autoSubDomainCreationPatterns, autoSubDomainIAMRole, certificateType, customCertificateArn,
                verification, target, subDomains, records, since, updated, settled);
    }

    /** Why the certificate could not be issued, or null. */
    public String failure() {
        return ISSUED.equals(issuance) ? null : issuance;
    }
}
