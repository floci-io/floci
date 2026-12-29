package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.amplify.SiteServerProxy.Reply;
import io.floci.aws.services.amplifygen3.Gen3EmailTemplates.Email;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.ses.model.EmailContent;
import io.floci.aws.services.ses.model.SendEmailRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Sends the emails that {@link Gen3AuthSidecar} makes, through Amazon SES of Floci as other services do, so they are
 * where every email is. The SMTP server of an app is never connected to: it only decides on the sender and the
 * templates.
 */
@ApplicationScoped
class Gen3AuthEmails {

    /** Of an answer of the sidecar: the emails that the request made. */
    static final String EMAILS = "x-emails";
    private static final String LOCALE = "X-AmplifyGen3-Locale";
    // AWS does not say what its shared sender is called. This is that of its local backend.
    private static final String SENDER = "noreply@amplifygen3.local";
    private static final Logger LOG = Logger.getLogger(Gen3AuthEmails.class);

    private final SesService ses;
    private final ObjectMapper mapper;

    @Inject
    Gen3AuthEmails(SesService ses, ObjectMapper mapper) {
        this.ses = ses;
        this.mapper = mapper;
    }

    /** The language a client names that no template can be written in, if it names one. */
    static Optional<String> unsupported(List<Map.Entry<String, String>> headers) {
        return header(headers, LOCALE)
                .filter(named -> !Gen3EmailTemplates.locales().contains(Gen3EmailTemplates.baseOf(named)));
    }

    /** The language of a request: the one its client names, or else the one its browser likes best, or null. */
    static String language(List<Map.Entry<String, String>> headers) {
        return header(headers, LOCALE).or(() -> header(headers, "Accept-Language").flatMap(Gen3AuthEmails::first))
                .orElse(null);
    }

    private static Optional<String> first(String accepted) {
        try {
            return Locale.LanguageRange.parse(accepted).stream().map(Locale.LanguageRange::getRange)
                    .filter(range -> !range.startsWith("*")).findFirst();
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static Optional<String> header(List<Map.Entry<String, String>> headers, String name) {
        return headers.stream().filter(header -> header.getKey().equalsIgnoreCase(name)).map(Map.Entry::getValue)
                .map(String::strip).filter(value -> !value.isEmpty()).findFirst();
    }

    /** {@code reply} without the emails, which are sent. Whoever asked is not told of one that cannot be. */
    Reply send(Gen3Branch branch, List<Map.Entry<String, String>> asked, Reply reply) {
        Optional<String> emails = header(reply.headers(), EMAILS);
        if (emails.isEmpty()) {
            return reply;
        }
        JsonNode settings = Gen3AuthSettings.of(branch.auth());
        String language = language(asked);
        try {
            for (JsonNode email : mapper.readTree(Base64.getDecoder().decode(emails.get()))) {
                send(branch, settings, language, email);
            }
        } catch (AwsException | JacksonException | IllegalArgumentException e) {
            LOG.warnv(e, "An email of the sign-in of {0} could not be sent", branch.arn());
        }
        List<Map.Entry<String, String>> headers = new ArrayList<>(reply.headers());
        headers.removeIf(header -> header.getKey().equalsIgnoreCase(EMAILS));
        return new Reply(reply.status(), headers, reply.length(), reply.body(), reply.exchange());
    }

    private void send(Gen3Branch branch, JsonNode settings, String language, JsonNode email) {
        String appName = settings.path("appName").stringValue(Gen3AuthSettings.APP_NAME);
        JsonNode smtp = settings.path("platform").path("customEmail").path("smtp");
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("appName", appName);
        email.path("variables").properties()
                .forEach(variable -> variables.put(variable.getKey(), variable.getValue().stringValue()));
        Email made = Gen3EmailTemplates.render(email.path("flow").stringValue(),
                smtp.isMissingNode() ? Map.of() : branch.emailTemplates(), language, variables);
        String from = smtp.path("from").stringValue(sender(appName));
        String replyTo = smtp.path("replyTo").stringValue(null);
        ses.sendServiceEmail(SendEmailRequest.builder().source(from)
                .replyToAddresses(replyTo == null ? List.of() : List.of(replyTo))
                .toAddresses(List.of(email.path("to").stringValue())).region(branch.region())
                .content(new EmailContent.Simple(made.subject(), made.text(), made.html(), List.of())).build());
    }

    private static String sender(String appName) {
        return "\"" + appName.replaceAll("[\\p{Cntrl}]", " ").replace("\\", "\\\\").replace("\"", "\\\"") + "\" <"
                + SENDER + ">";
    }
}
