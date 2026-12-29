package io.floci.aws.services.sqs.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.floci.aws.core.common.Digests;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Message {

    private String messageId;
    private String body;
    private Map<String, MessageAttributeValue> messageAttributes;
    private Instant sentTimestamp;
    private Instant firstReceiveTimestamp;
    private int receiveCount;

    // The receive count when a redrive policy moved the message into its current queue. Left out of storage when 0,
    // so other messages keep their stored format.
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    private int receiveCountOnArrival;

    private String md5OfBody;
    private String md5OfMessageAttributes;

    // FIFO queue fields
    private String messageGroupId;
    private String messageDeduplicationId;
    private long sequenceNumber;

    // The queue a redrive policy moved this message from, as an earlier version stored it. Only read, so that
    // StartMessageMoveTask can still return such a message; deadLetterQueueSourceArn replaces it.
    private String originalSourceQueueUrl;

    // The queue a redrive policy moved this message from: returned as DeadLetterQueueSourceArn, and where
    // StartMessageMoveTask with no DestinationArn returns the message. Left out of storage when null, so other
    // messages keep their stored format.
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String deadLetterQueueSourceArn;

    // Caller-supplied system attribute (the only entry AWS allows under
    // MessageSystemAttributes on SendMessage). Returned under Attributes.AWSTraceHeader
    // on ReceiveMessage when requested.
    private String awsTraceHeader;

    private String senderId;

    // The retention period starts over when a message is moved to a FIFO DLQ or by a message
    // move task. A standard DLQ keeps the original enqueue time.
    private Instant retentionStartTimestamp;

    // Persist absolute delivery deadlines and the active receipt with the message.
    private String receiptHandle;
    private Instant visibleAt;

    public Message() {
        this.messageAttributes = new HashMap<>();
    }

    public Message(String body) {
        this(body, Instant.now());
    }

    public Message(String body, Instant sentTimestamp) {
        this.messageId = UUID.randomUUID().toString();
        this.body = body;
        this.messageAttributes = new HashMap<>();
        this.sentTimestamp = sentTimestamp;
        this.receiveCount = 0;
        this.md5OfBody = Digests.md5Hex(body.getBytes(StandardCharsets.UTF_8));
    }

    /** A detached snapshot that retains this message's identity and delivery state. */
    public Message copy() {
        Message copy = new Message();
        copy.messageId = messageId;
        copy.body = body;
        if (messageAttributes == null) {
            copy.messageAttributes = null;
        } else {
            messageAttributes.forEach((name, attribute) -> {
                if (attribute == null) {
                    copy.messageAttributes.put(name, null);
                    return;
                }
                MessageAttributeValue value = new MessageAttributeValue();
                value.setStringValue(attribute.getStringValue());
                value.setDataType(attribute.getDataType());
                byte[] binary = attribute.getBinaryValue();
                value.setBinaryValue(binary == null ? null : binary.clone());
                copy.messageAttributes.put(name, value);
            });
        }
        copy.sentTimestamp = sentTimestamp;
        copy.firstReceiveTimestamp = firstReceiveTimestamp;
        copy.receiveCount = receiveCount;
        copy.receiveCountOnArrival = receiveCountOnArrival;
        copy.md5OfBody = md5OfBody;
        copy.md5OfMessageAttributes = md5OfMessageAttributes;
        copy.messageGroupId = messageGroupId;
        copy.messageDeduplicationId = messageDeduplicationId;
        copy.sequenceNumber = sequenceNumber;
        copy.originalSourceQueueUrl = originalSourceQueueUrl;
        copy.deadLetterQueueSourceArn = deadLetterQueueSourceArn;
        copy.awsTraceHeader = awsTraceHeader;
        copy.senderId = senderId;
        copy.retentionStartTimestamp = retentionStartTimestamp;
        copy.receiptHandle = receiptHandle;
        copy.visibleAt = visibleAt;
        return copy;
    }

    /** A copy for delivery to another queue by StartMessageMoveTask. The content carries over. AWS
     *  gives it a new message id, per-receive state (receive count, first-receive timestamp,
     *  receipt handle, visibility) starts over, and it no longer names a dead-letter source. The
     *  source instance is untouched so a failed delivery can put it back as it was. */
    public Message copyForRedrive() {
        return copyForRedrive(Instant.now());
    }

    public Message copyForRedrive(Instant retentionStart) {
        Message copy = copy();
        copy.messageId = UUID.randomUUID().toString();
        if (copy.messageAttributes == null) {
            copy.messageAttributes = new HashMap<>();
        }
        copy.receiveCount = 0;
        copy.receiveCountOnArrival = 0;
        copy.deadLetterQueueSourceArn = null;
        copy.firstReceiveTimestamp = null;
        copy.receiptHandle = null;
        copy.visibleAt = null;
        copy.retentionStartTimestamp = retentionStart;
        return copy;
    }

    public String getMessageId() { return messageId; }
    public void setMessageId(String messageId) { this.messageId = messageId; }

    public String getBody() { return body; }
    public void setBody(String body) { this.body = body; }

    public Map<String, MessageAttributeValue> getMessageAttributes() { return messageAttributes; }
    public void setMessageAttributes(Map<String, MessageAttributeValue> messageAttributes) { this.messageAttributes = messageAttributes; }

    public Instant getSentTimestamp() { return sentTimestamp; }
    public void setSentTimestamp(Instant sentTimestamp) { this.sentTimestamp = sentTimestamp; }

    public Instant getFirstReceiveTimestamp() { return firstReceiveTimestamp; }
    public void setFirstReceiveTimestamp(Instant firstReceiveTimestamp) { this.firstReceiveTimestamp = firstReceiveTimestamp; }

    public int getReceiveCount() { return receiveCount; }
    public void setReceiveCount(int receiveCount) { this.receiveCount = receiveCount; }

    public int getReceiveCountOnArrival() { return receiveCountOnArrival; }
    public void setReceiveCountOnArrival(int receiveCountOnArrival) { this.receiveCountOnArrival = receiveCountOnArrival; }

    public String getMd5OfBody() { return md5OfBody; }
    public void setMd5OfBody(String md5OfBody) { this.md5OfBody = md5OfBody; }

    public String getMd5OfMessageAttributes() { return md5OfMessageAttributes; }
    public void setMd5OfMessageAttributes(String md5OfMessageAttributes) { this.md5OfMessageAttributes = md5OfMessageAttributes; }

    public String getReceiptHandle() { return receiptHandle; }
    public void setReceiptHandle(String receiptHandle) { this.receiptHandle = receiptHandle; }

    public Instant getVisibleAt() { return visibleAt; }
    public void setVisibleAt(Instant visibleAt) { this.visibleAt = visibleAt; }

    public String getMessageGroupId() { return messageGroupId; }
    public void setMessageGroupId(String messageGroupId) { this.messageGroupId = messageGroupId; }

    public String getMessageDeduplicationId() { return messageDeduplicationId; }
    public void setMessageDeduplicationId(String messageDeduplicationId) { this.messageDeduplicationId = messageDeduplicationId; }

    public long getSequenceNumber() { return sequenceNumber; }
    public void setSequenceNumber(long sequenceNumber) { this.sequenceNumber = sequenceNumber; }

    public String getOriginalSourceQueueUrl() { return originalSourceQueueUrl; }
    public void setOriginalSourceQueueUrl(String originalSourceQueueUrl) { this.originalSourceQueueUrl = originalSourceQueueUrl; }

    public String getDeadLetterQueueSourceArn() { return deadLetterQueueSourceArn; }
    public void setDeadLetterQueueSourceArn(String deadLetterQueueSourceArn) { this.deadLetterQueueSourceArn = deadLetterQueueSourceArn; }

    public String getAwsTraceHeader() { return awsTraceHeader; }
    public void setAwsTraceHeader(String awsTraceHeader) { this.awsTraceHeader = awsTraceHeader; }

    public String getSenderId() { return senderId; }
    public void setSenderId(String senderId) { this.senderId = senderId; }

    public Instant getRetentionStartTimestamp() { return retentionStartTimestamp; }
    public void setRetentionStartTimestamp(Instant retentionStartTimestamp) { this.retentionStartTimestamp = retentionStartTimestamp; }

    @JsonIgnore
    public boolean isExpired(Instant cutoff) {
        Instant start = retentionStartTimestamp != null ? retentionStartTimestamp : sentTimestamp;
        return start != null && !start.isAfter(cutoff);
    }

    @JsonIgnore
    public boolean isVisible() {
        return isVisible(Instant.now());
    }

    public boolean isVisible(Instant now) {
        return visibleAt == null || !now.isBefore(visibleAt);
    }

    public void updateMd5OfMessageAttributes() {
        this.md5OfMessageAttributes = computeMessageAttributesMd5(messageAttributes);
    }

    public static String computeMessageAttributesMd5(Map<String, MessageAttributeValue> messageAttributes) {
        if (messageAttributes == null || messageAttributes.isEmpty()) {
            return null;
        }
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(bos);

            List<String> keys = new ArrayList<>(messageAttributes.keySet());
            Collections.sort(keys);

            for (String key : keys) {
                MessageAttributeValue val = messageAttributes.get(key);
                byte[] nameBytes = key.getBytes(StandardCharsets.UTF_8);
                dos.writeInt(nameBytes.length);
                dos.write(nameBytes);

                byte[] typeBytes = val.getDataType().getBytes(StandardCharsets.UTF_8);
                dos.writeInt(typeBytes.length);
                dos.write(typeBytes);

                if (val.getBinaryValue() != null) {
                    dos.write(2); // Binary type
                    dos.writeInt(val.getBinaryValue().length);
                    dos.write(val.getBinaryValue());
                } else {
                    dos.write(1); // String or Number
                    byte[] valBytes = val.getStringValue().getBytes(StandardCharsets.UTF_8);
                    dos.writeInt(valBytes.length);
                    dos.write(valBytes);
                }
            }

            return Digests.md5Hex(bos.toByteArray());
        } catch (Exception ignored) {
            // Attribute serialization failure falls back to null MD5
            return null;
        }
    }
}
