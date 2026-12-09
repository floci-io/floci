package io.floci.aws.services.cloudfront.model;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The fields {@link CacheBehavior} and {@link DefaultCacheBehavior} share, letting XML-parsing
 * code populate either one through a single code path.
 */
public interface CacheBehaviorSettings {

    void setTargetOriginId(String targetOriginId);

    void setViewerProtocolPolicy(String viewerProtocolPolicy);

    void setAllowedMethods(List<String> allowedMethods);

    void setCachedMethods(List<String> cachedMethods);

    void setCachePolicyId(String cachePolicyId);

    void setOriginRequestPolicyId(String originRequestPolicyId);

    void setResponseHeadersPolicyId(String responseHeadersPolicyId);

    void setFieldLevelEncryptionId(String fieldLevelEncryptionId);

    void setRealtimeLogConfigArn(String realtimeLogConfigArn);

    void setFunctionAssociations(List<Map<String, String>> functionAssociations);

    void setLambdaFunctionAssociations(List<Map<String, Object>> lambdaFunctionAssociations);

    void setCompress(boolean compress);

    void setSmoothStreaming(boolean smoothStreaming);

    void setMinTTL(Long minTTL);

    void setDefaultTTL(Long defaultTTL);

    void setMaxTTL(Long maxTTL);

    void setForwardedValues(Map<String, Object> forwardedValues);

    void setTrustedKeyGroupsEnabled(boolean trustedKeyGroupsEnabled);

    void setTrustedKeyGroups(List<String> trustedKeyGroups);

    default void setPathPattern(String pathPattern) {
        // DefaultCacheBehavior has no PathPattern; only CacheBehavior overrides this.
    }

    /**
     * A behavior's {@code ForwardedValues} as it is stored and served from, whether a request or a stack gave it:
     * {@code QueryString} always, and each other member only when it is given.
     */
    static Map<String, Object> forwardedValues(Boolean queryString, String cookiesForward, List<String> cookieNames,
                                               List<String> headers, List<String> queryStringCacheKeys) {
        Map<String, Object> forwardedValues = new LinkedHashMap<>();
        forwardedValues.put("QueryString", queryString != null && queryString);
        if (cookiesForward != null) {
            forwardedValues.put("CookiesForward", cookiesForward);
        }
        if (cookieNames != null && !cookieNames.isEmpty()) {
            forwardedValues.put("CookieNames", List.copyOf(cookieNames));
        }
        if (headers != null && !headers.isEmpty()) {
            forwardedValues.put("Headers", List.copyOf(headers));
        }
        if (queryStringCacheKeys != null && !queryStringCacheKeys.isEmpty()) {
            forwardedValues.put("QueryStringCacheKeys", List.copyOf(queryStringCacheKeys));
        }
        return forwardedValues;
    }
}
