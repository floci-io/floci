package io.floci.aws.services.s3;

import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.services.s3.model.WebsiteRoutingRule;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Matches a website request against the bucket's routing rules and builds the redirect of the rule that applies.
 */
final class S3WebsiteRouting {

    private static final int DEFAULT_REDIRECT_CODE = 301;

    /** A percent sign that starts no escape. */
    private static final Pattern LITERAL_PERCENT = Pattern.compile("%(?![0-9A-Fa-f]{2})");

    /** Punctuation a URI may hold unescaped, so a replacement such as {@code #!/} or {@code page?key=} keeps its meaning. */
    private static final String URI_PUNCTUATION = "-._~:/?#[]@!$&'()*+,;=%";

    private S3WebsiteRouting() {
    }

    /** The first rule that applies to {@code key} before it is looked up, or {@code null}. */
    static WebsiteRoutingRule beforeLookup(List<WebsiteRoutingRule> rules, String key) {
        return firstMatch(rules, key, null);
    }

    /** The first rule that applies to {@code key} once its request failed with {@code status}, or {@code null}. */
    static WebsiteRoutingRule afterError(List<WebsiteRoutingRule> rules, String key, int status) {
        return firstMatch(rules, key, String.valueOf(status));
    }

    private static WebsiteRoutingRule firstMatch(List<WebsiteRoutingRule> rules, String key, String errorCode) {
        if (rules == null) {
            return null;
        }
        return rules.stream()
                .filter(rule -> matches(rule.condition(), key, errorCode))
                .findFirst()
                .orElse(null);
    }

    private static boolean matches(WebsiteRoutingRule.Condition condition, String key, String errorCode) {
        if (condition == null) {
            return true;
        }
        String expectedCode = condition.httpErrorCodeReturnedEquals();
        return (expectedCode == null || expectedCode.equals(errorCode)) && key.startsWith(keyPrefix(condition));
    }

    private static String keyPrefix(WebsiteRoutingRule.Condition condition) {
        return condition == null || condition.keyPrefixEquals() == null ? "" : condition.keyPrefixEquals();
    }

    static int redirectCode(WebsiteRoutingRule rule) {
        String code = rule.redirect().httpRedirectCode();
        return code == null ? DEFAULT_REDIRECT_CODE : Integer.parseInt(code);
    }

    /**
     * The absolute URL {@code rule} redirects to. {@code siteRoot} is the URL of the site's root as the request
     * reached it, with its trailing slash, and {@code rawKey} the key as sent, still percent-encoded: the part of it
     * the rule keeps is copied unchanged.
     */
    static String location(WebsiteRoutingRule rule, String scheme, String siteRoot, String rawKey) {
        WebsiteRoutingRule.Redirect redirect = rule.redirect();
        String root = redirect.hostName() != null ? redirect.hostName() + "/" : siteRoot;
        return absoluteUrl(redirect.protocol(), scheme, root + targetKey(rule, rawKey));
    }

    /** {@code hostAndPath} under {@code protocol}, or under the request's {@code scheme} when none is configured. */
    static String absoluteUrl(String protocol, String scheme, String hostAndPath) {
        return (protocol != null ? protocol : scheme) + "://" + hostAndPath;
    }

    private static String targetKey(WebsiteRoutingRule rule, String rawKey) {
        WebsiteRoutingRule.Redirect redirect = rule.redirect();
        if (redirect.replaceKeyWith() != null) {
            return encoded(redirect.replaceKeyWith());
        }
        if (redirect.replaceKeyPrefixWith() != null) {
            return encoded(redirect.replaceKeyPrefixWith()) + withoutPrefix(rawKey, keyPrefix(rule.condition()));
        }
        return rawKey;
    }

    /** Drops the decoded {@code prefix} from {@code rawKey}, where each of its bytes is one character or one escape. */
    private static String withoutPrefix(String rawKey, String prefix) {
        int index = 0;
        int remaining = prefix.getBytes(StandardCharsets.UTF_8).length;
        while (remaining > 0 && index < rawKey.length()) {
            if (rawKey.charAt(index) == '%') {
                index += 3;
                remaining--;
            } else {
                int codePoint = rawKey.codePointAt(index);
                index += Character.charCount(codePoint);
                remaining -= Character.toString(codePoint).getBytes(StandardCharsets.UTF_8).length;
            }
        }
        return rawKey.substring(Math.min(index, rawKey.length()));
    }

    private static String encoded(String replacement) {
        return SigV4Canonicalization.percentEncode(LITERAL_PERCENT.matcher(replacement).replaceAll("%25"),
                S3WebsiteRouting::isUriCharacter);
    }

    private static boolean isUriCharacter(int b) {
        return (b >= 'A' && b <= 'Z') || (b >= 'a' && b <= 'z') || (b >= '0' && b <= '9')
                || URI_PUNCTUATION.indexOf(b) >= 0;
    }
}
