package io.floci.aws.services.rolesanywhere.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class SourceData {

    private String x509CertificateData;
    private String acmPcaArn;

    public SourceData() {
    }

    public String getX509CertificateData() {
        return x509CertificateData;
    }

    public void setX509CertificateData(String x509CertificateData) {
        this.x509CertificateData = x509CertificateData;
    }

    public String getAcmPcaArn() {
        return acmPcaArn;
    }

    public void setAcmPcaArn(String acmPcaArn) {
        this.acmPcaArn = acmPcaArn;
    }
}
