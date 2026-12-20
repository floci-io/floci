package io.floci.aws.services.rolesanywhere.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class NotificationSettingDetail {

    private boolean enabled;
    private String event;
    private Integer threshold;
    private String channel;
    private String configuredBy;

    public NotificationSettingDetail() {
    }

    public NotificationSettingDetail(boolean enabled, String event, Integer threshold,
                                     String channel, String configuredBy) {
        this.enabled = enabled;
        this.event = event;
        this.threshold = threshold;
        this.channel = channel;
        this.configuredBy = configuredBy;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getEvent() {
        return event;
    }

    public void setEvent(String event) {
        this.event = event;
    }

    public Integer getThreshold() {
        return threshold;
    }

    public void setThreshold(Integer threshold) {
        this.threshold = threshold;
    }

    public String getChannel() {
        return channel;
    }

    public void setChannel(String channel) {
        this.channel = channel;
    }

    public String getConfiguredBy() {
        return configuredBy;
    }

    public void setConfiguredBy(String configuredBy) {
        this.configuredBy = configuredBy;
    }
}
