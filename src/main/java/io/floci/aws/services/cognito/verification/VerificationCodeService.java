package io.floci.aws.services.cognito.verification;

import io.floci.aws.core.common.Digests;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.core.storage.StorageBackend;
import tools.jackson.core.type.TypeReference;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

/**
 * Generates, persists, and validates Cognito verification codes used for
 * SignUp confirmation, password reset, MFA SMS, and attribute verification.
 *
 * <p>Codes are stored as SHA-256(code + per-code salt) so even a storage dump
 * cannot reveal a valid code. The plaintext code is returned to the caller
 * once (at {@code issue}) and never persisted.
 *
 * <p>Rate-limiting: re-issuing for the same (poolId, username, purpose) within
 * {@link #RATE_LIMIT_WINDOW} throws {@link VerificationCodeException.Kind#RATE_LIMIT}.
 * Attempts: after {@link #MAX_ATTEMPTS} failed {@code consume} calls the code
 * is invalidated.
 *
 * <p>The {@code ttl} is caller-supplied (per AWS the sign-up confirmation code is valid
 * 24h; the forgot-password code expires sooner, ~1h) — wiring layers must pass the right
 * value per purpose. {@link #RATE_LIMIT_WINDOW} (30s) and {@link #MAX_ATTEMPTS} (5) are
 * emulation heuristics: AWS throttles resends and invalidates after repeated failures, but
 * does not publish the exact thresholds.
 */
public final class VerificationCodeService {

    // Emulation heuristics (not AWS-documented constants): AWS throttles resend frequency and
    // invalidates a code after repeated wrong attempts, but the exact values are not published.
    private static final Duration RATE_LIMIT_WINDOW = Duration.ofSeconds(30);
    private static final int MAX_ATTEMPTS = 5;
    private static final int SALT_BYTES = 16;
    private static final int CODE_LOCK_STRIPES = 256;

    private final StorageBackend<String, VerificationCode> store;
    private final Clock clock;
    private final SecureRandom random;
    /**
     * Stripes, by storage key, that make issuing, consuming and invalidating a code one step each: only
     * codes whose keys share a stripe wait on each other. Nothing but this service's store is called under
     * one, never a Lambda trigger or a Cognito lock, so no lock a caller holds around these methods can form
     * a cycle with it.
     */
    private final Object[] codeLocks = newCodeLocks();

    public VerificationCodeService(StorageFactory storageFactory, Clock clock) {
        this.store = storageFactory.create(
            "cognito",
            "cognito-verification-codes.json",
            new TypeReference<Map<String, VerificationCode>>() {}
        );
        this.clock = clock;
        this.random = new SecureRandom();
    }

    /**
     * Issue a new code for the given user/purpose. Returns the plaintext code
     * (caller must dispatch via SES/SNS). Subject to {@link #RATE_LIMIT_WINDOW}. Takes turns
     * with {@link #consume} for the same key, so redeeming the previous code cannot delete
     * this one.
     */
    public String issue(String userPoolId, String username,
                        VerificationCode.Purpose purpose, Duration ttl) {
        return issueTracked(userPoolId, username, purpose, ttl).code();
    }

    public record IssuedCode(String code, String hash) {
    }

    /** Issue a code with an identity that can safely withdraw only this issuance. */
    public IssuedCode issueTracked(String userPoolId, String username,
                                  VerificationCode.Purpose purpose, Duration ttl) {
        return issueTracked(userPoolId, username, purpose, ttl, null);
    }

    /** Bind the recipient before the code becomes visible to a concurrent confirmation or resend. */
    public String issueTo(String userPoolId, String username, VerificationCode.Purpose purpose, Duration ttl,
                          String destination) {
        return issueTracked(userPoolId, username, purpose, ttl, destination).code();
    }

    private IssuedCode issueTracked(String userPoolId, String username, VerificationCode.Purpose purpose,
                                    Duration ttl, String destination) {
        String key = VerificationCode.storageKey(userPoolId, username, purpose);
        synchronized (lockFor(key)) {
            return issueUnderLock(key, userPoolId, username, purpose, ttl, destination);
        }
    }

