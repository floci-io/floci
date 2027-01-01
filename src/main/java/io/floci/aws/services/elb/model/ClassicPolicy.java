package io.floci.aws.services.elb.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A policy of a Classic (2012-06-01) load balancer: the {@code PolicyDescription} shape, a name, a
 * policy type and the attributes of that type.
 *
 * <p>{@code DescribeLoadBalancers} reports the same record by its type: a
 * {@link #LB_COOKIE_STICKINESS} policy as an {@code LBCookieStickinessPolicy}, an
 * {@link #APP_COOKIE_STICKINESS} policy as an {@code AppCookieStickinessPolicy}, and any other by
 * name under {@code OtherPolicies}.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class ClassicPolicy {

    public static final String LB_COOKIE_STICKINESS = "LBCookieStickinessPolicyType";
    public static final String APP_COOKIE_STICKINESS = "AppCookieStickinessPolicyType";
    public static final String SSL_NEGOTIATION = "SSLNegotiationPolicyType";

    public static final String COOKIE_EXPIRATION_PERIOD = "CookieExpirationPeriod";
    public static final String COOKIE_NAME = "CookieName";

    private String policyName;
    private String policyTypeName;
    private Map<String, String> attributes = new LinkedHashMap<>();

    public ClassicPolicy() {}

    public ClassicPolicy(String policyName, String policyTypeName) {
        this.policyName = policyName;
        this.policyTypeName = policyTypeName;
    }

    public String getPolicyName() { return policyName; }
    public void setPolicyName(String policyName) { this.policyName = policyName; }

    public String getPolicyTypeName() { return policyTypeName; }
    public void setPolicyTypeName(String policyTypeName) { this.policyTypeName = policyTypeName; }

    /** The attributes the request that created the policy gave, by name. */
    public Map<String, String> getAttributes() { return attributes; }
    public void setAttributes(Map<String, String> attributes) {
        this.attributes = attributes != null ? attributes : new LinkedHashMap<>();
    }

    /** Whether this is one of the two cookie stickiness types, which only an HTTP or HTTPS listener takes. */
    public boolean stickiness() {
        return LB_COOKIE_STICKINESS.equals(policyTypeName) || APP_COOKIE_STICKINESS.equals(policyTypeName);
    }

    /**
     * The attributes {@code DescribeLoadBalancerPolicies} reports. A duration-based policy created
     * without a period still reports {@code CookieExpirationPeriod}, with the API's default of 0,
     * which stands for the length of the browser session.
     */
    public Map<String, String> describedAttributes() {
        if (!LB_COOKIE_STICKINESS.equals(policyTypeName) || attributes.containsKey(COOKIE_EXPIRATION_PERIOD)) {
            return attributes;
        }
        Map<String, String> described = new LinkedHashMap<>(attributes);
        described.put(COOKIE_EXPIRATION_PERIOD, "0");
        return described;
    }
}
