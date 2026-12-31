package io.floci.aws.core.common;

import io.netty.handler.codec.http.HttpHeaderValidationUtil;

/**
 * What a header field must be to go on the wire as one header line (RFC 9110, section 5).
 *
 * <p>A name is a token, so it holds no separator, space or line break. A value holds no control
 * character other than horizontal tab: no NUL, CR or LF, and no DEL. Ruling out CR and LF also
 * rules out an obs-fold, a line break followed by a space, which RFC 9110 forbids a sender to
 * generate. A value that a caller, a function or a template can shape has to pass these checks
 * before it is sent, so it cannot add header lines of its own.
 */
public final class HttpHeaderFields {

    private static final char HORIZONTAL_TAB = '\t';
    private static final char DELETE = 0x7F;

    private HttpHeaderFields() {
    }

    /** Whether {@code name} is an RFC 9110 field name: a token, so it cannot carry a separator or a line break. */
    public static boolean isValidName(String name) {
        return name != null && !name.isEmpty() && HttpHeaderValidationUtil.validateToken(name) == -1;
    }

    /** Whether {@code value} holds no control character other than horizontal tab. */
    public static boolean isValidValue(String value) {
        if (value == null) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < ' ' && c != HORIZONTAL_TAB) || c == DELETE) {
                return false;
            }
        }
        return true;
    }

    /** Whether {@code name} and {@code value} make a header field that stays one header line. */
    public static boolean isValid(String name, String value) {
        return isValidName(name) && isValidValue(value);
    }
}
