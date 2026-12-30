package io.floci.aws.services.cognito;

import io.floci.aws.services.cognito.model.CognitoUser;
import io.floci.core.storage.StorageBackend;

import java.util.function.Consumer;

/** Users in a state no request to the service brings them to. */
final class CognitoUserFixtures {

    private CognitoUserFixtures() {
    }

    /** Changes a user the service has and writes them back to its store, past the service's own checks. */
    static void changeStoredUser(CognitoService service, StorageBackend<String, CognitoUser> users, String poolId,
                                 String username, Consumer<CognitoUser> change) {
        CognitoUser user = service.adminGetUser(poolId, username);
        change.accept(user);
        users.put(poolId + "::" + user.getUsername(), user);
    }
}
