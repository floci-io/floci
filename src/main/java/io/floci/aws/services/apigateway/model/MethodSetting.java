package io.floci.aws.services.apigateway.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * Per-method settings on an API Gateway v1 Stage, addressed by the
 * <code>{resourcePath}/{httpMethod}</code> key in
 * {@link Stage#getMethodSettings()}.
 *
 * <p>Mirrors the fields documented at
 * <a href="https://docs.aws.amazon.com/apigateway/latest/api/API_MethodSetting.html">AWS
 * MethodSetting</a>. The defaults are what API Gateway reads back for a method setting created on a
 * stage without a stage-wide one (measured, us-east-1, 2026-12-11): throttling 5000 and 10000.0,
 * cache-control authorization required, and no logging level until one is set. A setting created
 * beside a stage-wide one starts as a copy of it instead.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@RegisterForReflection
public class MethodSetting {

    /** The key of the stage-wide setting, which applies to every method without its own. */
    public static final String STAGE_WIDE_KEY = "*/*";

    private static final int DEFAULT_THROTTLING_BURST_LIMIT = 5000;
    private static final double DEFAULT_THROTTLING_RATE_LIMIT = 10000.0d;
    /** The TTL a method's cache gets when none is set, as AWS reads it back (measured). */
    private static final int DEFAULT_CACHE_TTL_SECONDS = 300;

    private boolean metricsEnabled;
    private String loggingLevel;
    private boolean dataTraceEnabled;
    private int throttlingBurstLimit = DEFAULT_THROTTLING_BURST_LIMIT;
    private double throttlingRateLimit = DEFAULT_THROTTLING_RATE_LIMIT;
    private boolean cachingEnabled;
    private int cacheTtlInSeconds = DEFAULT_CACHE_TTL_SECONDS;
    private boolean cacheDataEncrypted;
    private boolean requireAuthorizationForCacheControl = true;
    private String unauthorizedCacheControlHeaderStrategy = "SUCCEED_WITH_RESPONSE_HEADER";

    public boolean isMetricsEnabled() { return metricsEnabled; }
    public void setMetricsEnabled(boolean v) { this.metricsEnabled = v; }

    public String getLoggingLevel() { return loggingLevel; }
    public void setLoggingLevel(String v) { this.loggingLevel = v; }

    public boolean isDataTraceEnabled() { return dataTraceEnabled; }
    public void setDataTraceEnabled(boolean v) { this.dataTraceEnabled = v; }

    public int getThrottlingBurstLimit() { return throttlingBurstLimit; }
    public void setThrottlingBurstLimit(int v) { this.throttlingBurstLimit = v; }

    public double getThrottlingRateLimit() { return throttlingRateLimit; }
    public void setThrottlingRateLimit(double v) { this.throttlingRateLimit = v; }

    public boolean isCachingEnabled() { return cachingEnabled; }
    public void setCachingEnabled(boolean v) { this.cachingEnabled = v; }

    public int getCacheTtlInSeconds() { return cacheTtlInSeconds; }
    public void setCacheTtlInSeconds(int v) { this.cacheTtlInSeconds = v; }

    public boolean isCacheDataEncrypted() { return cacheDataEncrypted; }
    public void setCacheDataEncrypted(boolean v) { this.cacheDataEncrypted = v; }

    public boolean isRequireAuthorizationForCacheControl() { return requireAuthorizationForCacheControl; }
    public void setRequireAuthorizationForCacheControl(boolean v) { this.requireAuthorizationForCacheControl = v; }

    public String getUnauthorizedCacheControlHeaderStrategy() { return unauthorizedCacheControlHeaderStrategy; }
    public void setUnauthorizedCacheControlHeaderStrategy(String v) { this.unauthorizedCacheControlHeaderStrategy = v; }
}