    private IssuedCode issueUnderLock(String key, String userPoolId, String username,
                                      VerificationCode.Purpose purpose, Duration ttl, String destination) {
        Optional<VerificationCode> existing = store.get(key);
        if (existing.isPresent() && !existing.get().isConsumed()) {
            Duration since = Duration.between(existing.get().getIssuedAt(), clock.instant());
            if (since.compareTo(RATE_LIMIT_WINDOW) < 0) {
                throw new VerificationCodeException(
                    VerificationCodeException.Kind.RATE_LIMIT,
                    "Attempt limit exceeded, please try again later");
            }
        }

        // Measured on AWS: the code of an email sign-in (USER_AUTH's EMAIL_OTP) has eight digits,
        // a sign-up, forgotten-password or attribute verification code six.
        String code = purpose == VerificationCode.Purpose.EMAIL_OTP
            ? String.format("%08d", random.nextInt(100_000_000))
            : String.format("%06d", random.nextInt(1_000_000));
        String salt = HexFormat.of().formatHex(randomBytes(SALT_BYTES));
        String hash = Digests.sha256Hex(code + salt);
        Instant now = clock.instant();

        VerificationCode vc = new VerificationCode(
            userPoolId, username, purpose, hash, salt, now, now.plus(ttl), MAX_ATTEMPTS
        );
        vc.setDestination(destination);
        store.put(key, vc);
        return new IssuedCode(code, hash);
    }

    /**
     * Validate a code. On success, marks it consumed. For the attribute-verification
     * purposes, retains the tombstone until it expires or a new code replaces it, so a
     * reused code answers {@code EXPIRED} rather than {@code NOT_FOUND}, validated against
     * a real Cognito pool for {@code VerifyUserAttribute} (see CognitoServiceTest /
     * CognitoAttributeVerificationIntegrationTest). {@link VerificationCode.Purpose#SIGNUP_CONFIRMATION}
     * and {@link VerificationCode.Purpose#PASSWORD_RESET} keep the original delete-on-consume
     * behavior instead, since that reuse case was never validated against real Cognito for
     * {@code ConfirmSignUp} or {@code ConfirmForgotPassword}. On any failure, throws
     * {@link VerificationCodeException} with the specific {@link VerificationCodeException.Kind}.
     *
     * <p>Concurrent calls for the same (poolId, username, purpose) key take turns, so a code
     * is redeemed once however many requests present it at the same moment, and every wrong
     * attempt counts.
     *
     * @return the destination recorded for the code, or null when it has none
     */
    public String consume(String userPoolId, String username,
                          VerificationCode.Purpose purpose, String code) {
        String key = VerificationCode.storageKey(userPoolId, username, purpose);
        synchronized (lockFor(key)) {
            return consumeUnderLock(key, purpose, code);
        }
    }

    /** Records where the active code for the (pool, user, purpose) is being sent. */
    public void bindDestination(String userPoolId, String username,
                                VerificationCode.Purpose purpose, String destination) {
        String key = VerificationCode.storageKey(userPoolId, username, purpose);
        synchronized (lockFor(key)) {
            store.get(key).ifPresent(code -> {
                code.setDestination(destination);
                store.put(key, code);
            });
        }
    }

