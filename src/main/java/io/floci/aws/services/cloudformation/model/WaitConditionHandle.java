package io.floci.aws.services.cloudformation.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;

/**
 * A wait condition handle as Floci stores it: its identity, the stack's ARN and the handle's logical id, and the
 * signals PUT to its URL, in the order they arrived. A stack keeps the handle's URL as its physical id, so the handle
 * is stored beside the stack and the URL goes on receiving signals after a restart.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class WaitConditionHandle {
    private String id;
    private List<Signal> signals = new ArrayList<>();

    public WaitConditionHandle() {
    }

    public WaitConditionHandle(String id, List<Signal> signals) {
        this.id = id;
        this.signals = new ArrayList<>(signals);
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public List<Signal> getSignals() { return signals; }
    public void setSignals(List<Signal> signals) { this.signals = signals; }

    /** One signal, as the documented JSON names its fields. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Signal {
        private String status;
        private String uniqueId;
        private String data;
        private String reason;

        public Signal() {
        }

        public Signal(String status, String uniqueId, String data, String reason) {
            this.status = status;
            this.uniqueId = uniqueId;
            this.data = data;
            this.reason = reason;
        }

        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }
        public String getUniqueId() { return uniqueId; }
        public void setUniqueId(String uniqueId) { this.uniqueId = uniqueId; }
        public String getData() { return data; }
        public void setData(String data) { this.data = data; }
        public String getReason() { return reason; }
        public void setReason(String reason) { this.reason = reason; }
    }
}
