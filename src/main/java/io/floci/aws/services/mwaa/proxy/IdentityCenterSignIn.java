package io.floci.aws.services.mwaa.proxy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** The IAM Identity Center side of signing in to one environment, by its device code flow. */
public interface IdentityCenterSignIn {

    /** Starts a sign-in. A {@link SignInException} says why it cannot. */
    DeviceCode start();

    /**
     * The roles the user who confirmed the code can take in the environment's account, never none; empty while the code
     * waits to be confirmed. A code answers with its roles once. A {@link SignInException} says why there is no answer.
     */
    Optional<List<Role>> roles(DeviceCode code);

    /** {@code userCode} is what the user confirms at {@code verificationUri}. */
    record DeviceCode(String deviceCode, String userCode, String verificationUri, Instant expiresAt) {
    }

    /** A Permission Set of the user, and how long a session in the Airflow UI with it lasts. */
    record Role(String name, Duration session) {
    }

    /** A sign-in that cannot go on. The message is the one the user is shown. */
    class SignInException extends RuntimeException {

        private final int status;

        public SignInException(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }
}
