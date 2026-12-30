package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.core.common.XmlParser.XmlElement;
import io.floci.aws.services.s3.model.RedirectAllRequestsTo;
import io.floci.aws.services.s3.model.WebsiteConfiguration;
import io.floci.aws.services.s3.model.WebsiteRoutingRule;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static io.floci.aws.services.s3.S3ArgumentRefusals.invalidArgument;

/**
 * Reads a {@code WebsiteConfiguration} request body and writes the GetBucketWebsite response.
 *
 * <p>The body is checked against the schema first and then for its values, so a rule without a {@code Redirect}
 * answers MalformedXML even when an earlier rule holds an invalid code. Codes and messages are the ones S3 was
 * recorded answering in aws-emulator-evaluation-suite ({@code wire/s3/website-*.json}).
 */
final class S3WebsiteConfigurationXml {

    private static final String ROOT = "WebsiteConfiguration";
    private static final int MAX_ROUTING_RULES = 50;

    /** S3 describes these as "3XX except 300" but refuses others in that range, such as 306 and 399. */
    private static final Set<String> REDIRECT_CODES = Set.of("301", "302", "303", "304", "305", "307", "308");

    private S3WebsiteConfigurationXml() {
    }

    static WebsiteConfiguration parse(String xml) {
        XmlElement root = XmlParser.parseDocumentElementTree(xml);
        if (root == null || !ROOT.equals(root.name())) {
            throw S3Controller.malformedXml();
        }
        requireAtMostOneOf(root, "IndexDocument", "ErrorDocument", "RedirectAllRequestsTo", "RoutingRules");
        String index = onlyChildText(root.child("IndexDocument"), "Suffix");
        String error = onlyChildText(root.child("ErrorDocument"), "Key");
        XmlElement redirectAll = root.child("RedirectAllRequestsTo");
        List<XmlElement> rules = ruleElements(root.child("RoutingRules"));

        if (redirectAll != null) {
            requireAtMostOneOf(redirectAll, "HostName", "Protocol");
            if (redirectAll.child("HostName") == null) {
                throw S3Controller.malformedXml();
            }
            if (root.children().size() > 1) {
                throw invalidArgument("RedirectAllRequestsTo cannot be provided in conjunction with other Routing Rules.",
                        "RedirectAllRequestsTo", "not null");
            }
            return new WebsiteConfiguration(parseRedirectAll(redirectAll));
        }
        if (index == null) {
            throw invalidArgument("A value for IndexDocument Suffix must be provided if RedirectAllRequestsTo is empty",
                    "IndexDocument", "null");
        }
        if (index.isEmpty() || index.contains("/")) {
            throw invalidArgument("The IndexDocument Suffix is not well formed", "IndexDocument", index);
        }
        if (error != null && error.isEmpty()) {
            throw invalidArgument("The ErrorDocument Key is not well formed", "ErrorDocument", error);
        }
        if (rules.size() > MAX_ROUTING_RULES) {
            throw invalidRequest(rules.size() + " routing rules provided, the number of routing rules in a website "
                    + "configuration is limited to " + MAX_ROUTING_RULES + ".");
        }
        WebsiteConfiguration configuration = new WebsiteConfiguration(index, error);
        if (!rules.isEmpty()) {
            configuration.setRoutingRules(rules.stream().map(S3WebsiteConfigurationXml::parseRule).toList());
        }
        return configuration;
    }

    private static List<XmlElement> ruleElements(XmlElement routingRules) {
        if (routingRules == null) {
            return List.of();
        }
        List<XmlElement> rules = routingRules.children();
        if (rules.isEmpty() || routingRules.count("RoutingRule") != rules.size()) {
            throw S3Controller.malformedXml();
        }
        for (XmlElement rule : rules) {
            requireAtMostOneOf(rule, "Condition", "Redirect");
            if (rule.child("Redirect") == null) {
                throw S3Controller.malformedXml();
            }
            requireAtMostOneOf(rule.child("Redirect"),
                    "Protocol", "HostName", "ReplaceKeyPrefixWith", "ReplaceKeyWith", "HttpRedirectCode");
            requireNumber(rule.child("Redirect"), "HttpRedirectCode");
            if (rule.child("Condition") != null) {
                requireAtMostOneOf(rule.child("Condition"), "KeyPrefixEquals", "HttpErrorCodeReturnedEquals");
                requireNumber(rule.child("Condition"), "HttpErrorCodeReturnedEquals");
            }
        }
        return rules;
    }

