package io.floci.aws.services.sagemaker;

/**
 * SageMaker Runtime's {@code ModelError}: the model container answered with an error, or could not be reached.
 * The original status and message are those of the container, null when it gave no answer.
 */
public class SageMakerModelErrorException extends RuntimeException {

    private final Integer originalStatusCode;
    private final String originalMessage;

    SageMakerModelErrorException(int originalStatusCode, String originalMessage) {
        super("Received " + (originalStatusCode < 500 ? "client" : "server") + " error (" + originalStatusCode
                + ") from primary with message \"" + originalMessage + "\"");
        this.originalStatusCode = originalStatusCode;
        this.originalMessage = originalMessage;
    }

    SageMakerModelErrorException(String message, Throwable cause) {
        super(message, cause);
        this.originalStatusCode = null;
        this.originalMessage = null;
    }

    public Integer originalStatusCode() {
        return originalStatusCode;
    }

    public String originalMessage() {
        return originalMessage;
    }
}
