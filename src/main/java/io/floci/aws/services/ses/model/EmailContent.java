package io.floci.aws.services.ses.model;

import tools.jackson.databind.JsonNode;

import java.util.List;

/**
 * The body of a send, mirroring the v2 {@code EmailContent} union: exactly one of a simple
 * message, a template, or a raw MIME message. A stored template and inline template content are
 * separate variants here, since the controllers have already resolved the v2 selector
 * (TemplateName, TemplateArn or TemplateContent) by the time a request is built.
 */
public sealed interface EmailContent {

    record Simple(String subject, String bodyText, String bodyHtml, List<MessageHeader> headers,
                  List<MessageAttachment> attachments) implements EmailContent {

        public Simple(String subject, String bodyText, String bodyHtml, List<MessageHeader> headers) {
            this(subject, bodyText, bodyHtml, headers, List.of());
        }

        public boolean hasHeaders() {
            return headers != null && !headers.isEmpty();
        }

        public boolean hasAttachments() {
            return attachments != null && !attachments.isEmpty();
        }

        public Simple withSafeHeaders() {
            if (!hasHeaders()) {
                return this;
            }
            return new Simple(subject, bodyText, bodyHtml, headers.stream().filter(MessageHeader::isSafe).toList(),
                    attachments);
        }
    }

    /**
     * The two template variants, the only content a bulk send's default content can be.
     */
    sealed interface TemplateContent extends EmailContent {
    }

    record Template(String templateName, JsonNode templateData, List<MessageHeader> headers)
            implements TemplateContent {
    }

    record InlineTemplate(String subject, String textPart, String htmlPart, JsonNode templateData,
                          List<MessageHeader> headers) implements TemplateContent {
    }

    /**
     * A raw send reads the envelope's to, cc and bcc as one flat destination list, and falls back
     * to the MIME headers when that list is empty. It ignores {@code replyToAddresses}: the
     * message carries its own Reply-To header. {@code fromHeaderAsFallback} marks a v2 send, which
     * reads the From header only in place of a missing sender parameter: it skips the header's
     * syntax and length checks when the sender is given and words a malformed one as an invalid
     * From address (probe-confirmed). A v1 send always checks the header with JavaMail's messages.
     */
    record Raw(String data, boolean fromHeaderAsFallback) implements EmailContent {

        public Raw(String data) {
            this(data, false);
        }

        public boolean checksFromHeader(boolean senderGiven) {
            return !fromHeaderAsFallback || !senderGiven;
        }

        /**
         * Whether the message's X-SES-RETURN-PATH-ARN names the return path's identity: on v1, whose
         * SendRawEmail documents it beside X-SES-SOURCE-ARN and X-SES-FROM-ARN, and not on v2, whose
         * SendEmail names those two alone for raw content ("the FromEmailAddressIdentityArn value
         * overrides the X-SES-SOURCE-ARN and X-SES-FROM-ARN headers specified in raw email message
         * content").
         */
        public boolean readsReturnPathArnHeader() {
            return !fromHeaderAsFallback;
        }

        /**
         * Whether the sending-authorization ARN the request gives its From address overrides the
         * message's X-SES-SOURCE-ARN and X-SES-FROM-ARN as one: on v2, whose SendEmail says "the
         * FromEmailAddressIdentityArn value overrides the X-SES-SOURCE-ARN and X-SES-FROM-ARN
         * headers", and not on v1, whose SendRawEmail gives each header a member of its own.
         */
        public boolean oneArnOverridesHeaders() {
            return fromHeaderAsFallback;
        }
    }
}