    private String consumeUnderLock(String key, VerificationCode.Purpose purpose, String code) {
        VerificationCode vc = store.get(key).orElseThrow(() -> new VerificationCodeException(
            VerificationCodeException.Kind.NOT_FOUND,
            "Invalid verification code provided, please try again"));
        if (vc.isExpired(clock.instant())) {
            store.delete(key);
            throw new VerificationCodeException(
                VerificationCodeException.Kind.EXPIRED,
                "Invalid code provided, please request a code again");
        }
        if (vc.isConsumed()) {
            throw new VerificationCodeException(
                VerificationCodeException.Kind.EXPIRED,
                "Invalid code provided, please request a code again");
        }
        if (vc.getAttemptsRemaining() <= 0) {
            store.delete(key);
            // AWS returns the generic invalid-code message here too, never the
            // attempt counter (anti-enumeration). Matches the spec's
            // observation: same message as a wrong-code below.
            throw new VerificationCodeException(
                VerificationCodeException.Kind.MISMATCH,
                "Invalid verification code provided, please try again");
        }

        String expectedHash = Digests.sha256Hex(code + vc.getSalt());
        if (!constantTimeEquals(expectedHash, vc.getCodeHash())) {
            vc.decrementAttempts();
            if (vc.getAttemptsRemaining() <= 0) {
                store.delete(key); // exhausted — invalidate so even the real code fails
            } else {
                store.put(key, vc);
            }
            throw new VerificationCodeException(
                VerificationCodeException.Kind.MISMATCH,
                "Invalid verification code provided, please try again");
        }

        vc.markConsumed();
        if (retainsConsumedTombstone(purpose)) {
            store.put(key, vc);
        } else {
            store.delete(key);
        }
        return vc.getDestination();
    }

    private boolean retainsConsumedTombstone(VerificationCode.Purpose purpose) {
        return purpose == VerificationCode.Purpose.EMAIL_ATTRIBUTE_VERIFICATION
            || purpose == VerificationCode.Purpose.PHONE_ATTRIBUTE_VERIFICATION;
    }

    /** Remove any active code for the (pool, user, purpose). Idempotent. */
    public void invalidatePrevious(String userPoolId, String username,
                                   VerificationCode.Purpose purpose) {
        invalidate(VerificationCode.storageKey(userPoolId, username, purpose));
    }

    public boolean hasUsableCode(String userPoolId, String username,
                                 VerificationCode.Purpose purpose) {
        String key = VerificationCode.storageKey(userPoolId, username, purpose);
        synchronized (lockFor(key)) {
            return store.get(key).map(code -> !code.isConsumed()
                    && !code.isExpired(clock.instant())
                    && code.getAttemptsRemaining() > 0).orElse(false);
        }
    }

    /** Withdraw only the code issued by the caller, preserving a newer replacement. */
    public void invalidateIfCurrent(String userPoolId, String username,
                                    VerificationCode.Purpose purpose, IssuedCode issued) {
        String key = VerificationCode.storageKey(userPoolId, username, purpose);
        synchronized (lockFor(key)) {
            if (store.get(key).map(current -> current.getCodeHash().equals(issued.hash())).orElse(false)) {
                store.delete(key);
            }
        }
    }

    /**
     * Removes every code issued for a pool, for DeleteUserPool. Pool ids are caller-chosen via
     * floci:override-id and may contain a colon, so the key prefix alone also matches a distinct
     * pool whose id extends this one. The stored record's own userPoolId settles the boundary.
     * Keys are collected before deleting so the backing key set is not modified while iterated.
     */
    public void invalidateForPool(String userPoolId) {
        String prefix = userPoolId + ":";
        store.keys().stream()
            .filter(k -> k.startsWith(prefix))
            .filter(k -> store.get(k).map(c -> userPoolId.equals(c.getUserPoolId())).orElse(false))
            .toList()
            .forEach(this::invalidate);
    }

    /** Deletes a code in turn with {@link #consume}, which could otherwise write a wrong attempt back after it. */
    private void invalidate(String key) {
        synchronized (lockFor(key)) {
            store.delete(key);
        }
    }

    private Object lockFor(String key) {
        return codeLocks[Math.floorMod(key.hashCode(), CODE_LOCK_STRIPES)];
    }

    private static Object[] newCodeLocks() {
        Object[] locks = new Object[CODE_LOCK_STRIPES];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        random.nextBytes(b);
        return b;
    }

    private boolean constantTimeEquals(String a, String b) {
        if (a.length() != b.length()) return false;
        int r = 0;
        for (int i = 0; i < a.length(); i++) r |= a.charAt(i) ^ b.charAt(i);
        return r == 0;
    }
}
