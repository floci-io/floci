package io.floci.aws.services.redshift.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * A cross-account endpoint authorization granting a grantee account permission to create Redshift-managed
 * VPC endpoints to a provisioned cluster. {@code region} is the Region of the cluster and is not included
 * in AWS responses; {@code clusterStatus}, {@code status} and {@code endpointCount} are populated dynamically
 * on each response.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class EndpointAuthorization {

    private String grantor;
    private String grantee;
    private String clusterIdentifier;
    private String region;
    private Instant authorizeTime;
    private String clusterStatus;
    private String status;
    private boolean allowedAllVpcs;
    private List<String> allowedVpcs = new ArrayList<>();
    private int endpointCount;

    public EndpointAuthorization() {
    }

    public EndpointAuthorization(EndpointAuthorization other) {
        this.grantor = other.grantor;
        this.grantee = other.grantee;
        this.clusterIdentifier = other.clusterIdentifier;
        this.region = other.region;
        this.authorizeTime = other.authorizeTime;
        this.clusterStatus = other.clusterStatus;
        this.status = other.status;
        this.allowedAllVpcs = other.allowedAllVpcs;
        this.allowedVpcs = new ArrayList<>(other.allowedVpcs);
        this.endpointCount = other.endpointCount;
    }

    public String getGrantor() {
        return grantor;
    }

    public void setGrantor(String grantor) {
        this.grantor = grantor;
    }

    public String getGrantee() {
        return grantee;
    }

    public void setGrantee(String grantee) {
        this.grantee = grantee;
    }

    public String getClusterIdentifier() {
        return clusterIdentifier;
    }

    public void setClusterIdentifier(String clusterIdentifier) {
        this.clusterIdentifier = clusterIdentifier;
    }

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }

    public Instant getAuthorizeTime() {
        return authorizeTime;
    }

    public void setAuthorizeTime(Instant authorizeTime) {
        this.authorizeTime = authorizeTime;
    }

    public String getClusterStatus() {
        return clusterStatus;
    }

    public void setClusterStatus(String clusterStatus) {
        this.clusterStatus = clusterStatus;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public boolean isAllowedAllVpcs() {
        return allowedAllVpcs;
    }

    public void setAllowedAllVpcs(boolean allowedAllVpcs) {
        this.allowedAllVpcs = allowedAllVpcs;
    }

    public List<String> getAllowedVpcs() {
        return allowedVpcs;
    }

    public void setAllowedVpcs(List<String> allowedVpcs) {
        this.allowedVpcs = allowedVpcs == null ? new ArrayList<>() : new ArrayList<>(allowedVpcs);
    }

    public int getEndpointCount() {
        return endpointCount;
    }

    public void setEndpointCount(int endpointCount) {
        this.endpointCount = endpointCount;
    }
}
