package io.floci.aws.services.bedrock;

/** Why a batch inference job fails; the message is the one the job answers. */
final class BatchInferenceFailure extends RuntimeException {

    BatchInferenceFailure(String message) {
        super(message);
    }
}
