package io.floci.aws.services.cognito;

import io.floci.aws.core.common.Digests;
import io.floci.aws.services.cognito.model.TermsDocument;
import io.floci.aws.services.cognito.model.UserPoolClient;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * What a hosted page shows of an app client's settings: the CSS and logo on the classic hosted UI, under the class
 * names the developer guide gives, and on managed login the links to the client's terms documents at sign-up.
 */
final class CognitoPageBranding {

    private static final String POLICY = "default-src 'none'; base-uri 'none'; frame-ancestors 'none'";

    /** The developer guide's "Managed login languages" and "Terms documents" names of each {@code lang} value. */
    private static final Map<String, String> TERMS_LANGUAGES = Map.ofEntries(
            Map.entry("de", "cognito:german"),
            Map.entry("en", "cognito:english"),
            Map.entry("es", "cognito:spanish"),
            Map.entry("fr", "cognito:french"),
            Map.entry("id", "cognito:bahasa-indonesia"),
            Map.entry("nl", "cognito:dutch"),
            Map.entry("it", "cognito:italian"),
            Map.entry("ja", "cognito:japanese"),
            Map.entry("ko", "cognito:korean"),
            Map.entry("pt-BR", "cognito:portuguese-brazil"),
            Map.entry("zh-CN", "cognito:chinese-simplified"),
            Map.entry("zh-TW", "cognito:chinese-traditional"));

    /** A page with nothing of the client's on it. */
    static final CognitoPageBranding NONE = new CognitoPageBranding(null, null);

    private final String css;
    private final String logoUrl;

    /** @param css the client's style sheet, or null; @param logoUrl where its logo is, or null */
    CognitoPageBranding(String css, String logoUrl) {
        // "</" would end the style element. In CSS the escaped slash is the same character.
        this.css = css == null ? null : css.replace("</", "<\\/");
        this.logoUrl = logoUrl;
    }

    /** The page's style element, empty without a style sheet. */
    String style() {
        return css == null ? "" : "  <style>" + css + "</style>\n";
    }

    /** The banner that holds the logo, empty without one. */
    String banner() {
        return logoUrl == null ? "" : "    <div class=\"banner-customizable\"><img class=\"logo-customizable\" src=\""
                + CognitoHtml.escape(logoUrl) + "\" alt=\"\"></div>\n";
    }

    /** {@code markup} of a page body with the class names a style sheet can select, unchanged without one. */
    String classed(String markup) {
        if (css == null) {
            return markup;
        }
        return markup.replace("<body>", "<body class=\"background-customizable\">")
                .replace("<h1>", "<h1 class=\"textDescription-customizable\">")
                .replace("<p role=\"alert\">", "<p class=\"errorMessage-customizable\" role=\"alert\">")
                .replace("<a href=", "<a class=\"idpButton-customizable\" href=")
                .replace("<label ", "<label class=\"label-customizable\" ")
                .replace("<input id=", "<input class=\"inputField-customizable\" id=")
                .replace("<button ", "<button class=\"submitButton-customizable\" ");
    }

    /** The page's Content-Security-Policy, which lets in this style sheet and logo alone. */
    String contentSecurityPolicy() {
        String policy = POLICY;
        if (css != null) {
            policy += "; style-src 'sha256-"
                    + Base64.getEncoder().encodeToString(Digests.sha256(css.getBytes(StandardCharsets.UTF_8))) + "'";
        }
        return logoUrl == null ? policy : policy + "; img-src " + logoUrl;
    }

    /**
     * The sign-up page's agreement to the client's terms, in the language {@code lang} names or else at the default
     * link. AWS shows it once the client has both documents.
     */
    static String termsAgreement(UserPoolClient client, String lang) {
        String termsOfUse = link(client, CognitoTermsDocuments.TERMS_OF_USE, lang, "Terms of use");
        String privacyPolicy = link(client, CognitoTermsDocuments.PRIVACY_POLICY, lang, "Privacy policy");
        return termsOfUse == null || privacyPolicy == null ? ""
                : "<p>By signing up, you agree to our " + termsOfUse + " and " + privacyPolicy + ".</p>";
    }

    private static String link(UserPoolClient client, String name, String lang, String text) {
        List<TermsDocument> named = client.getTermsDocuments().stream()
                .filter(document -> name.equals(document.termsName()))
                .toList();
        if (named.isEmpty()) {
            return null;
        }
        Map<String, String> links = named.get(0).links();
        String language = lang == null ? null : TERMS_LANGUAGES.get(lang);
        String url = links.getOrDefault(language == null ? CognitoTermsDocuments.DEFAULT_LANGUAGE : language,
                links.get(CognitoTermsDocuments.DEFAULT_LANGUAGE));
        // Cognito stores any printable text as a link; only a web address is made one a browser follows.
        return url.startsWith("https://") || url.startsWith("http://")
                ? "<a href=\"" + CognitoHtml.escape(url) + "\">" + text + "</a>" : text;
    }
}
