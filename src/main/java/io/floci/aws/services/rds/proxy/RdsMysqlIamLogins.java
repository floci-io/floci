package io.floci.aws.services.rds.proxy;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.rds.model.DatabaseEngine;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

/**
 * The password the RDS for MySQL and MariaDB proxy logs the backend in with for an IAM user once its token is
 * valid, so the session is a login of that user, as on RDS. Every IAM user's accounts hold the hash of this one
 * password, which only Floci knows, so no client can log in as one with a password, an account renamed with
 * {@code RENAME USER} stays an IAM user, as on RDS, and the hash is the same in every copy of the data: a snapshot
 * restore, a read replica, another member of a cluster. The password is generated once and kept with the RDS state.
 *
 * <p>The proxy creates an IAM user with {@link #NO_MATCHING_PASSWORD_HASH}, as it did before IAM users had this
 * password; the user's first IAM login then gives each of its accounts that still has that hash the password's, so
 * the IAM users created before are handled the same way.
 */
@ApplicationScoped
public class RdsMysqlIamLogins {

    /** The hash the proxy writes in place of {@code AWSAuthenticationPlugin}, which no password hashes to. */
    static final String NO_MATCHING_PASSWORD_HASH = "*0000000000000000000000000000000000000000";
    /** There is one password per installation, so it is kept under a fixed account, not the configurable default. */
    static final String STORE_ACCOUNT = "000000000000";
    static final String STORE_KEY = "mysql-iam-password";
    private static final int PASSWORD_BYTES = 32;
    /**
     * Changes only a grant table row that still holds {@link #NO_MATCHING_PASSWORD_HASH}, in one statement, so an
     * account an administrator changed or recreated after the login was refused is left as they made it.
     */
    static final String MYSQL_SETTLE = "UPDATE mysql.user SET authentication_string = ? "
            + "WHERE User = ? AND plugin = 'mysql_native_password' AND authentication_string = ?";
    /**
     * MariaDB keeps an account's authentication in {@code mysql.global_priv}, which {@code mysql.user} is a view of.
     * Only the {@code mysql_native_password} string changes, so the account's other authentication methods stay.
     */
    static final String MARIADB_SETTLE = "UPDATE mysql.global_priv "
            + "SET Priv = JSON_SET(Priv, '$.authentication_string', ?) "
            + "WHERE User = ? AND JSON_VALUE(Priv, '$.plugin') = 'mysql_native_password' "
            + "AND JSON_VALUE(Priv, '$.authentication_string') = ?";
    static final String SETTLED = "SELECT 1 FROM mysql.user "
            + "WHERE User = ? AND plugin = 'mysql_native_password' AND authentication_string = ?";

    private final AccountAwareStorageBackend<String> passwordStore;
    private final SecureRandom random = new SecureRandom();
    private String password;

    @Inject
    public RdsMysqlIamLogins(StorageFactory storageFactory) {
        this(storageFactory.create("rds", "rds-mysql-iam-password.json", new TypeReference<Map<String, String>>() {
        }));
    }

    RdsMysqlIamLogins(AccountAwareStorageBackend<String> passwordStore) {
        this.passwordStore = passwordStore;
    }

    /** Logins with a password of their own that is never stored, for a proxy built outside CDI. */
    static RdsMysqlIamLogins inMemory() {
        return new RdsMysqlIamLogins(AccountAwareStorageBackend.inMemory(STORE_ACCOUNT));
    }

    /**
     * The password of every IAM user, which only the proxy knows. It is written to disk before it is first used, and
     * written again if a reset of Floci's state cleared it while the IAM users of a database may still hold it.
     */
    public synchronized String password() {
        Optional<String> stored = passwordStore.getForAccount(STORE_ACCOUNT, STORE_KEY);
        if (stored.isPresent()) {
            password = stored.get();
            return password;
        }
        if (password == null) {
            byte[] bytes = new byte[PASSWORD_BYTES];
            random.nextBytes(bytes);
            password = HexFormat.of().formatHex(bytes);
        }
        passwordStore.putForAccount(STORE_ACCOUNT, STORE_KEY, password);
        passwordStore.flush();
        return password;
    }

    /**
     * Gives each account of {@code user} that still has {@link #NO_MATCHING_PASSWORD_HASH} the hash of the
     * {@link #password}, over {@code master}, a connection of the instance's master user, and says whether the user
     * now has an account with that hash, which another login of the user may have given it in the meantime. An
     * account with any other hash is not an IAM user's, and is left alone. When it has one, the server reloads its
     * grant tables, also when an earlier call changed them but lost its connection before the reload.
     */
    public boolean settle(Connection master, DatabaseEngine engine, String user) throws SQLException {
        String hash = nativePasswordHash(password());
        boolean settled;
        try (PreparedStatement update = master.prepareStatement(
                engine == DatabaseEngine.MARIADB ? MARIADB_SETTLE : MYSQL_SETTLE)) {
            update.setString(1, hash);
            update.setString(2, user);
            update.setString(3, NO_MATCHING_PASSWORD_HASH);
            settled = update.executeUpdate() > 0;
        }
        if (!settled) {
            try (PreparedStatement accounts = master.prepareStatement(SETTLED)) {
                accounts.setString(1, user);
                accounts.setString(2, hash);
                try (ResultSet rows = accounts.executeQuery()) {
                    settled = rows.next();
                }
            }
        }
        if (settled) {
            // The server checks a login against its in-memory copy of the grant tables, which this reloads.
            try (Statement flush = master.createStatement()) {
                flush.execute("FLUSH PRIVILEGES");
            }
        }
        return settled;
    }

    /** What {@code mysql_native_password} stores for {@code password}: SHA-1 of its SHA-1, as upper-case hex. */
    static String nativePasswordHash(String password) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] stage1 = sha1.digest(password.getBytes(StandardCharsets.UTF_8));
            return "*" + HexFormat.of().withUpperCase().formatHex(sha1.digest(stage1));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-1 is not available", e);
        }
    }
}