    private static WebsiteRoutingRule parseRule(XmlElement rule) {
        return new WebsiteRoutingRule(parseCondition(rule.child("Condition")), parseRedirect(rule.child("Redirect")));
    }

    private static WebsiteRoutingRule.Condition parseCondition(XmlElement condition) {
        if (condition == null) {
            return null;
        }
        if (condition.children().isEmpty()) {
            throw invalidRequest("Condition cannot be empty. To redirect all requests without a condition, "
                    + "the condition element shouldn't be present.");
        }
        String errorCode = textOf(condition, "HttpErrorCodeReturnedEquals");
        if (errorCode != null && !isErrorCode(errorCode)) {
            throw invalidRequest("The provided HTTP error code (" + shownCode(errorCode)
                    + ") is not valid. Valid codes are 4XX or 5XX.");
        }
        return new WebsiteRoutingRule.Condition(rawTextOf(condition, "KeyPrefixEquals"), errorCode);
    }

    private static WebsiteRoutingRule.Redirect parseRedirect(XmlElement redirect) {
        String hostName = rawTextOf(redirect, "HostName");
        if (hostName != null && hostName.isBlank()) {
            throw invalidRequest("The HostName cannot be blank. To redirect within the same domain, "
                    + "the element should not be present.");
        }
        if (hostName != null && hostName.chars().anyMatch(Character::isWhitespace)) {
            throw invalidRequest("The HostName cannot contain spaces.");
        }
        String protocol = parseProtocol(redirect);
        String prefix = rawTextOf(redirect, "ReplaceKeyPrefixWith");
        String key = rawTextOf(redirect, "ReplaceKeyWith");
        if (prefix != null && key != null) {
            throw invalidRequest("You can only define ReplaceKeyPrefix or ReplaceKey but not both.");
        }
        String redirectCode = textOf(redirect, "HttpRedirectCode");
        if (redirectCode != null && !REDIRECT_CODES.contains(redirectCode)) {
            throw invalidRequest("The provided HTTP redirect code (" + shownCode(redirectCode)
                    + ") is not valid. Valid codes are 3XX except 300.");
        }
        return new WebsiteRoutingRule.Redirect(protocol, hostName, prefix, key, redirectCode);
    }

    private static RedirectAllRequestsTo parseRedirectAll(XmlElement redirectAll) {
        String hostName = textOf(redirectAll, "HostName");
        if (hostName.isEmpty()) {
            throw invalidRequest("A host name must be provided to redirect all requests (e.g. \"example.com\").");
        }
        if (hostName.chars().anyMatch(c -> Character.isWhitespace(c) || "/?#@".indexOf(c) >= 0)) {
            throw new AwsException("MalformedXML", "RedirectAllRequestsTo.HostName must be a host name.", 400);
        }
        return new RedirectAllRequestsTo(hostName, parseProtocol(redirectAll));
    }

    private static String parseProtocol(XmlElement parent) {
        String protocol = textOf(parent, "Protocol");
        if (protocol == null || protocol.isEmpty()) {
            return null;
        }
        if (!"http".equals(protocol) && !"https".equals(protocol)) {
            throw invalidRequest("Invalid protocol, protocol can be http or https. "
                    + "If not defined the protocol will be selected automatically.");
        }
        return protocol;
    }

