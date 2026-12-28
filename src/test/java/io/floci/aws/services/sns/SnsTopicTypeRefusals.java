package io.floci.aws.services.sns;

/** Messages AWS gives with InvalidParameter that tell a FIFO topic and a standard one apart. */
final class SnsTopicTypeRefusals {

    /** SetTopicAttributes, for a FIFO topic that would become a standard one. */
    static final String TYPE_CHANGE = "Invalid parameter: FifoTopic: Modifying topic type is not supported";
    /** SetTopicAttributes, for FifoTopic on a standard topic, which has no such attribute. */
    static final String UNKNOWN_ATTRIBUTE = "Invalid parameter: AttributeName";
    /** Publish, for a FIFO topic. */
    static final String GROUP_REQUIRED = "Invalid parameter: The MessageGroupId parameter is required for FIFO topics";

    private SnsTopicTypeRefusals() {
    }
}
