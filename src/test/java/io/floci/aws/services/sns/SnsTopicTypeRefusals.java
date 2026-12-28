package io.floci.aws.services.sns;

/** Messages AWS gives with InvalidParameter that tell a FIFO topic and a standard one apart. */
final class SnsTopicTypeRefusals {

    /** SetTopicAttributes, for a FIFO topic that would become a standard one. */
    static final String TYPE_CHANGE = "Invalid parameter: FifoTopic: Modifying topic type is not supported";
    /** SetTopicAttributes, for FifoTopic on a standard topic, which has no such attribute. */
    static final String UNKNOWN_ATTRIBUTE = "Invalid parameter: AttributeName";
    /** CreateTopic, for a name whose {@code .fifo} ending and FifoTopic disagree. */
    static final String TOPIC_NAME = "Invalid parameter: Topic Name";
    /** CreateTopic, for a FifoTopic that is no boolean; takes the value. */
    static final String NOT_A_BOOLEAN = "Invalid parameter: Attributes Reason: FifoTopic: Invalid value [%s]."
            + " Must be true or false.";
    /** Publish, for a FIFO topic. */
    static final String GROUP_REQUIRED = "Invalid parameter: The MessageGroupId parameter is required for FIFO topics";

    private SnsTopicTypeRefusals() {
    }
}