    /** S3 accepts 400 to 417 and 500 to 505, though its message names the whole 4XX and 5XX ranges. */
    private static boolean isErrorCode(String value) {
        if (!value.matches("[45]\\d{2}")) {
            return false;
        }
        int code = Integer.parseInt(value);
        return code <= 417 || (code >= 500 && code <= 505);
    }

    /** S3 reads an empty code as the number 0. */
    private static String shownCode(String code) {
        return code.isEmpty() ? "0" : code;
    }

    static String toXml(WebsiteConfiguration configuration) {
        XmlBuilder xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start(ROOT, AwsNamespaces.S3);
        RedirectAllRequestsTo redirectAll = configuration.getRedirectAllRequestsTo();
        if (redirectAll != null) {
            return xml.start("RedirectAllRequestsTo")
                    .elem("HostName", redirectAll.getHostName())
                    .elem("Protocol", redirectAll.getProtocol())
                    .end("RedirectAllRequestsTo")
                    .end(ROOT)
                    .build();
        }
        xml.start("IndexDocument").elem("Suffix", configuration.getIndexDocument()).end("IndexDocument");
        if (configuration.getErrorDocument() != null) {
            xml.start("ErrorDocument").elem("Key", configuration.getErrorDocument()).end("ErrorDocument");
        }
        if (configuration.getRoutingRules() != null) {
            xml.start("RoutingRules");
            configuration.getRoutingRules().forEach(rule -> appendRule(xml, rule));
            xml.end("RoutingRules");
        }
        return xml.end(ROOT).build();
    }

    private static void appendRule(XmlBuilder xml, WebsiteRoutingRule rule) {
        xml.start("RoutingRule");
        WebsiteRoutingRule.Condition condition = rule.condition();
        if (condition != null) {
            xml.start("Condition")
                    .elem("KeyPrefixEquals", condition.keyPrefixEquals())
                    .elem("HttpErrorCodeReturnedEquals", condition.httpErrorCodeReturnedEquals())
                    .end("Condition");
        }
        WebsiteRoutingRule.Redirect redirect = rule.redirect();
        xml.start("Redirect")
                .elem("Protocol", redirect.protocol())
                .elem("HostName", redirect.hostName())
                .elem("ReplaceKeyPrefixWith", redirect.replaceKeyPrefixWith())
                .elem("ReplaceKeyWith", redirect.replaceKeyWith())
                .elem("HttpRedirectCode", redirect.httpRedirectCode())
                .end("Redirect")
                .end("RoutingRule");
    }

    /** Refuses a child not in {@code allowed} and a child sent twice. */
    private static void requireAtMostOneOf(XmlElement parent, String... allowed) {
        List<String> names = Arrays.asList(allowed);
        for (XmlElement child : parent.children()) {
            if (!names.contains(child.name()) || parent.count(child.name()) > 1) {
                throw S3Controller.malformedXml();
            }
        }
    }

    /** Refuses a code that is not a number, as the schema does; an empty one passes and is refused for its value. */
    private static void requireNumber(XmlElement parent, String childName) {
        String value = textOf(parent, childName);
        if (value != null && !value.matches("\\d*")) {
            throw S3Controller.malformedXml();
        }
    }

    /** The text of {@code parent}'s one required child, or {@code null} when {@code parent} itself is absent. */
    private static String onlyChildText(XmlElement parent, String childName) {
        if (parent == null) {
            return null;
        }
        if (parent.children().size() != 1 || parent.child(childName) == null) {
            throw S3Controller.malformedXml();
        }
        return rawTextOf(parent, childName);
    }

    private static String textOf(XmlElement parent, String childName) {
        String value = rawTextOf(parent, childName);
        return value == null ? null : value.trim();
    }

    private static String rawTextOf(XmlElement parent, String childName) {
        XmlElement child = parent.child(childName);
        if (child == null) {
            return null;
        }
        if (!child.children().isEmpty()) {
            throw S3Controller.malformedXml();
        }
        return child.rawText();
    }

    private static AwsException invalidRequest(String message) {
        return new AwsException("InvalidRequest", message, 400);
    }
}
