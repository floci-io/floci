package io.floci.aws.services.account.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

/**
 * The verification of an account's primary contact phone number: the number once it is verified, and the
 * one-time passcode outstanding with the number it was sent to, which a change of the number drops.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class PhoneVerification {
    private String verifiedPhoneNumber;
    private String pendingPasscode;
    private String pendingPhoneNumber;
    private Instant pendingExpiresAt;

    public String getVerifiedPhoneNumber() {
        return verifiedPhoneNumber;
    }

    public void setVerifiedPhoneNumber(String verifiedPhoneNumber) {
        this.verifiedPhoneNumber = verifiedPhoneNumber;
    }

    public String getPendingPasscode() {
        return pendingPasscode;
    }

    public void setPendingPasscode(String pendingPasscode) {
        this.pendingPasscode = pendingPasscode;
    }

    public String getPendingPhoneNumber() {
        return pendingPhoneNumber;
    }

    public void setPendingPhoneNumber(String pendingPhoneNumber) {
        this.pendingPhoneNumber = pendingPhoneNumber;
    }

    public Instant getPendingExpiresAt() {
        return pendingExpiresAt;
    }

    public void setPendingExpiresAt(Instant pendingExpiresAt) {
        this.pendingExpiresAt = pendingExpiresAt;
    }

    /** Drops the outstanding passcode, which a verification or a failed attempt ends. */
    public void clearPending() {
        pendingPasscode = null;
        pendingPhoneNumber = null;
        pendingExpiresAt = null;
    }
}
