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
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record DomainAssociation(String accountId, String region, String appId, String arn, String domainName,
                                boolean enableAutoSubDomain, List<String> autoSubDomainCreationPatterns,
                                String autoSubDomainIAMRole, String certificateType, String customCertificateArn,
                                Verification verification, String target, List<SubDomain> subDomains,
                                List<String> records, double since, boolean updated) {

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
                verification, target, changed, records, since, updated);
    }

    public DomainAssociation withRecords(List<String> written) {
        return new DomainAssociation(accountId, region, appId, arn, domainName, enableAutoSubDomain,
                autoSubDomainCreationPatterns, autoSubDomainIAMRole, certificateType, customCertificateArn,
                verification, target, subDomains, written, since, updated);
    }
}
