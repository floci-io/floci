package io.floci.aws.core.common;

import java.util.regex.Pattern;

/** The email address an AWS account can have, as Organizations and Account Management take it. */
public final class AccountEmails {

    private static final int MIN_LENGTH = 6;
    private static final int MAX_LENGTH = 64;
    private static final Pattern ADDRESS = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");

    private AccountEmails() {
    }

    public static boolean isValid(String email) {
        return email.length() >= MIN_LENGTH && email.length() <= MAX_LENGTH && ADDRESS.matcher(email).matches();
    }
}
