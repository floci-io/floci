package io.floci.aws.services.mwaa.proxy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** The IAM Identity Center side of signing in to one environment, by its device code flow. */
public interface IdentityCenterSignIn {

    /** Starts a sign-in. A {@link SignInException} says why it cannot. */
    DeviceCode start();

    /**
     * The user who confirmed the code; empty while the code waits to be confirmed. A code answers with its user once.
     * A {@link SignInException} says why there is no answer.
     */
    Optional<User> user(DeviceCode code);

    /**
     * Opens the session of the user with the role, and gives the name Airflow has it checked under at each request;
     * empty when IAM is not enforced.
     */
    Optional<String> session(User user, Role role);

    /** {@code userCode} is what the user confirms at {@code verificationUri}. */
    record DeviceCode(String deviceCode, String userCode, String verificationUri, Instant expiresAt) {
    }

    /**
     * A user of the identity store with the roles they can take in the environment's account, never none, the names of
     * their groups, and those of them that are a team of the environment.
     */
    record User(String id, List<Role> roles, Set<String> groups, Set<String> teams) {
    }

    /** A Permission Set of the user, by name and ARN, and how long a session in the Airflow UI with it lasts. */
    record Role(String name, String permissionSetArn, Duration session) {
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
