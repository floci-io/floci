package io.floci.aws.services.ses;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.MimeMessages;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ses.address.SesAddressLength;
import io.floci.aws.services.ses.address.SesAddressSyntax;
import io.floci.aws.services.ses.mime.SesContentScan;
import io.floci.aws.services.ses.mime.SesMimeParser;
import io.floci.aws.services.ses.mime.SesRawMessage;
import io.floci.aws.services.ses.model.BulkEmailEntry;
import io.floci.aws.services.ses.model.BulkEmailEntryResult;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.Contact;
import io.floci.aws.services.ses.model.ContactListOptions;
import io.floci.aws.services.ses.model.CustomVerificationEmailTemplate;
import io.floci.aws.services.ses.model.DeliveryOptions;
import io.floci.aws.services.ses.model.EmailContent;
import io.floci.aws.services.ses.model.Identity;
import io.floci.aws.services.ses.model.ListManagementOptions;
import io.floci.aws.services.ses.model.MessageAttachment;
import io.floci.aws.services.ses.model.MessageHeader;
import io.floci.aws.services.ses.model.MessageSecurityOptions;
import io.floci.aws.services.ses.model.MessageTag;
import io.floci.aws.services.ses.model.SendBulkEmailRequest;
import io.floci.aws.services.ses.model.SendEmailRequest;
import io.floci.aws.services.ses.model.SentAttachment;
import io.floci.aws.services.ses.model.SentEmail;
import io.floci.aws.services.ses.model.SuppressedDestination;
import io.floci.aws.services.ses.model.SuppressionOptions;
import io.floci.aws.services.ses.model.Tag;
import io.floci.aws.services.ses.model.Tenant;
import io.floci.aws.services.ses.model.TenantResourceAssociation;
import io.floci.aws.services.ses.model.Topic;
import io.floci.aws.services.ses.model.TrackingOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.james.mime4j.dom.Message;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * What is left of the original single SES service after the store-based domain split and the
 * per-domain controller split that followed it: the flows that no one domain service can own. A
 * method belongs here only if it touches two or more domains or the send path, which is the
 * survival rule the store split established. Everything else lives in the domain service that
 * owns its store, and this class owns no store of its own.
 *
 * <p>What that leaves, by category:
 * <ul>
 *   <li>the send path, which assembles a message, applies the account, tenant and
 *       configuration-set gates, filters suppressed recipients, relays and records it, then
 *       publishes the send events;</li>
 *   <li>delete guards, where a tenant association or a policy cascade has to run around another
 *       domain's delete;</li>
 *   <li>configuration-set option validation, which probes the identity and dedicated-IP domains
 *       through injected callbacks;</li>
 *   <li>the tenant to resource associations and the tenant delete cascade;</li>
 *   <li>the ARN dispatch behind the tag operations, which routes one ARN to one of seven
 *       domains;</li>
 *   <li>the tenant-scoped suppression routing, which picks the tenant store or the account-wide
 *       one from a {@code TenantName}.</li>
 * </ul>
 *
 * <p>The name is historical. This is not the service for SES as a whole: SES is served by the
 * domain services in this package, with this class above them and
 * {@link SesSendController} and {@link SesQueryHandler} in front.
 */
@ApplicationScoped
public class SesService {

    private static final Logger LOG = Logger.getLogger(SesService.class);

    private static final int MAX_BULK_DESTINATIONS = 50;
    private static final int MAX_RECIPIENTS_PER_DESTINATION = 50;
    static final String CVET_SUCCESS_URL_INVALID = "The success redirection URL is invalid.";
    static final String CVET_FAILURE_URL_INVALID = "The failure redirection URL is invalid.";
    // Identities live in SesIdentityService (CRUD, verification, MAIL FROM, notifications, tags,
    // and the DKIM state machine with its Route53 lookup), which the v2 controller and the v1
    // handler call directly. The facade keeps the cross-domain flows (create's configuration-set
    // check, the tenant-guarded delete with its policy cascade, the default configuration set) and
    // the send-path reads, reaching the store through its find/save.
    private final SesIdentityService identityService;
    // Sent-email records extracted to SesSentEmailService. The send path records finished emails
    // via it; every read goes to the service directly.
    private final SesSentEmailService sentEmailService;
    // Email templates extracted to SesTemplateService. The facade delegates; the templated-send path
    // reads via it, and ARN-dispatched tagging reads/writes via its find/save.
    private final SesTemplateService templateService;
    // Configuration sets live in SesConfigurationSetService, which the v2 controller and the v1
    // handler call directly; the facade keeps the cross-domain option validation (tracking's
    // verified domain, delivery's dedicated pool), the tenant-guarded delete, the send-path reads,
    // and the ARN-dispatched tagging.
    private final SesConfigurationSetService configSetService;
    // Account suppression attributes + the per-address suppression list (two stores) extracted to
    // SesSuppressionService. The facade delegates; its send filters read via it.
    private final SesSuppressionService suppressionService;
    // Dedicated IP pools and IPs live in SesDedicatedIpService, which the v2 controller calls
    // directly; the facade only reaches it for the delivery-options pool probe and the
    // ARN-dispatched tagging.
    private final SesDedicatedIpService dedicatedIpService;
    // Contact lists and contacts (two stores) live in SesContactService, which the v2 controller
    // and the unsubscribe endpoint call directly; the facade only reaches it from the send-path
    // list-management orchestration and the ARN-dispatched tagging.
    private final SesContactService contactService;
    // Identity (sending authorization) policy storage lives in SesPolicyService, which the v1
    // handler calls directly; the facade keeps the v2 operations, which check the identity exists
    // first, and the delete cascade.
    private final SesPolicyService policyService;
    // Custom verification email templates: storage extracted to SesCvetService, which the v2
    // controller and the v1 handler call directly for get/list/delete. The facade keeps create and
    // update for the identity-dependent validation, plus the send path and the tag dispatch.
    private final SesCvetService cvetService;
    // Tenants (multi-tenancy) live in SesTenantService, which the v2 controller calls directly for
    // the tenant record; the facade keeps the associations, the delete cascade, the send-time tenant
    // gate and the tenant-scoped suppression routing.
    private final SesTenantService tenantService;
    // Multi-region endpoints live in SesMultiRegionEndpointService, which the v2 controllers call directly; the
    // facade only reaches it for the ARN-dispatched tagging.
    private final SesMultiRegionEndpointService multiRegionEndpointService;
    // S/MIME certificate associations live in SesIdentityCertificateService, which the v2 controller
    // calls directly; the facade only reaches it for the identity delete-guard.
    private final SesIdentityCertificateService certificateService;
    private final SesAccountService accountService;
    private final SmtpRelay smtpRelay;
    private final SesEventPublisher eventPublisher;
    private final String defaultAccountId;
    // Base URL used to build functional list-management unsubscribe links (the {{amazonSESUnsubscribeUrl}}
    // placeholder and the List-Unsubscribe header) that resolve to Floci's own unsubscribe endpoint.
    private final String baseUrl;
    // Resolves the caller's account per request so send-event payloads report the sending account, not
    // the fixed default. Null in the package-private test constructor (falls back to defaultAccountId).
    private final RegionResolver regionResolver;
    // The V2 tag endpoints' resource types, keyed by the ARN's type segment.
    private final Map<String, SesTaggable> taggableDomains;

    @Inject
    public SesService(SesIdentityService identityService, SesCvetService cvetService,
                       SesPolicyService policyService, SesContactService contactService,
                       SesSuppressionService suppressionService, SesDedicatedIpService dedicatedIpService,
                       SesTemplateService templateService, SesSentEmailService sentEmailService,
                       SesTenantService tenantService, SesConfigurationSetService configSetService,
                       SesMultiRegionEndpointService multiRegionEndpointService,
                       SesIdentityCertificateService certificateService, SesAccountService accountService,
                       SmtpRelay smtpRelay, SesEventPublisher eventPublisher, EmulatorConfig config,
                       RegionResolver regionResolver) {
        this.identityService = identityService;
        this.sentEmailService = sentEmailService;
        this.templateService = templateService;
        this.configSetService = configSetService;
        this.suppressionService = suppressionService;
        this.dedicatedIpService = dedicatedIpService;
        this.contactService = contactService;
        this.policyService = policyService;
        this.cvetService = cvetService;
        this.tenantService = tenantService;
        this.multiRegionEndpointService = multiRegionEndpointService;
        this.certificateService = certificateService;
        this.accountService = accountService;
        this.smtpRelay = smtpRelay;
        this.eventPublisher = eventPublisher;
        this.defaultAccountId = config.defaultAccountId();
        this.baseUrl = config.effectiveBaseUrl();
        this.regionResolver = regionResolver;
        this.taggableDomains = taggableDomains();
    }

    SesService(SesIdentityService identityService,
               SesSentEmailService sentEmailService,
               SesTemplateService templateService,
               SesConfigurationSetService configSetService,
               SesSuppressionService suppressionService,
               SesDedicatedIpService dedicatedIpService,
               SesContactService contactService,
               SesPolicyService policyService,
               SesCvetService cvetService,
               SesTenantService tenantService,
               SesMultiRegionEndpointService multiRegionEndpointService,
               SesIdentityCertificateService certificateService,
               SesAccountService accountService,
               SmtpRelay smtpRelay) {
        this.identityService = identityService;
        this.sentEmailService = sentEmailService;
        this.templateService = templateService;
        this.configSetService = configSetService;
        this.suppressionService = suppressionService;
        this.dedicatedIpService = dedicatedIpService;
        this.contactService = contactService;
        this.policyService = policyService;
        this.cvetService = cvetService;
        this.tenantService = tenantService;
        this.multiRegionEndpointService = multiRegionEndpointService;
        this.certificateService = certificateService;
        this.accountService = accountService;
        this.smtpRelay = smtpRelay;
        this.eventPublisher = null;
        this.defaultAccountId = "000000000000";
        this.baseUrl = "http://localhost:4566";
        this.regionResolver = null;
        this.taggableDomains = taggableDomains();
    }

    private Map<String, SesTaggable> taggableDomains() {
        return Map.of(
                "configuration-set", configSetService,
                "template", templateService,
                "identity", identityService,
                "contact-list", contactService,
                "custom-verification-email-template", cvetService,
                "dedicated-ip-pool", dedicatedIpService,
                "tenant", tenantService,
                "multi-region-endpoint", multiRegionEndpointService);
    }

    private String callerAccountId() {
        return regionResolver != null ? regionResolver.getAccountId() : defaultAccountId;
    }

    /**
     * v2 CreateEmailIdentity. The identity domain builds and persists the complete record in one
     * write; only the configuration-set existence check is cross-domain, so it is passed in as the
     * in-lock callback (a missing set fails the whole call and nothing is created, matching AWS).
     */
    public Identity createEmailIdentity(String emailIdentity, String configurationSetName,
                                        List<Tag> tags, String region) {
        Runnable configurationSetExistsCheck = configurationSetName == null ? null
                : () -> configSetService.get(configurationSetName, region);
        return identityService.createEmailIdentity(emailIdentity, configurationSetName, tags, region,
                configurationSetExistsCheck);
    }

    public void deleteIdentity(String identityValue, String region) {
        if (identityValue == null || identityValue.isBlank()) {
            return;
        }
        String accountId = callerAccountId();
        tenantService.deleteBackingResource(SesTenantService.RESOURCE_TYPE_IDENTITY, identityValue,
                region, () -> certificateService.deleteIdentityGuarded(identityValue, accountId, region,
                        () -> doDeleteIdentity(identityValue, region)));
    }

    private void doDeleteIdentity(String identityValue, String region) {
        identityService.delete(identityValue, region);

        // Policies are sub-resources of the identity; drop them too so they can't resurrect into a
        // same-named identity recreated later (and so the per-identity count stays correct).
        policyService.deletePoliciesForIdentity(identityValue, region);

        LOG.infov("Deleted identity: {0}", identityValue);
    }

    /**
     * The SES send operations: v1 {@code SendEmail}, {@code SendRawEmail} and
     * {@code SendTemplatedEmail}, and v2 {@code SendEmail}. The Source, the return path and, on a raw
     * send, every From mailbox the send reads, the Sender and the Return-Path header must be verified
     * identities, the address itself, its domain or a parent domain, as on AWS. An address that a
     * sending-authorization ARN puts under another account's identity is not checked.
     */
    public String sendEmail(SendEmailRequest request) {
        return sendEmail(request, true);
    }

    /**
     * A message another service sends to its users, such as a Cognito verification code or
     * invitation. Its sender is not checked against the account's identities: Cognito's default
     * sender, {@code no-reply@verificationemail.com}, belongs to an SES account Cognito owns, and a
     * pool's {@code EmailConfiguration} sender is used only once Cognito has found it verified.
     */
    public String sendServiceEmail(SendEmailRequest request) {
        return sendEmail(request, false);
    }

    private String sendEmail(SendEmailRequest request, boolean requireVerifiedSender) {
        if (request.content() instanceof EmailContent.Raw raw) {
            return sendRawEmail(request, raw, requireVerifiedSender);
        }
        if (request.content() instanceof EmailContent.InlineTemplate inline) {
            requireInlineTemplateContent(inline.subject(), inline.textPart(), inline.htmlPart());
        }
        Tenant tenant = requireSendingTenant(request.tenantName(), request.region(), request,
                request::configurationSetName);
        // After a missing sender, AWS reports a malformed address ahead of the destination and
        // configuration-set checks, then an over-long address, then an unverified sender, and only
        // then a missing stored template (probe-confirmed), so the content is resolved last.
        requireSource(request);
        SesAddressSyntax.requireEnvelope(request);
        String effectiveConfigSet = validateEnvelope(request);
        SesAddressLength.requireEnvelope(request);
        if (request.content() instanceof EmailContent.Template template) {
            SesTemplateService.requireSendTemplateName(template.templateName());
        }
        if (requireVerifiedSender) {
            requireIdentityArns(List.of(
                    new AuthorizationArn("From", request.sourceArn(), request.source()),
                    new AuthorizationArn("Return Path", request.returnPathArn(), request.returnPath())),
                    request.region());
            requireVerifiedSenders(List.of(
                    new SendingAddress(request.source(), request.sourceArn()),
                    new SendingAddress(request.returnPath(), request.returnPathArn())), request.region());
        }
        EmailContent.Simple content = switch (request.content()) {
            case EmailContent.Simple simple -> simple;
            case EmailContent.Template template ->
                    SesTemplateService.render(templateService.inline(template, request.region()));
            case EmailContent.InlineTemplate inline -> SesTemplateService.render(inline);
            case EmailContent.Raw raw -> throw new IllegalStateException("Raw content is sent above");
        };
        String templateName = request.content() instanceof EmailContent.Template template
                ? template.templateName()
                : null;
        requireTenantAssociations(tenant, request.source(), effectiveConfigSet, templateName, request.region());
        return sendSimpleEmail(request.toBuilder().content(content).build(), content, effectiveConfigSet);
    }

    /**
     * An address a send uses as a sender, and the sending-authorization ARN of the identity that
     * covers it, when the request names one.
     */
    private record SendingAddress(String address, String identityArn) {
    }

    /**
     * The sending-authorization ARNs that authorize the addresses a send sends from: its source ARN and its From ARN,
     * each a parameter winning over its {@code X-SES-SOURCE-ARN} or {@code X-SES-FROM-ARN} header, and the From ARN
     * the source ARN's where it states none ("If you only specify the SourceArn, Amazon SES sets the "From" address
     * and the "Return Path" addresses to the identity that you specified in SourceArn"). v2's
     * FromEmailAddressIdentityArn stands for both, overriding the two headers. The send path and IAM's read of the
     * configuration set a send uses by default ({@link #defaultConfigurationSetArn}) both read them here.
     */
    private record SenderArns(String source, String from) {
        private static final SenderArns NONE = new SenderArns(null, null);

        static SenderArns of(String sourceArn, String fromArn, SesRawMessage.Headers headers) {
            String source = firstNonBlank(sourceArn, headers.sourceArn());
            return new SenderArns(source, firstNonBlank(fromArn, headers.fromArn(), source));
        }

        /**
         * Whether either names another account's identity than {@code accountId}, so the send is a delegate sender's
         * ({@link #isDelegatedIdentity}).
         */
        boolean delegated(String accountId) {
            return isDelegatedIdentity(source, accountId) || isDelegatedIdentity(from, accountId);
        }
    }

    /**
     * A sending-authorization ARN a send states, the member SES names it by in a refusal
     * ({@code From}, {@code Source} or {@code Return Path}), and the address it authorizes, null
     * when the send states none.
     */
    private record AuthorizationArn(String member, String arn, String address) {
    }

    /**
     * Each sending-authorization ARN a send states names an SES identity, of the request's Region
     * and partition and of any account (the identity owner's), that covers the address it
     * authorizes: "the ARN of the identity that is associated with the sending authorization
     * policy that permits you to use the email address specified in the ... parameter". AWS
     * refuses one naming no identity as "The From ARN <not-an-identity-arn> is not a valid SES
     * identity." and one whose identity does not cover its address as "The address
     * 'a@example.com' does not align with the given ARN '...'." (wire captures of v1 SendEmail and
     * SendRawEmail and v2 SendEmail), so the identity a send is authorized and checked on always
     * covers the address it sends from. An ARN of an address the send does not state has no
     * address to align with. The ARN is read as written ({@link #arnIdentityName}).
     */
    private void requireIdentityArns(List<AuthorizationArn> arns, String region) {
        for (AuthorizationArn stated : arns) {
            if (stated.arn() == null || stated.arn().isBlank()) {
                continue;
            }
            String arn = stated.arn();
            String identity = AwsArnUtils.parseIfArnIn(arn, "ses", region)
                    .map(AwsArnUtils.Arn::resource)
                    .flatMap(SesService::arnIdentityName)
                    .orElseThrow(() -> new AwsException("InvalidParameterValue",
                            "The " + stated.member() + " ARN <" + arn + "> is not a valid SES identity.", 400));
            if (stated.address() == null || stated.address().isBlank()) {
                continue;
            }
            String address = extractEmailAddress(stated.address());
            if (!SesIdentityService.covers(identity, address)) {
                throw new AwsException("InvalidParameterValue", "The address '" + address
                        + "' does not align with the given ARN '" + arn + "'.", 400);
            }
        }
    }

    /**
     * The sending-authorization ARNs a raw send states, each with the address it authorizes, in
     * the order AWS weighs them. v1 pairs each X-SES-*-ARN header with a member of its own, the
     * member winning; v2's FromEmailAddressIdentityArn "overrides the X-SES-SOURCE-ARN and
     * X-SES-FROM-ARN headers" as the one ARN of its From address. The From ARN authorizes the
     * message's From mailbox, or the Source where it has none, and the return path ARN its
     * Return-Path line on v1 and its FeedbackForwardingEmailAddress on v2.
     */
    private static List<AuthorizationArn> rawAuthorizationArns(SendEmailRequest request, EmailContent.Raw raw,
                                                               SesRawMessage.Headers headers, String source) {
        String from = headers.fromAddresses().isEmpty() ? source : headers.fromAddresses().getFirst();
        if (raw.oneArnOverridesHeaders()) {
            AuthorizationArn feedback = new AuthorizationArn("Return Path", request.returnPathArn(),
                    request.returnPath());
            if (request.sourceArn() != null && !request.sourceArn().isBlank()) {
                return List.of(new AuthorizationArn("From", request.sourceArn(), source), feedback);
            }
            return List.of(new AuthorizationArn("Source", headers.sourceArn(), source),
                    new AuthorizationArn("From", headers.fromArn(), from), feedback);
        }
        return List.of(
                new AuthorizationArn("Source", firstNonBlank(request.sourceArn(), headers.sourceArn()), source),
                new AuthorizationArn("From", firstNonBlank(request.fromArn(), headers.fromArn()), from),
                new AuthorizationArn("Return Path", firstNonBlank(request.returnPathArn(), headers.returnPathArn()),
                        headers.returnPath()));
    }

    // "The message must be sent from a verified email address or domain" (API_SendEmail), and the
    // error "could apply to the "From", "Source", "Sender", or "Return-Path" address" (developer
    // guide, Email sending errors). It runs after the request's own validation: a missing
    // configuration set is reported ahead of an unverified sender, and an unverified sender or
    // return path ahead of a missing stored template and a tenant association 403 (probe-confirmed
    // on v2). Where AWS places it among the other validation errors has not been probed.
    private void requireVerifiedSenders(List<SendingAddress> senders, String region) {
        String accountId = callerAccountId();
        // A blank address is not used, and neither is the null reverse-path "<>".
        List<String> unverified = senders.stream()
                .filter(sender -> sender.address() != null)
                .map(sender -> unverifiedIdentity(sender, region, accountId))
                .flatMap(Optional::stream)
                .distinct()
                .toList();
        if (!unverified.isEmpty()) {
            throw new AwsException("MessageRejected",
                    "Email address is not verified. The following identities failed the check in region "
                            + region.toUpperCase(Locale.ROOT) + ": " + String.join(", ", unverified), 400);
        }
    }

    /**
     * The identity {@code sender} fails the sender check as, by the name the refusal gives it; empty where it passes or
     * names no address. A sender a sending-authorization ARN covers ({@link #nominatedIdentity}) is checked as the
     * identity the ARN names, in that identity's own account, and named by the ARN: the delegate sender "must send the
     * emails from the AWS Region in which the identity owner's identity is verified" and "don't need to verify any
     * email addresses or domains" of its own (developer guide, sending authorization), and AWS names the ARN in the
     * refusal ("The following identities failed the check in region US-WEST-2:
     * arn:aws:ses:...:identity/example.com", wire captures of v1 SendEmail and v2 SendEmail naming an identity of the
     * caller's own account). Any other sender is checked as its address in the caller's account
     * ({@link SesIdentityService#isVerifiedSender}) and named by it. The policy is judged by IAM enforcement, before
     * the send gets here (SesResourcePolicyProvider).
     */
    private Optional<String> unverifiedIdentity(SendingAddress sender, String region, String accountId) {
        String address = extractEmailAddress(sender.address());
        if (address.isEmpty()) {
            return Optional.empty();
        }
        Optional<String> nominated = nominatedIdentity(sender.identityArn(), address, region);
        if (nominated.isEmpty()) {
            return identityService.isVerifiedSender(address, region) ? Optional.empty() : Optional.of(address);
        }
        // An ARN with no account names one of the caller's own identities (AwsArnUtils#isForeignAccount).
        AwsArnUtils.Arn arn = AwsArnUtils.parse(sender.identityArn());
        String identity = nominated.get();
        Supplier<Boolean> verifiedCheck = () -> identityService.isIdentityVerified(identity, region);
        boolean verified = AwsArnUtils.isForeignAccount(arn, accountId)
                ? RequestScopes.callAs(arn.accountId(), region, verifiedCheck)
                : verifiedCheck.get();
        return verified ? Optional.empty() : Optional.of(sender.identityArn());
    }

    /**
     * Whether a sending-authorization ARN names an SES identity of another account than {@code accountId}, so its send
     * is a delegate sender's, "sending email from a verified identity he doesn't own" (developer guide, sending
     * authorization), to which SES applies no default configuration set: "A default configuration set isn't applied to
     * email sent by a delegate sender, even if the delegate sender uses a verified identity that has a default
     * configuration set" (developer guide, configuration sets). An ARN with no account names one of the caller's own
     * (AwsArnUtils#isForeignAccount).
     */
    private static boolean isDelegatedIdentity(String identityArn, String accountId) {
        return AwsArnUtils.resourceIfArnFor(identityArn, "ses")
                .filter(resource -> resource.startsWith("identity/"))
                .isPresent()
                && AwsArnUtils.isForeignAccount(AwsArnUtils.parse(identityArn), accountId);
    }

    // The name of the identity an ARN names, where it is an SES identity of the request's Region covering the address,
    // as an identity only permits sending from the addresses it covers ("the ARN of the identity that is associated
    // with the sending authorization policy that permits you to use the email address"): an ARN a raw send's From or
    // Return-Path address inherits from its source ARN, or one of several From mailboxes shares, leaves an address of
    // another domain to be checked in the caller's account.
    private static Optional<String> nominatedIdentity(String identityArn, String address, String region) {
        return identityArn == null ? Optional.empty() : AwsArnUtils.parseIfArnIn(identityArn, "ses", region)
                .map(AwsArnUtils.Arn::resource)
                .flatMap(SesService::arnIdentityName)
                .filter(identity -> SesIdentityService.covers(identity, address));
    }

    /**
     * The name of the identity an SES ARN's resource names, as written: the IAM filter weighs a send stating the ARN on
     * the ARN as written, so the identity the send is checked and made under is that one. A comment is part of the
     * name, as AWS's emulator of SES reads one, so {@code identity/a@example.com(note)} names no identity covering
     * {@code a@example.com}; so are a display name and padding, which the emulator reads past to the address. Empty
     * for a resource that is no identity, or an identity with no name.
     */
    private static Optional<String> arnIdentityName(String resource) {
        return Optional.of(resource)
                .filter(named -> named.startsWith("identity/"))
                .map(named -> named.substring("identity/".length()))
                .filter(name -> !name.isEmpty());
    }

    // A raw send's senders. The From header counts wherever the send reads it: always on v1, and on
    // v2 only in place of a missing FromEmailAddress (a v2 send with one accepts any From header,
    // probe-confirmed). An ARN passed as a parameter wins over its X-SES-*-ARN header, and the
    // source ARN also covers the From and return-path addresses that have no ARN of their own ("If
    // you only specify the SourceArn, Amazon SES sets the "From" address and the "Return Path"
    // addresses to the identity that you specified in SourceArn"). AWS names no ARN for the Sender.
    // X-SES-RETURN-PATH-ARN is v1's alone (EmailContent.Raw#readsReturnPathArnHeader).
    // Whether AWS still checks a Return-Path header that the request's return path overrides has
    // not been probed; every address present is checked.
    private static List<SendingAddress> rawSendingAddresses(SendEmailRequest request, EmailContent.Raw raw,
                                                            SesRawMessage.Headers headers) {
        SenderArns arns = SenderArns.of(request.sourceArn(), request.fromArn(), headers);
        String returnPathArn = firstNonBlank(request.returnPathArn(),
                raw.readsReturnPathArnHeader() ? headers.returnPathArn() : null, arns.source());
        List<SendingAddress> senders = new ArrayList<>();
        senders.add(new SendingAddress(request.source(), arns.source()));
        if (raw.checksFromHeader(request.hasSource())) {
            for (String from : headers.fromAddresses()) {
                senders.add(new SendingAddress(from, arns.from()));
            }
        }
        senders.add(new SendingAddress(headers.sender(), null));
        senders.add(new SendingAddress(request.returnPath(), returnPathArn));
        senders.add(new SendingAddress(headers.returnPath(), returnPathArn));
        return senders;
    }

    private static void requireSource(SendEmailRequest request) {
        if (request.source() == null || request.source().isBlank()) {
            throw new AwsException("InvalidParameterValue", "Source email is required.", 400);
        }
    }

    private String validateEnvelope(SendEmailRequest request) {
        String source = request.source();
        requireRecipients(request);
        String effectiveConfigSet = resolveDefaultConfigurationSet(request.configurationSetName(), source,
                SenderArns.of(request.sourceArn(), request.fromArn(), SesRawMessage.Headers.empty()),
                request.region());
        configSetService.validateForSending(effectiveConfigSet, request.region());
        return effectiveConfigSet;
    }

    private static void requireRecipients(SendEmailRequest request) {
        if (!request.hasRecipients()) {
            throw new AwsException("InvalidParameterValue", "At least one destination address is required.", 400);
        }
    }

    private String sendSimpleEmail(SendEmailRequest request, EmailContent.Simple content, String effectiveConfigSet) {
        String source = request.source();
        String region = request.region();

        List<String> envelope = request.recipients();
        ListManagementOptions listManagement = effectiveListManagement(request, effectiveConfigSet);

        // A single-recipient list-managed send gets a functional unsubscribe link: the
        // {{amazonSESUnsubscribeUrl}} body placeholder is replaced and the List-Unsubscribe headers
        // are added, matching AWS (which only injects these for a single recipient). The link
        // resolves to Floci's own /_aws/ses/unsubscribe endpoint.
        if (hasListManagement(listManagement) && envelope.size() == 1
                && contactService.managesSubscriptions(listManagement, region)) {
            String url = buildUnsubscribeUrl(region, listManagement, extractEmailAddress(envelope.get(0)));
            content = new EmailContent.Simple(content.subject(),
                    replaceUnsubscribePlaceholder(content.bodyText(), url),
                    replaceUnsubscribePlaceholder(content.bodyHtml(), url),
                    withUnsubscribeHeaders(content.headers(), url),
                    content.attachments());
            request = request.toBuilder().content(content).build();
        }

        // Drop unsafe user-supplied headers (blank name or CR/LF in name/value) once here, so the
        // stored SentEmail, the SMTP relay, and the published events all reflect the same sanitized
        // set and no injection payload is retained on any surface.
        if (content.hasHeaders()) {
            content = content.withSafeHeaders();
            request = request.toBuilder().content(content).build();
        }

        String messageId = UUID.randomUUID().toString();
        String effectiveReturnPath = firstNonBlank(request.returnPath(), source);
        // SES accepts the message and then rejects it as a whole when the content scan trips, so
        // the send still succeeds and a REJECT event is published in place of any delivery.
        boolean rejected = SesContentScan.containsTestVirus(content.subject(), content.bodyText(),
                content.bodyHtml())
                || SesContentScan.containsTestVirus(headerText(content.headers()));
        // Attachments make the message multipart, so it is assembled once as the MIME the relay
        // delivers (Bcc stays off it, as on the wire) and scanned the way a raw send is.
        byte[] mime = null;
        if (content.hasAttachments()) {
            mime = SmtpRelay.encodeMime(simpleRelayMessage(request, content, effectiveReturnPath, messageId,
                    request.toAddresses(), request.ccAddresses(), null));
            Message parsedMime = SesMimeParser.parse(mime);
            if (parsedMime == null) {
                // Floci assembles this message itself, so it fails to parse only past the MimeMessages
                // limits (more parts than attachments SES mail carries, or too many header bytes); it is
                // refused rather than sent without its attachments screened.
                throw new AwsException("InvalidParameterValue", "Message could not be parsed.", 400);
            }
            rejectBlockedAttachments(parsedMime);
            SesContentScan.Result scan = SesContentScan.scan(mime, parsedMime);
            if (scan == SesContentScan.Result.UNREADABLE) {
                LOG.warnv("SES content scan could not parse the assembled message, only its bytes were checked: "
                        + "messageId={0}", messageId);
            }
            rejected = rejected || scan == SesContentScan.Result.REJECTED;
        }
        Map<String, String> suppressedReasons = resolveSuppressedReasons(envelope, listManagement,
                effectiveConfigSet, region);
        SentEmail email = new SentEmail(messageId, region, source, request.toAddresses(),
                request.ccAddresses(), request.bccAddresses(), request.replyToAddresses(), content.subject(),
                content.bodyText(), content.bodyHtml());
        email.setReturnPath(effectiveReturnPath);
        email.setConfigurationSetName(firstNonBlank(effectiveConfigSet));
        email.setTenantName(firstNonBlank(request.tenantName()));
        if (content.hasHeaders()) {
            email.setHeaders(content.headers());
        }
        if (mime != null) {
            email.setAttachments(sentAttachments(content.attachments()));
            email.setMimeData(Base64.getEncoder().encodeToString(mime));
        }
        email.setEmailTags(request.emailTags());
        email.setInsights(SesMessageInsights.build(envelope,
                SesRecipientEvents.classify(envelope, suppressedReasons, rejected), email.getSentAt()));
        if (rejected) {
            email.discardContent(SesRecipientEvents.CONTENT_REJECT_REASON);
        }
        sentEmailService.record(region, messageId, email);

        List<String> relayedTo = filterUnsuppressed(request.toAddresses(), suppressedReasons);
        List<String> relayedCc = filterUnsuppressed(request.ccAddresses(), suppressedReasons);
        List<String> relayedBcc = filterUnsuppressed(request.bccAddresses(), suppressedReasons);
        if (!rejected && sizeOf(relayedTo) + sizeOf(relayedCc) + sizeOf(relayedBcc) > 0) {
            smtpRelay.relay(simpleRelayMessage(request, content, effectiveReturnPath, messageId,
                    relayedTo, relayedCc, relayedBcc));
        } else {
            LOG.infov("SES email accepted but not relayed ({0}): messageId={1}",
                    rejected ? "content rejected" : "all recipients suppressed", messageId);
        }

        if (!rejected) {
            LOG.infov("SES email sent: from={0}, to={1}, subject={2}, messageId={3}",
                    source, request.toAddresses(), content.subject(), messageId);
        }
        publishSendEvents(effectiveConfigSet, messageId, source, content.subject(),
                request.toAddresses(), request.ccAddresses(), request.bccAddresses(), envelope,
                suppressedReasons, rejected, request.emailTags(), content.headers(), region);
        return messageId;
    }

    private static SmtpRelay.RelayMessage simpleRelayMessage(SendEmailRequest request, EmailContent.Simple content,
                                                             String returnPath, String messageId,
                                                             List<String> to, List<String> cc,
                                                             List<String> bcc) {
        return SmtpRelay.RelayMessage.builder(request.source())
                .returnPath(returnPath)
                .to(to)
                .cc(cc)
                .bcc(bcc)
                .replyTo(request.replyToAddresses())
                .subject(content.subject())
                .bodyText(content.bodyText())
                .bodyHtml(content.bodyHtml())
                .headers(content.headers())
                .messageId(messageId)
                .attachments(content.hasAttachments() ? content.attachments() : null)
                .build();
    }

    private static List<SentAttachment> sentAttachments(List<MessageAttachment> attachments) {
        List<SentAttachment> out = new ArrayList<>();
        for (MessageAttachment attachment : attachments) {
            String contentId = attachment.contentId() == null || attachment.contentId().isBlank()
                    ? null
                    : SmtpRelay.formatContentId(attachment.contentId());
            out.add(new SentAttachment(attachment.fileName(), SmtpRelay.attachmentContentType(attachment),
                    attachment.effectiveDisposition().name(), contentId, attachment.contentDescription(),
                    attachment.size()));
        }
        return List.copyOf(out);
    }

    private String sendRawEmail(SendEmailRequest request, EmailContent.Raw raw, boolean requireVerifiedSender) {
        String source = request.source();
        String region = request.region();
        // The configuration set checked before a DISABLED refusal may be named by the
        // X-SES-CONFIGURATION-SET header alone, so the message is read for it only on that path.
        Tenant tenant = requireSendingTenant(request.tenantName(), region, null,
                () -> firstNonBlank(request.configurationSetName(),
                        SesRawMessage.parseRawHeaders(raw.data()).configurationSet()));
        if (raw.data() == null || raw.data().isBlank()) {
            throw new AwsException("InvalidParameterValue", "RawMessage.Data is required.", 400);
        }
        // The MIME headers are always parsed: X-SES-CONFIGURATION-SET can name the configuration
        // set that decides whether events are published at all, so the configuration set cannot be
        // resolved before the message has been read.
        SesRawMessage.Parsed parsed = SesRawMessage.parseRawMessage(raw.data());
        SesRawMessage.Headers headers = parsed.headers();
        SesAddressSyntax.requireRaw(request, raw, parsed.message());
        // AWS accepts the configuration set either as a request field or as the
        // X-SES-CONFIGURATION-SET header on the message itself; the request field wins, any but an
        // empty one, as resolveDefaultConfigurationSet reads it.
        String requestedConfigSet = request.configurationSetName() == null || request.configurationSetName().isEmpty()
                ? headers.configurationSet() : request.configurationSetName();
        SenderArns arns = SenderArns.of(request.sourceArn(), request.fromArn(), headers);
        String effectiveConfigSet = resolveDefaultConfigurationSet(requestedConfigSet, source, arns, region);
        configSetService.validateForSending(effectiveConfigSet, region);
        // Message tags work differently: AWS uses only the request field's tags when both are
        // present and does not join the two sets, so the header tags apply only when no tag was
        // passed as a parameter.
        List<MessageTag> effectiveTags = (request.emailTags() == null || request.emailTags().isEmpty())
                ? headers.messageTags()
                : request.emailTags();
        String effectiveSource = !request.hasSource() && !headers.from().isBlank()
                ? headers.from()
                : source;
        if (effectiveSource == null || effectiveSource.isBlank()) {
            // Shared by the v1 Query and v2 REST surfaces. Throw the v1-native code; the v2
            // controller's remapV1Exception translates InvalidParameterValue -> BadRequestException.
            // Verified against real AWS: v1 returns InvalidParameterValue and v2 BadRequestException,
            // both with this message.
            throw new AwsException("InvalidParameterValue", "Missing required header 'From'.", 400);
        }
        // FromEmailAddress was omitted, so the configuration set couldn't be resolved from the
        // sender until the MIME "From" was parsed. Re-resolve from the effective sender now so an
        // email identity's default configuration set still applies to a Raw send without an
        // explicit FromEmailAddress.
        if (!request.hasSource() && (requestedConfigSet == null || requestedConfigSet.isEmpty())) {
            effectiveConfigSet = resolveDefaultConfigurationSet(requestedConfigSet, effectiveSource, arns, region);
            configSetService.validateForSending(effectiveConfigSet, region);
        }
        List<String> effectiveDestinations = request.hasRecipients()
                ? request.recipients()
                : SendEmailRequest.recipients(headers.to(), headers.cc(), headers.bcc());
        if (effectiveDestinations.isEmpty()) {
            throw new AwsException("InvalidParameterValue", "Missing required header 'To'.", 400);
        }
        SesAddressSyntax.requireFromHeaderAt(request, raw, parsed.message());
        SesAddressLength.requireRaw(request, raw, parsed.message());
        if (requireVerifiedSender) {
            requireIdentityArns(rawAuthorizationArns(request, raw, headers, effectiveSource), region);
            requireVerifiedSenders(rawSendingAddresses(request, raw, headers), region);
            // v2 refuses a paused account only here, after the sender check; v1 SendRawEmail has
            // already refused it ahead of every check (probe-confirmed).
            accountService.requireAccountSendingEnabled(region);
        }
        requireTenantAssociations(tenant, effectiveSource, effectiveConfigSet, null, region);

        String messageId = UUID.randomUUID().toString();
        // The scan walks the decoded MIME, so a base64 attachment does not hide the content, and a
        // message the parser cannot read is refused outright rather than stored and relayed unseen.
        SesContentScan.Result scan = SesContentScan.scan(parsed.bytes(), parsed.message());
        if (scan == SesContentScan.Result.UNREADABLE) {
            throw new AwsException("InvalidParameterValue", "Raw message could not be parsed.", 400);
        }
        rejectBlockedAttachments(parsed.message());
        Map<String, String> suppressedReasons = resolveSuppressedReasons(effectiveDestinations,
                effectiveListManagement(request, effectiveConfigSet), effectiveConfigSet, region);
        boolean rejected = scan == SesContentScan.Result.REJECTED;
        // AWS routes bounces to the Return-Path carried by the message, falling back to the
        // request's return path and then the sender. A rejected message keeps nothing read off its
        // own headers, and that header's value reaches here unparsed, so it is dropped; an envelope
        // read off the headers is a list of parsed addresses and carries no message text.
        String effectiveReturnPath = rejected
                ? firstNonBlank(request.returnPath(), effectiveSource)
                : firstNonBlank(headers.returnPath(), request.returnPath(), effectiveSource);
        SentEmail email = new SentEmail(messageId, region, effectiveSource, effectiveDestinations, raw.data());
        email.setReturnPath(effectiveReturnPath);
        email.setConfigurationSetName(firstNonBlank(effectiveConfigSet));
        email.setTenantName(firstNonBlank(request.tenantName()));
        // The MIME subject is already parsed for the published events; store it too so
        // GetMessageInsights reports it for a raw send as it does for a simple one. The parser
        // yields "" for a missing header, and an absent subject must stay absent.
        email.setSubject(firstNonBlank(headers.subject()));
        // A rejected message publishes only the tags that came with the request, so the stored
        // record keeps the same set: tags read off its headers must not resurface through insights.
        email.setEmailTags(rejected ? requestTags(request.emailTags()) : effectiveTags);
        email.setInsights(SesMessageInsights.build(effectiveDestinations,
                SesRecipientEvents.classify(effectiveDestinations, suppressedReasons, rejected),
                email.getSentAt()));
        if (rejected) {
            email.discardContent(SesRecipientEvents.CONTENT_REJECT_REASON);
        }
        sentEmailService.record(region, messageId, email);

        List<String> relayedDestinations = filterUnsuppressed(effectiveDestinations, suppressedReasons);
        if (!rejected && !relayedDestinations.isEmpty()) {
            smtpRelay.relayRaw(new SmtpRelay.RawRelayMessage(effectiveSource, effectiveReturnPath,
                    relayedDestinations, parsed.message(), messageId));
        } else {
            LOG.infov("SES raw email accepted but not relayed ({0}): messageId={1}",
                    rejected ? "content rejected" : "all recipients suppressed", messageId);
        }

        if (!rejected) {
            LOG.infov("SES raw email sent: from={0}, messageId={1}", effectiveSource, messageId);
        }
        // The recipient lists are read off the message, so a rejected one publishes none of them
        // either; mail.destination still carries the envelope.
        List<String> publishedTo = rejected ? List.of() : headers.to();
        List<String> publishedCc = rejected ? List.of() : headers.cc();
        List<String> publishedBcc = rejected ? List.of() : headers.bcc();
        publishSendEvents(effectiveConfigSet, messageId, effectiveSource,
                headers.subject(), publishedTo, publishedCc, publishedBcc,
                effectiveDestinations,
                suppressedReasons, rejected, rejected ? requestTags(request.emailTags()) : effectiveTags,
                List.of(), region);
        return messageId;
    }

    private void publishSendEvents(String configurationSetName, String messageId, String source,
                                   String subject, List<String> toAddresses,
                                   List<String> ccAddresses, List<String> bccAddresses,
                                   List<String> envelopeDestinations,
                                   Map<String, String> suppressedReasons, boolean contentRejected,
                                   List<MessageTag> emailTags,
                                   List<MessageHeader> additionalHeaders, String region) {
        if (eventPublisher == null || messageId == null) {
            return;
        }
        ConfigurationSet cs = null;
        if (configurationSetName != null && !configurationSetName.isBlank()) {
            cs = configSetService.find(configurationSetName, region).orElse(null);
            if (cs == null) {
                LOG.warnv("SES send references unknown ConfigurationSet <{0}>; configuration-set "
                        + "events not published (identity notifications, if any, still apply).",
                        configurationSetName);
            }
        }
        boolean configSetActive = cs != null && !cs.getEventDestinations().isEmpty();
        Map<String, IdentityNotificationTarget> identityTargets =
                resolveIdentityNotificationTargets(source, region);
        if (!configSetActive && identityTargets.isEmpty()) {
            return;
        }

        List<String> envelope = envelopeDestinations != null
                ? envelopeDestinations : Collections.emptyList();
        Instant timestamp = Instant.now();
        // Report the caller's account (resolved per request) in the event payload and source ARN,
        // falling back to the default account outside a request context (e.g. unit tests).
        String sendingAccountId = callerAccountId();
        String sourceArn = (source == null || source.isBlank())
                ? null
                : AwsArnUtils.Arn.of("ses", region, sendingAccountId,
                        "identity/" + extractEmailAddress(source)).toString();

        // One event per (type, cause): a message that bounces both at the simulator and on the
        // suppression list publishes two BOUNCE events, each naming only its own recipients.
        // A rejected message publishes none of the scanned content: its Send and Reject events
        // carry the envelope but no subject and no headers, where SES would include them, so the
        // string reaches no event destination either.
        String publishedSubject = contentRejected ? null : subject;
        List<MessageHeader> publishedHeaders = contentRejected ? List.of() : additionalHeaders;
        for (SesRecipientEvent event : SesRecipientEvents.classify(envelope, suppressedReasons,
                contentRejected)) {
            if (configSetActive) {
                eventPublisher.publish(cs, event, messageId, source, sourceArn, sendingAccountId,
                        publishedSubject, toAddresses, ccAddresses, bccAddresses, envelope,
                        emailTags, publishedHeaders, timestamp, region);
            }
            IdentityNotificationTarget target = identityTargets.get(event.eventType());
            if (target != null) {
                String identityArn = AwsArnUtils.Arn.of("ses", region, sendingAccountId,
                        "identity/" + target.identity()).toString();
                boolean allowed = eventPublisher.publishIdentityNotification(target.topicArn(), identityArn,
                        target.includeHeaders(), event, messageId, source, sourceArn, sendingAccountId,
                        publishedSubject, toAddresses, ccAddresses, bccAddresses, envelope,
                        publishedHeaders, timestamp, region);
                if (!allowed) {
                    identityService.dropRefusedNotificationTopic(target.identity(), target.topicArn(), region);
                }
            }
        }
    }

    /**
     * Resolves the SNS feedback notification target configured via {@code SetIdentityNotificationTopic}
     * for the sending identity. The email-address identity's topic takes precedence over its parent
     * domain identity's topic, per notification type; the headers-in-notifications flag is read from
     * whichever identity supplied the topic. Returns a map keyed by the {@code SEND}-style event name
     * ({@code BOUNCE}/{@code COMPLAINT}/{@code DELIVERY}) so it can be looked up directly against
     * the event types {@link SesRecipientEvents#classify} produces.
     */
    private Map<String, IdentityNotificationTarget> resolveIdentityNotificationTargets(String source,
                                                                                       String region) {
        Map<String, IdentityNotificationTarget> targets = new LinkedHashMap<>();
        if (source == null || source.isBlank()) {
            return targets;
        }
        String email = extractEmailAddress(source);
        if (email.isBlank()) {
            return targets;
        }
        Identity emailIdentity = identityService.find(email, region).orElse(null);
        Identity domainIdentity = null;
        int at = email.indexOf('@');
        if (at >= 0 && at < email.length() - 1) {
            domainIdentity = identityService.find(email.substring(at + 1), region).orElse(null);
        }
        for (String type : SesIdentityService.NOTIFICATION_TYPES) {
            String topic = notificationTopicFor(emailIdentity, type);
            Identity owner = emailIdentity;
            if (topic == null) {
                topic = notificationTopicFor(domainIdentity, type);
                owner = domainIdentity;
            }
            if (topic == null) {
                continue;
            }
            boolean includeHeaders = Boolean.TRUE.equals(
                    owner.getHeadersInNotificationsEnabled().get(type));
            targets.put(type.toUpperCase(Locale.ROOT),
                    new IdentityNotificationTarget(owner.getIdentity(), topic, includeHeaders));
        }
        return targets;
    }

    public void setIdentityNotificationTopic(String identityValue, String notificationType,
                                             String snsTopic, String region) {
        String accountId = callerAccountId();
        identityService.setIdentityNotificationTopic(identityValue, notificationType, snsTopic, region,
                topicArn -> eventPublisher == null || eventPublisher.mayNotifyIdentityTopic(topicArn,
                        AwsArnUtils.Arn.of("ses", region, accountId, "identity/" + identityValue).toString(),
                        accountId, region));
    }

    private static String notificationTopicFor(Identity identity, String type) {
        if (identity == null) {
            return null;
        }
        String topic = identity.getNotificationAttributes().get(type + "Topic");
        return topic != null && !topic.isBlank() ? topic : null;
    }

    /** A notification topic and the identity that names it, the sender's own or its domain's. */
    private record IdentityNotificationTarget(String identity, String topicArn, boolean includeHeaders) {}

    // Package-private: the metric aggregation normalizes a stored Source the same way the
    // send path does, so "Name <addr>" still matches an EMAIL_IDENTITY dimension. Read as the
    // send's syntax check and its ses:FromAddress read it, so neither a display name quoting
    // brackets nor a comment holding some names another mailbox. An empty angle-addr, the null
    // reverse-path "<>" a bounce is sent with, names no address.
    static String extractEmailAddress(String source) {
        return MimeMessages.addrSpec(source);
    }

    public void setEmailIdentityConfigurationSet(String identityValue, String configurationSetName,
                                                 String region) {
        Identity identity = identityService.find(identityValue, region)
                .orElseThrow(() -> new AwsException("NotFoundException",
                        "Identity <" + identityValue + "> does not exist.", 404));
        boolean clearing = configurationSetName == null || configurationSetName.isEmpty();
        if (!clearing) {
            configSetService.get(configurationSetName, region);
        }
        identity.setConfigurationSetName(clearing ? null : configurationSetName);
        identityService.save(identity, region);
        LOG.infov("Updated default ConfigurationSet for {0}: {1}",
                identityValue, clearing ? "<cleared>" : configurationSetName);
    }

    /**
     * Resolves the configuration set a send should use: a configuration set explicitly supplied by
     * the caller takes precedence, one of whitespace alone included; an empty value is treated as
     * absent, as the request-resources table reads a send naming none, which IAM checks on the
     * default; otherwise the default configuration set associated with the sending identity (set via
     * {@code PutEmailIdentityConfigurationSetAttributes}) is used, with the email-address identity
     * taking precedence over its parent domain ({@link #sendingIdentityDefault}). If that default
     * association is stale (its configuration set was deleted), the send fails with a bad-request
     * error, matching AWS. A delegate sender's send, one whose source or From ARN names another
     * account's identity ({@link SenderArns#delegated}), uses no default.
     */
    private String resolveDefaultConfigurationSet(String configurationSetName, String source, SenderArns arns,
                                                  String region) {
        if (configurationSetName != null && !configurationSetName.isEmpty() || arns.delegated(callerAccountId())) {
            return configurationSetName;
        }
        return sendingIdentityDefault(source, identity -> identityService.find(identity, region)
                        .flatMap(SesIdentityService::defaultConfigurationSetName))
                .map(name -> requireDefaultConfigurationSet(name, region))
                .orElse(configurationSetName);
    }

    /**
     * The ARN of the configuration set a send from {@code source} naming none uses, in the caller's
     * account, as {@link #resolveDefaultConfigurationSet} picks it; empty where its raw message
     * {@code rawMessage} names one in its {@code X-SES-CONFIGURATION-SET} header, which the send
     * uses in place of the default, as {@link #sendRawEmail} reads it ("Amazon SES only defaults to
     * the assigned configuration set when no other set is specified at the time of sending"), where
     * a delegate sender sends it, under another account's identity that {@code sourceArn} or
     * {@code fromArn} names (v1's SourceArn and FromArn, v2's FromEmailAddressIdentityArn as
     * both), or else its raw message's {@code X-SES-SOURCE-ARN} or {@code X-SES-FROM-ARN} header,
     * as the send reads them ({@link SenderArns}), or where its sending identity has no default.
     * Read in place, as {@link #storedTags} reads, and whether the set still exists or not, as a
     * send naming a set is checked on that set before SES looks it up.
     */
    public Optional<String> defaultConfigurationSetArn(String source, String sourceArn, String fromArn,
                                                       String rawMessage, String region) {
        boolean raw = rawMessage != null && !rawMessage.isBlank();
        if (raw && !MimeMessages.firstHeaders(rawMessage, List.of(SesRawMessage.HEADER_CONFIGURATION_SET)).isEmpty()) {
            return Optional.empty();
        }
        String accountId = callerAccountId();
        SesRawMessage.Headers headers = raw ? SesRawMessage.parseRawHeaders(rawMessage) : SesRawMessage.Headers.empty();
        if (SenderArns.of(sourceArn, fromArn, headers).delegated(accountId)) {
            return Optional.empty();
        }
        return sendingIdentityDefault(source,
                        identity -> identityService.storedConfigurationSetName(identity, region, accountId))
                .map(name -> AwsArnUtils.Arn.of("ses", region, accountId, "configuration-set/" + name).toString());
    }

    /**
     * The default configuration set of the identity a send from {@code source} uses, as
     * {@code recorded} reads each identity's: its email address's, else its domain's, as an
     * address's default overrides its domain's; empty where neither records one.
     */
    private static Optional<String> sendingIdentityDefault(String source,
                                                           Function<String, Optional<String>> recorded) {
        if (source == null || source.isBlank()) {
            return Optional.empty();
        }
        String email = extractEmailAddress(source);
        if (email.isBlank()) {
            return Optional.empty();
        }
        Optional<String> fromEmail = recorded.apply(email);
        int at = email.indexOf('@');
        if (fromEmail.isPresent() || at < 0 || at == email.length() - 1) {
            return fromEmail;
        }
        return recorded.apply(email.substring(at + 1));
    }

    private String requireDefaultConfigurationSet(String name, String region) {
        // AWS: deleting the configuration set that is an identity's default, then sending through
        // that identity, fails with a bad-request error rather than silently sending without it.
        if (configSetService.find(name, region).isEmpty()) {
            throw new AwsException("BadRequestException",
                    "Configuration set <" + name + "> does not exist.", 400);
        }
        return name;
    }

    // ──────────────────────────── Templates ────────────────────────────

    // Email templates live in SesTemplateService, which the v2 controller and the v1 handler call
    // directly; only the delete stays here for the tenant-association guard. The templated-send
    // path below reads templates through the service, and ARN-dispatched tagging through find/save.

    public void deleteTemplate(String templateName, String region) {
        tenantService.deleteBackingResource(SesTenantService.RESOURCE_TYPE_TEMPLATE, templateName,
                region, () -> templateService.deleteTemplate(templateName, region));
    }

    // ──────────── Custom verification email templates (v1 + v2 shared store) ────────────
    // Verified against real AWS: the From address must be a verified identity, redirection URLs
    // must be valid, and the template body is not content-validated. Floci enforces the
    // From-verified check against its own identity store (it does track verified identities).

    public void createCustomVerificationEmailTemplate(CustomVerificationEmailTemplate template, String region) {
        // The From-verified check inside validation reaches the Identity domain, so the facade
        // validates here before the storage service performs the create.
        validateCustomVerificationTemplate(template, region);
        cvetService.createCustomVerificationEmailTemplate(template, region);
    }

    /**
     * The v2 update, which takes every member and replaces the stored template with them. The v1
     * update is {@link #patchCustomVerificationEmailTemplate}.
     */
    public void replaceCustomVerificationEmailTemplate(CustomVerificationEmailTemplate template, String region) {
        // Validate (including the From-verified identity check and the required-field checks) before
        // delegating the storage update, matching createCustomVerificationEmailTemplate.
        validateCustomVerificationTemplate(template, region);
        cvetService.replaceCustomVerificationEmailTemplate(template, region);
    }

    /**
     * The v1 update, which unlike the v2 one takes any subset of the members (probed). Only the
     * members given are checked, redirection URLs before the sender, and all of it before the
     * template's existence. An empty member is checked as if it were absent.
     */
    public void patchCustomVerificationEmailTemplate(CustomVerificationEmailTemplate changes, String region) {
        requireCvetField(changes.getTemplateName(), "TemplateName");
        checkCvetUrlsAndSender(changes, region);
        cvetService.patchCustomVerificationEmailTemplate(changes, region);
    }

    /**
     * The checks every create and update shares, in the order SES runs them (probed on v1 and v2):
     * the success URL, the failure URL, then the sender. A member left out is not checked, which
     * only the v1 update allows. The sentences are the v1 ones; {@link SesV2Json#remapCvetWriteException}
     * restates them for v2.
     */
    private void checkCvetUrlsAndSender(CustomVerificationEmailTemplate t, String region) {
        if (isGiven(t.getSuccessRedirectionURL()) && !isValidRedirectUrl(t.getSuccessRedirectionURL())) {
            throw new AwsException("InvalidParameterValue", CVET_SUCCESS_URL_INVALID, 400);
        }
        if (isGiven(t.getFailureRedirectionURL()) && !isValidRedirectUrl(t.getFailureRedirectionURL())) {
            throw new AwsException("InvalidParameterValue", CVET_FAILURE_URL_INVALID, 400);
        }
        if (isGiven(t.getFromEmailAddress()) && !identityService.isVerifiedSender(t.getFromEmailAddress(), region)) {
            throw new AwsException("FromEmailAddressNotVerified",
                    "The from email address " + t.getFromEmailAddress() + " is not verified.", 400);
        }
    }

    private static boolean isGiven(String member) {
        return member != null && !member.isEmpty();
    }

    // AWS appends this exact disclaimer to the end of every custom verification email and it cannot
    // be removed (SES docs Q10).
    private static final String CUSTOM_VERIFICATION_DISCLAIMER =
            "If you did not request to verify this email address, please disregard this message.";

    public String sendCustomVerificationEmail(String emailAddress, String templateName,
                                              String configurationSetName, String region) {
        // AWS validates the recipient before the template exists check (probe-confirmed): a blank
        // address is "Email address not specified."; anything that isn't a single valid address —
        // no local-part/domain separator, more than one separator, whitespace, or longer than 320
        // chars — is "Invalid email address<addr>." (both InvalidParameterValue / 400, remapped to
        // BadRequestException on v2). The separator count ignores '@' inside a quoted local part,
        // since AWS accepts an RFC-5321 quoted local part that contains '@' (e.g. "a@b"@example.com).
        if (emailAddress == null || emailAddress.isBlank()) {
            throw new AwsException("InvalidParameterValue", "Email address not specified.", 400);
        }
        // A leading/trailing '@' means an empty local part (@example.com) or empty domain (local@),
        // both of which AWS rejects (probe-confirmed). AWS does not require a dot in the domain
        // (a@b is accepted), so no stricter domain shape is enforced.
        boolean emptyBoundary = emailAddress.charAt(0) == '@'
                || emailAddress.charAt(emailAddress.length() - 1) == '@';
        if (emailAddress.length() > 320 || unquotedAtCount(emailAddress) != 1 || emptyBoundary
                || emailAddress.chars().anyMatch(Character::isWhitespace)) {
            throw new AwsException("InvalidParameterValue",
                    "Invalid email address<" + emailAddress + ">.", 400);
        }
        if (templateName == null || templateName.isBlank()) {
            throw new AwsException("InvalidParameterValue", "TemplateName is required.", 400);
        }
        CustomVerificationEmailTemplate template = cvetService.find(templateName, region)
                .orElseThrow(() -> new AwsException("CustomVerificationEmailTemplateDoesNotExist",
                        "Template <" + templateName + "> does not exist", 400));
        if (!identityService.isVerifiedSender(template.getFromEmailAddress(), region)) {
            throw new AwsException("FromEmailAddressNotVerified",
                    "Email address is not verified. The following identities failed the check in region "
                            + region.toUpperCase(Locale.ROOT) + ": " + template.getFromEmailAddress(), 400);
        }
        String effectiveConfigSet = resolveDefaultConfigurationSet(configurationSetName,
                template.getFromEmailAddress(), SenderArns.NONE, region);
        configSetService.validateForSending(effectiveConfigSet, region);
        Map<String, String> suppressedReasons =
                collectSuppressedReasons(List.of(emailAddress), effectiveConfigSet, region);

        // AWS registers the recipient as a pending-verification identity as part of sending the
        // verification email, so ListIdentities / GetIdentityVerificationAttributes surface it.
        identityService.markPendingEmailIdentity(emailAddress, region);

        // AWS sends the template content verbatim and appends a fixed, non-removable disclaimer (SES
        // docs Q10). AWS also appends a unique verification link, which Floci does not reproduce
        // because it has no verification-click flow. The template body carries no placeholder that
        // AWS substitutes, so the content itself is passed through unchanged.
        String body = template.getTemplateContent() == null ? "" : template.getTemplateContent();
        String renderedHtml = body + "<p>" + CUSTOM_VERIFICATION_DISCLAIMER + "</p>";

        String messageId = UUID.randomUUID().toString();
        // The template content is account-supplied, so it goes through the same content scan as
        // any other send; a rejected verification email is recorded without its body and not relayed.
        boolean rejected = SesContentScan.containsTestVirus(template.getTemplateSubject(), renderedHtml);
        SentEmail email = new SentEmail(messageId, region, template.getFromEmailAddress(),
                List.of(emailAddress), List.of(), List.of(), List.of(),
                template.getTemplateSubject(), null, renderedHtml);
        email.setReturnPath(template.getFromEmailAddress());
        email.setConfigurationSetName(firstNonBlank(effectiveConfigSet));
        email.setInsights(SesMessageInsights.build(List.of(emailAddress),
                SesRecipientEvents.classify(List.of(emailAddress), suppressedReasons, rejected),
                email.getSentAt()));
        if (rejected) {
            email.discardContent(SesRecipientEvents.CONTENT_REJECT_REASON);
        }
        sentEmailService.record(region, messageId, email);
        if (!rejected && suppressedReasons.isEmpty()) {
            smtpRelay.relay(SmtpRelay.RelayMessage.builder(template.getFromEmailAddress())
                    .returnPath(template.getFromEmailAddress())
                    .to(List.of(emailAddress))
                    .cc(List.of())
                    .bcc(List.of())
                    .replyTo(List.of())
                    .subject(template.getTemplateSubject())
                    .bodyHtml(renderedHtml)
                    .headers(List.of())
                    .messageId(messageId)
                    .build());
            LOG.infov("SES custom verification email sent: to={0}, template={1}, messageId={2}",
                    emailAddress, templateName, messageId);
        } else {
            LOG.infov("SES custom verification email not relayed ({0}): to={1}, template={2}, messageId={3}",
                    rejected ? "content rejected" : "recipient suppressed", emailAddress, templateName,
                    messageId);
        }
        publishSendEvents(effectiveConfigSet, messageId, template.getFromEmailAddress(),
                template.getTemplateSubject(), List.of(emailAddress), List.of(), List.of(),
                List.of(emailAddress), suppressedReasons, rejected, List.of(), List.of(), region);
        return messageId;
    }

    // Counts '@' characters outside a quoted local part. A valid address has exactly one — the
    // local-part/domain separator; '@' inside a quoted local part (honoring backslash escapes) is
    // part of the local part and doesn't count, so AWS-accepted forms like "a@b"@example.com pass
    // while a@@b.com and "a"@@example.com are rejected.
    private static int unquotedAtCount(String address) {
        int count = 0;
        boolean inQuotes = false;
        boolean escaped = false;
        for (int i = 0; i < address.length(); i++) {
            char c = address.charAt(i);
            if (escaped) {
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                inQuotes = !inQuotes;
            } else if (c == '@' && !inQuotes) {
                count++;
            }
        }
        return count;
    }

    private void validateCustomVerificationTemplate(CustomVerificationEmailTemplate t, String region) {
        requireCvetField(t.getTemplateName(), "TemplateName");
        requireCvetField(t.getFromEmailAddress(), "FromEmailAddress");
        requireCvetField(t.getTemplateSubject(), "TemplateSubject");
        requireCvetField(t.getTemplateContent(), "TemplateContent");
        requireCvetField(t.getSuccessRedirectionURL(), "SuccessRedirectionURL");
        requireCvetField(t.getFailureRedirectionURL(), "FailureRedirectionURL");
        checkCvetUrlsAndSender(t, region);
    }

    private static boolean isValidRedirectUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            return uri.getHost() != null
                    && ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static void requireCvetField(String value, String name) {
        if (value == null || value.isBlank()) {
            // v1-native code; the v2 controller remaps it to BadRequestException via remapV1Exception,
            // so the Query API stays consistent with requireParam and v2 behavior is unchanged.
            throw new AwsException("InvalidParameterValue", name + " is required.", 400);
        }
    }

    public ConfigurationSet createConfigurationSet(ConfigurationSet configSet, String region) {
        return contactService.withContactListsLocked(() -> configSetService.createConfigurationSet(configSet, region,
                domain -> isVerifiedDomainIdentity(domain, region),
                pool -> dedicatedIpService.dedicatedIpPoolExists(pool, region),
                options -> contactService.requireUsableByConfigurationSet(options, region)));
    }

    public void updateConfigurationSet(String configSetName, MessageSecurityOptions messageSecurityOptions,
                                       ContactListOptions contactListOptions, TrackingOptions trackingOptions,
                                       String region) {
        contactService.withContactListsLocked(() -> {
            configSetService.update(configSetName, messageSecurityOptions, contactListOptions, trackingOptions, region,
                    domain -> isVerifiedDomainIdentity(domain, region),
                    options -> contactService.requireUsableByConfigurationSet(options, region));
            return null;
        });
    }

    // The option operations live in the service; the facade only supplies the cross-domain probes
    // (a verified domain identity, a dedicated IP pool) as predicates.

    public void setConfigurationSetTrackingOptions(String configSetName, TrackingOptions options, String region) {
        configSetService.setTrackingOptions(configSetName, options, region,
                domain -> isVerifiedDomainIdentity(domain, region));
    }

    public void setConfigurationSetDeliveryOptions(String configSetName, DeliveryOptions options, String region) {
        configSetService.setDeliveryOptions(configSetName, options, region,
                pool -> dedicatedIpService.dedicatedIpPoolExists(pool, region));
    }

    /**
     * True when {@code identity}, an email address or a domain, is a verified identity of the
     * caller's account in {@code region}. Cognito reads it to decide whether a user pool's
     * {@code SourceArn} may be its sender.
     */
    public boolean isVerifiedIdentity(String identity, String region) {
        return identityService.isIdentityVerified(identity, region);
    }

    private boolean isVerifiedDomainIdentity(String domain, String region) {
        Identity identity = identityService.getIdentityVerificationAttributes(domain, region);
        return identity != null && "Success".equals(identity.getVerificationStatus())
                && "Domain".equals(identity.getIdentityType());
    }

    public void createConfigurationSetTrackingOptions(String configSetName, String customRedirectDomain,
                                                      String region) {
        configSetService.createTrackingOptions(configSetName, customRedirectDomain, region,
                domain -> isVerifiedDomainIdentity(domain, region));
    }

    public void updateConfigurationSetTrackingOptions(String configSetName, String customRedirectDomain,
                                                      String region) {
        configSetService.updateTrackingOptions(configSetName, customRedirectDomain, region,
                domain -> isVerifiedDomainIdentity(domain, region));
    }

    public void deleteConfigurationSet(String name, String region) {
        configSetService.get(name, region);
        tenantService.deleteBackingResource(SesTenantService.RESOURCE_TYPE_CONFIGURATION_SET, name,
                region, () -> configSetService.remove(name, region));
    }

    // ──────────────────────── Tenants (multi-tenancy) ────────────────────────
    // Tenants live in SesTenantService, which the v2 controller calls directly for the tenant
    // record, its suppression attributes and the tenant's resource list; the facade keeps the
    // association operations that check the identity, configuration set or template exists, and
    // the delete cascade.

    public void deleteTenant(String tenantName, String region) {
        // The tenant-scoped suppression entries live in the suppression domain; the callback runs
        // their cascade inside the tenant lock, before the associations and the tenant record.
        tenantService.deleteTenant(tenantName, region,
                tenant -> suppressionService.deleteAllForTenant(region, tenant.tenantId()));
    }

    // The association operations validate resource existence here in the facade — the tenant domain
    // owns the association store, but only this class can reach the identity/configuration-set/template
    // stores without a service→service dependency.

    public void createTenantResourceAssociation(String tenantName, String resourceArn,
                                                String accountId, String region) {
        SesTenantService.AssociationResource ref =
                SesTenantService.parseResourceArn(resourceArn, accountId, region);
        Tenant tenant = tenantService.tenantForAssociation(tenantName, region);
        // The existence check runs inside the association lock so it stays atomic with the
        // backing-resource delete guards.
        tenantService.associate(tenant, ref, region, () -> requireTenantResourceExists(ref, region));
    }

    public void deleteTenantResourceAssociation(String tenantName, String resourceArn,
                                                String accountId, String region) {
        SesTenantService.AssociationResource ref =
                SesTenantService.parseResourceArn(resourceArn, accountId, region);
        Tenant tenant = tenantService.tenantForAssociation(tenantName, region);
        // AWS still 404s on a missing resource even though removing a missing association succeeds.
        requireTenantResourceExists(ref, region);
        tenantService.disassociate(tenant, ref, region);
    }

    // Probe-confirmed order: the resource is resolved first, so a bad page on a missing resource is
    // the 404; the page size and token come last.
    public PaginatedResult<TenantResourceAssociation> listResourceTenants(String resourceArn, SesListPaging paging,
                                                                          Integer pageSize, String nextToken,
                                                                          String accountId, String region) {
        SesTenantService.AssociationResource ref =
                SesTenantService.parseResourceArn(resourceArn, accountId, region);
        requireTenantResourceExists(ref, region);
        return tenantService.listResourceTenants(ref, region, paging, pageSize, nextToken);
    }

    /**
     * The first half of the tenant send gate, run where each send starts: resolves the
     * tenant with the send-flavored not-found wording and refuses a tenant whose sending is DISABLED,
     * or returns null for a send with no tenant. Placement is probe-confirmed: request-shape
     * validation (a missing Content, an incomplete inline template, a missing FromEmailAddress on Simple,
     * the bulk template-content checks) runs before the tenant lookup, while the recipient checks,
     * the raw MIME-From derivation, and identity verification all lose to the tenant 404. The
     * DISABLED refusal also beats identity verification, the association check and a raw message's
     * missing recipients, but the configuration set the request names is looked up before it, and
     * a Simple or Template send's {@code envelope} has its address and recipient checks run first.
     * The association half runs at the end of the send, see {@code requireTenantAssociations}.
     */
    private Tenant requireSendingTenant(String tenantName, String region, SendEmailRequest envelope,
                                        Supplier<String> configurationSetBeforeRefusal) {
        if (tenantName == null) {
            return null;
        }
        Tenant tenant = tenantService.tenantForSending(tenantName, region, callerAccountId());
        requireSendingEnabled(tenant, configurationSetBeforeRefusal, region, envelope);
        return tenant;
    }

    // The second half of the tenant send gate, and the last check of a send: AWS reports a missing
    // configuration set or stored template and an unverified sender or return path ahead of the 403
    // (probe-confirmed). Every resource the send uses must be associated with the tenant: the
    // sender's identity, the effective configuration set (an omitted name resolves to the sender
    // identity's default, which needs the association just as an explicit one does) and the stored
    // template.
    private void requireTenantAssociations(Tenant tenant, String source, String effectiveConfigSet,
                                           String templateName, String region) {
        if (tenant == null) {
            return;
        }
        String accountId = callerAccountId();
        List<SesTenantService.AssociationResource> used = new ArrayList<>();
        if (source != null && !source.isBlank()) {
            String identityName = sendIdentityName(source, region);
            used.add(new SesTenantService.AssociationResource(
                    SesTenantService.RESOURCE_TYPE_IDENTITY, identityName,
                    AwsArnUtils.Arn.of("ses", region, accountId, "identity/" + identityName).toString()));
        }
        if (effectiveConfigSet != null && !effectiveConfigSet.isBlank()) {
            used.add(new SesTenantService.AssociationResource(
                    SesTenantService.RESOURCE_TYPE_CONFIGURATION_SET, effectiveConfigSet,
                    AwsArnUtils.Arn.of("ses", region, accountId, "configuration-set/" + effectiveConfigSet)
                            .toString()));
        }
        if (templateName != null && !templateName.isBlank()) {
            used.add(new SesTenantService.AssociationResource(
                    SesTenantService.RESOURCE_TYPE_TEMPLATE, templateName,
                    AwsArnUtils.Arn.of("ses", region, accountId, "template/" + templateName).toString()));
        }
        tenantService.requireResourcesAssociated(tenant, used, region);
    }

    private void requireSendingEnabled(Tenant tenant, Supplier<String> configurationSetName, String region,
                                       SendEmailRequest envelope) {
        if (!"DISABLED".equals(tenant.sendingStatus())) {
            return;
        }
        if (envelope != null) {
            SesAddressSyntax.requireEnvelope(envelope);
            requireRecipients(envelope);
        }
        String configurationSet = configurationSetName.get();
        if (configurationSet != null && !configurationSet.isBlank()) {
            configSetService.get(configurationSet, region);
        }
        throw new AwsException("MessageRejected", "Sending disabled for <" + tenant.tenantArn()
                + ">. For more information, please check the resource configuration and status.", 400);
    }

    // The gate names the identity the way AWS did in the probed error: the exact address identity
    // when one exists, otherwise the domain identity the address falls under. The sender may carry
    // display-name syntax ("Name <a@b>"), so the bare address is extracted first.
    private String sendIdentityName(String fromEmailAddress, String region) {
        String email = extractEmailAddress(fromEmailAddress);
        if (email.isBlank()) {
            return fromEmailAddress.trim();
        }
        if (identityService.find(email, region).isPresent()) {
            return email;
        }
        int at = email.lastIndexOf('@');
        if (at >= 0) {
            String domain = email.substring(at + 1);
            if (identityService.find(domain, region).isPresent()) {
                return domain;
            }
        }
        return email;
    }

    // The association APIs 404 with a per-type message when the referenced resource is missing; the
    // trailing colon on the configuration-set variant is AWS's own.
    private void requireTenantResourceExists(SesTenantService.AssociationResource ref, String region) {
        boolean exists = switch (ref.type()) {
            case SesTenantService.RESOURCE_TYPE_IDENTITY ->
                    identityService.find(ref.name(), region).isPresent();
            case SesTenantService.RESOURCE_TYPE_CONFIGURATION_SET ->
                    SesConfigurationSetService.isValidName(ref.name())
                            && configSetService.find(ref.name(), region).isPresent();
            case SesTenantService.RESOURCE_TYPE_TEMPLATE ->
                    templateService.find(ref.name(), region).isPresent();
            default -> false;
        };
        if (exists) {
            return;
        }
        String message = switch (ref.type()) {
            case SesTenantService.RESOURCE_TYPE_IDENTITY ->
                    "Identity <" + ref.name() + "> does not exist";
            case SesTenantService.RESOURCE_TYPE_CONFIGURATION_SET ->
                    "Configuration set <" + ref.name() + "> does not exist:";
            default -> "Email template <" + ref.name() + "> does not exist";
        };
        throw new AwsException("NotFoundException", message, 404);
    }

    // ──────────────── Identity (sending authorization) policies ────────────────
    // One shared store behind the v1 (PutIdentityPolicy/GetIdentityPolicies/ListIdentityPolicies/
    // DeleteIdentityPolicy) and v2 (Create/Get/Update/DeleteEmailIdentityPolicy) APIs. Verified
    // against real AWS. Floci stores and returns policies but does not enforce the authorization
    // (Principal-account existence, Resource-ARN match, or send-time checks) — it has no account
    // registry and does not gate sending, so these are treated as metadata.
    // Policy storage lives in SesPolicyService; this facade forwards, and for the v2 mutators it runs
    // the identity-existence check (an Identity-domain read) first, before delegating.

    public void createEmailIdentityPolicy(String identity, String policyName, String policy, String region) {
        requireIdentityExists(identity, region);
        policyService.createEmailIdentityPolicy(identity, policyName, policy, region);
    }

    public void updateEmailIdentityPolicy(String identity, String policyName, String policy, String region) {
        requireIdentityExists(identity, region);
        policyService.updateEmailIdentityPolicy(identity, policyName, policy, region);
    }

    public Map<String, String> getEmailIdentityPolicies(String identity, String region) {
        requireIdentityExists(identity, region);
        return policyService.listAllPolicies(identity, region);
    }

    public void deleteEmailIdentityPolicy(String identity, String policyName, String region) {
        requireIdentityExists(identity, region);
        policyService.deleteEmailIdentityPolicy(identity, policyName, region);
    }

    private void requireIdentityExists(String identity, String region) {
        if (identityService.find(identity, region).isEmpty()) {
            throw new AwsException("NotFoundException",
                    "Email identity <" + identity + "> does not exist.", 404);
        }
    }

    /**
     * Returns the effective suppression reasons for a send that is using
     * {@code configurationSetName}. Per the AWS V2 contract, a configuration
     * set's {@code SuppressionOptions} (when present) overrides the
     * account-level reasons — including an empty list, which explicitly
     * disables suppression filtering for that set. Falls back to the
     * account-level reasons when the configuration set has no override, or
     * when {@code configurationSetName} is null/blank (i.e. the caller didn't
     * specify a configuration set).
     */
    public List<String> getEffectiveSuppressedReasons(String configurationSetName, String region) {
        if (configurationSetName != null && !configurationSetName.isBlank()) {
            ConfigurationSet cs = configSetService.get(configurationSetName, region);
            SuppressionOptions options = cs.getSuppressionOptions();
            if (options != null) {
                return List.copyOf(options.getSuppressedReasons());
            }
        }
        return List.copyOf(
                suppressionService.getAccountSuppressionAttributes(region).getSuppressedReasons());
    }

    public List<Tag> listResourceTags(String arn, String region) {
        if (arn == null) {
            // AWS answers an omitted ResourceArn on this read with a 500 InternalFailure
            // (probe-confirmed); Floci keeps a client error rather than mirror a server fault.
            throw new AwsException("BadRequestException", "ResourceArn is required.", 400);
        }
        ResourceRef ref = parseSesArn(arn);
        requireCallerAccount(ref);
        requireValidResourceName(ref);
        List<Tag> tags = taggableDomains.get(ref.type()).listTags(ref.name(), region);
        // AWS checks existence against the signing region but keys the tag store by the literal
        // ARN: a mismatched ARN region passes the existence check above yet addresses an ARN
        // nothing was ever tagged under, so the result is empty (probe-confirmed across all six
        // resource types).
        if (!ref.region().equals(region)) {
            return List.of();
        }
        return tags;
    }

    /**
     * The ARN of the caller's tenant named {@code tenantName} in {@code region}, read in place; empty when there is
     * none. IAM reads it for a request naming a tenant by its name, whose ARN ends in the id SES minted.
     */
    public Optional<String> tenantArn(String tenantName, String region) {
        return tenantService.storedArn(tenantName, region, callerAccountId());
    }

    /**
     * The tags of the identity, configuration set, template, contact list, custom verification email template,
     * dedicated IP pool, tenant or multi-region endpoint the ARN names, in the account and Region it names, as
     * {@code ListTagsForResource} reads them; empty for an ARN of another account or with no Region, of a kind SES
     * does not tag, or naming no resource it holds. Read in place, as each domain's {@code storedTags} reads it: the lookup the tag operations
     * make moves a pre-multi-account entry into the caller's account, which a read made before the request is allowed
     * must not do. Every tag change stores a new list, so the copy each domain hands back is of one whole set.
     */
    public Map<String, String> storedTags(String arn) {
        try {
            ResourceRef ref = parseSesArn(arn);
            if (!ref.account().equals(callerAccountId()) || ref.region().isBlank()) {
                return Map.of();
            }
            Map<String, String> tags = new LinkedHashMap<>();
            for (Tag tag : taggableDomains.get(ref.type()).storedTags(ref.name(), ref.region(), ref.account())) {
                tags.put(tag.key(), tag.value());
            }
            return tags;
        } catch (AwsException expected) {
            // An ARN that names no resource SES holds has no stored tags for IAM to read.
            return Map.of();
        }
    }

    public void tagResource(String arn, String region, List<Tag> newTags) {
        ResourceRef ref = parseSesArn(requireResourceArnMember(arn));
        requireCallerAccount(ref);
        requireValidResourceName(ref);
        // Existence in the signing region is checked before the ARN's region is compared: a missing
        // resource is a 404 even when the regions also differ (probe-confirmed).
        SesTaggable domain = taggableDomains.get(ref.type());
        domain.listTags(ref.name(), region);
        if (!ref.region().equals(region)) {
            throw new AwsException("BadRequestException", "Failed to tag resource", 400);
        }
        // An empty Tags list is not an error: AWS still runs the account, region, and existence
        // checks and then applies the empty merge as a no-op (probe-confirmed).
        List<Tag> tags = newTags == null ? List.of() : newTags;
        SesTags.validate(tags);
        domain.tag(ref.name(), region, tags);
    }

    /**
     * Checks, without writing, a tag change made as {@code UntagResource} of {@code removedKeys}
     * followed by {@code TagResource} of {@code added}: the incoming tags pass the checks
     * {@code TagResource} applies, and the resulting set stays within the 50-tag ceiling. Lets a
     * caller refuse the change before any of it is applied.
     */
    public void checkTagChange(List<Tag> existing, List<String> removedKeys, List<Tag> added) {
        SesTags.validate(added);
        Map<String, String> result = new LinkedHashMap<>();
        for (Tag tag : existing) {
            result.put(tag.key(), tag.value());
        }
        removedKeys.forEach(result::remove);
        for (Tag tag : added) {
            result.put(tag.key(), tag.value());
        }
        SesTags.validateMergedCount(result.size());
    }

    public void untagResource(String arn, String region, List<String> tagKeys) {
        ResourceRef ref = parseSesArn(requireResourceArnMember(arn));
        requireCallerAccount(ref);
        if (tagKeys == null || tagKeys.isEmpty()) {
            // AWS rejects a missing/empty TagKeys member with a message-less ValidationException
            // (probe-confirmed: only the error-type header, empty body), after the account guard
            // and before the name, existence and region checks. The null message is deliberate: it
            // surfaces through Floci's standard error body as "message":null, which restJson1 SDKs
            // parse the same way as AWS's empty body since they read x-amzn-errortype first.
            throw new AwsException("ValidationException", null, 400);
        }
        requireValidResourceName(ref);
        SesTaggable domain = taggableDomains.get(ref.type());
        domain.listTags(ref.name(), region);
        if (!ref.region().equals(region)) {
            throw new AwsException("BadRequestException", "Failed to untag resource", 400);
        }
        domain.untag(ref.name(), region, tagKeys);
    }

    // name is everything after the type's first slash and may itself contain one: a tenant ARN's
    // <name>/<tenantId> remainder passes through whole, decomposed by the tenant domain.
    private record ResourceRef(String account, String region, String type, String name) {}

    /**
     * AWS rejects a tag operation whose ARN carries a different account id before any region or
     * existence check (probe-confirmed): the account error wins even when the region is also
     * mismatched or the resource doesn't exist anywhere.
     */
    private void requireCallerAccount(ResourceRef ref) {
        String callerAccountId = callerAccountId();
        if (!ref.account().equals(callerAccountId)) {
            throw new AwsException("BadRequestException",
                    "Operations on a resource created in a different account is not allowed", 400);
        }
    }

    // TagResource and UntagResource reject an omitted ResourceArn with the same message-less
    // ValidationException as an omitted TagKeys (probe-confirmed).
    private static String requireResourceArnMember(String arn) {
        if (arn == null) {
            throw new AwsException("ValidationException", null, 400);
        }
        return arn;
    }

    // A configuration-set name that breaks the naming rule is a message-less ValidationException,
    // after the account check and before existence (probe-confirmed).
    private static void requireValidResourceName(ResourceRef ref) {
        if ("configuration-set".equals(ref.type()) && !SesConfigurationSetService.isValidName(ref.name())) {
            throw new AwsException("ValidationException", null, 400);
        }
    }

    /**
     * AWS answers every malformed tag ARN with one message (probe-confirmed). The partition and
     * service are never compared, only required: any value addresses the same resource. The region
     * may be empty; it only meets the signing-region comparison.
     */
    private ResourceRef parseSesArn(String arn) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException e) {
            throw invalidResourceArn();
        }
        if (parsed.partition().isEmpty() || parsed.service().isEmpty() || parsed.accountId().isEmpty()) {
            throw invalidResourceArn();
        }
        String resource = parsed.resource();
        int slash = resource.indexOf('/');
        if (slash < 0) {
            throw invalidResourceArn();
        }
        String type = resource.substring(0, slash);
        String name = resource.substring(slash + 1);
        if (!taggableDomains.containsKey(type) || name.isBlank()) {
            throw invalidResourceArn();
        }
        // Identity names keep their pass-through: an email local part may legally hold either character.
        if (!"identity".equals(type)
                && (name.contains(":") || (!"tenant".equals(type) && name.contains("/")))) {
            throw invalidResourceArn();
        }
        return new ResourceRef(parsed.accountId(), parsed.region(), type, name);
    }

    private static AwsException invalidResourceArn() {
        return new AwsException("BadRequestException", "ResourceArn is not the expected format", 400);
    }

    // ──────────────────────────── Suppression list ────────────────────────────
    // Storage lives in SesSuppressionService, and the account-level attributes are read and
    // written by the v2 controller through it directly. What stays here is the tenant routing: a
    // TenantName sends the operation to that tenant's own list, which is fully separate from the
    // account list on AWS, and the reason and address validation still runs first, matching the
    // probed precedence where request validation precedes tenant existence. The send filters
    // (collectSuppressedReasons) read entries back through the service.

    public void putSuppressedDestination(String region, String emailAddress, String reason,
                                         String tenantName) {
        if (tenantName == null) {
            suppressionService.putSuppressedDestination(region, emailAddress, reason);
            return;
        }
        // The address and reason are validated before the tenant is resolved, keeping request
        // validation ahead of tenant existence for every member, as on the attribute operations.
        SesSuppressionService.normalizeSuppressionEmail(emailAddress);
        SesSuppressionService.validateSuppressionReason(reason, "reason", false);
        tenantService.runWithTenant(tenantName, region, tenant -> {
            suppressionService.putTenantSuppressedDestination(region, tenant.tenantId(),
                    tenantName, emailAddress, reason);
            return null;
        });
    }

    public SuppressedDestination getSuppressedDestination(String region, String emailAddress,
                                                          String tenantName) {
        if (tenantName == null) {
            return suppressionService.getSuppressedDestination(region, emailAddress);
        }
        SesSuppressionService.normalizeSuppressionEmail(emailAddress);
        return tenantService.runWithTenant(tenantName, region, tenant ->
                suppressionService.getTenantSuppressedDestination(region, tenant.tenantId(),
                        emailAddress));
    }

    public void deleteSuppressedDestination(String region, String emailAddress, String tenantName) {
        if (tenantName == null) {
            suppressionService.deleteSuppressedDestination(region, emailAddress);
            return;
        }
        SesSuppressionService.normalizeSuppressionEmail(emailAddress);
        tenantService.runWithTenant(tenantName, region, tenant -> {
            suppressionService.deleteTenantSuppressedDestination(region, tenant.tenantId(),
                    emailAddress);
            return null;
        });
    }

    public PaginatedResult<SuppressedDestination> listSuppressedDestinations(
            String region, List<String> reasonFilters, String tenantName, SesListPaging paging, Integer pageSize,
            String nextToken) {
        if (tenantName == null) {
            return suppressionService.listSuppressedDestinations(region, reasonFilters, paging, pageSize,
                    nextToken);
        }
        SesSuppressionService.validateReasonFilters(reasonFilters);
        return tenantService.runWithTenant(tenantName, region, tenant ->
                suppressionService.listTenantSuppressedDestinations(region, tenant.tenantId(),
                        reasonFilters, paging, pageSize, nextToken));
    }

    public List<SuppressedDestination> listSuppressedDestinations(String region,
                                                                  List<String> reasonFilters,
                                                                  String tenantName) {
        if (tenantName == null) {
            return suppressionService.listSuppressedDestinations(region, reasonFilters);
        }
        SesSuppressionService.validateReasonFilters(reasonFilters);
        return tenantService.runWithTenant(tenantName, region, tenant ->
                suppressionService.listTenantSuppressedDestinations(region, tenant.tenantId(),
                        reasonFilters));
    }

    /**
     * Resolve the effective suppression reason for each address in a single pass over the
     * store and the effective settings. The returned map only contains entries for
     * addresses that ARE suppressed (i.e., on the list AND whose reason matches the
     * effective {@code suppressedReasons} — the configuration set's
     * {@code SuppressionOptions} override if present, else the account-level reasons).
     * Callers reuse this map for both the SMTP relay filter and the event-publishing
     * partitioning so the store is read once per send regardless of the number of
     * consumers.
     */
    Map<String, String> collectSuppressedReasons(Collection<String> addresses,
                                                  String configurationSetName, String region) {
        if (addresses == null || addresses.isEmpty()) {
            return Map.of();
        }
        List<String> effectiveReasons = getEffectiveSuppressedReasons(configurationSetName, region);
        if (effectiveReasons == null || effectiveReasons.isEmpty()) {
            return Map.of();
        }
        Set<String> reasonFilter = Set.copyOf(effectiveReasons);
        Map<String, String> result = new LinkedHashMap<>();
        for (String address : addresses) {
            if (address == null || address.isBlank() || result.containsKey(address)) {
                continue;
            }
            SuppressedDestination entry = suppressionService.findSuppressedDestination(region, address)
                    .orElse(null);
            if (entry != null && entry.getReason() != null
                    && reasonFilter.contains(entry.getReason())) {
                result.put(address, entry.getReason());
            }
        }
        return result;
    }

    /**
     * The suppression reason of each recipient, from the suppression list and then the contact list.
     * Called after the checks that refuse a message, because the contact list lookup creates the missing
     * contacts, and before the message is recorded, because an unknown contact list fails the send.
     */
    private Map<String, String> resolveSuppressedReasons(List<String> envelope, ListManagementOptions listManagement,
                                                         String configurationSetName, String region) {
        Map<String, String> reasons = new LinkedHashMap<>(
                collectSuppressedReasons(envelope, configurationSetName, region));
        // putIfAbsent so a suppression-list reason already set for an address (e.g. COMPLAINT) wins
        // over the list-management opt-out and keeps its synthetic event type.
        contactService.collectListManagementOptOuts(envelope, listManagement, region,
                SesService::extractEmailAddress).forEach(reasons::putIfAbsent);
        return reasons;
    }

    private static final String UNSUBSCRIBE_PLACEHOLDER = SesTemplateService.UNSUBSCRIBE_PLACEHOLDER;

    /**
     * The contact list and topic of a send: the request's own, or those the configuration set's
     * {@code ContactListOptions} apply to every email sent with it.
     */
    private ListManagementOptions effectiveListManagement(SendEmailRequest request, String configurationSetName) {
        if (hasListManagement(request.listManagement()) || configurationSetName == null
                || configurationSetName.isBlank()) {
            return request.listManagement();
        }
        return configSetService.find(configurationSetName, request.region())
                .map(ConfigurationSet::getContactListOptions)
                .map(ContactListOptions::getListManagementOptions)
                .map(options -> new ListManagementOptions(options.getContactListName(), options.getTopicName()))
                .orElse(null);
    }

    private static boolean hasListManagement(ListManagementOptions listManagement) {
        return listManagement != null && listManagement.contactListName() != null
                && !listManagement.contactListName().isBlank();
    }

    /**
     * Builds the functional one-click unsubscribe URL served by Floci's {@code /_aws/ses/unsubscribe}
     * endpoint. Unlike AWS's opaque hosted URL, the list, topic, address, and account are carried as readable
     * query parameters so the link is directly usable and testable against the local emulator.
     */
    private String buildUnsubscribeUrl(String region, ListManagementOptions listManagement, String address) {
        String base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return base + "/_aws/ses/unsubscribe?" + SesUnsubscribeController.linkQuery(callerAccountId(), region,
                listManagement.contactListName(), listManagement.topicName(), address);
    }

    /** Replaces up to the first two {@code {{amazonSESUnsubscribeUrl}}} occurrences, as AWS does. */
    private static String replaceUnsubscribePlaceholder(String body, String url) {
        if (body == null || !body.contains(UNSUBSCRIBE_PLACEHOLDER)) {
            return body;
        }
        StringBuilder out = new StringBuilder();
        int from = 0;
        int replaced = 0;
        while (replaced < 2) {
            int at = body.indexOf(UNSUBSCRIBE_PLACEHOLDER, from);
            if (at < 0) {
                break;
            }
            out.append(body, from, at).append(url);
            from = at + UNSUBSCRIBE_PLACEHOLDER.length();
            replaced++;
        }
        out.append(body.substring(from));
        return out.toString();
    }

    private static List<MessageHeader> withUnsubscribeHeaders(List<MessageHeader> headers, String url) {
        List<MessageHeader> out = new ArrayList<>();
        // Override any caller-supplied unsubscribe headers rather than appending a duplicate, matching
        // AWS ("SES will override these headers if they are present in the email").
        if (headers != null) {
            for (MessageHeader h : headers) {
                if (!"List-Unsubscribe".equalsIgnoreCase(h.name())
                        && !"List-Unsubscribe-Post".equalsIgnoreCase(h.name())) {
                    out.add(h);
                }
            }
        }
        out.add(new MessageHeader("List-Unsubscribe", "<" + url + ">"));
        out.add(new MessageHeader("List-Unsubscribe-Post", "List-Unsubscribe=One-Click"));
        return out;
    }

    /**
     * Filter out recipients whose effective suppression reason is non-null. Returns a new
     * list containing only the addresses that should reach the SMTP relay, mirroring AWS
     * SES's "accept the message, but doesn't send it" behaviour for suppressed addresses.
     * Returns the original reference when {@code addresses} is {@code null} or empty.
     */
    static List<String> filterUnsuppressed(List<String> addresses, Map<String, String> suppressedReasons) {
        if (addresses == null || addresses.isEmpty()) {
            return addresses;
        }
        if (suppressedReasons.isEmpty()) {
            return addresses;
        }
        List<String> kept = new ArrayList<>(addresses.size());
        for (String a : addresses) {
            if (!suppressedReasons.containsKey(a)) {
                kept.add(a);
            }
        }
        return kept;
    }

    /**
     * An inline template needs a subject and a text or html part, each with a non-whitespace
     * character, and AWS answers every incomplete shape with the one message (probe-confirmed on
     * v2 SendEmail and SendBulkEmail). It is the first check of a send, and the controller runs
     * it as well, ahead of its own sender and template data checks.
     */
    static void requireInlineTemplateContent(String subject, String textPart, String htmlPart) {
        if (isBlank(subject) || (isBlank(textPart) && isBlank(htmlPart))) {
            throw new AwsException("InvalidTemplate", "Template is missing required fields.", 400);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    // Probe-confirmed: both bulk sends count the destinations before the stored template lookup,
    // v2 also before the configuration set and tenant lookups, and v2 answers an empty list with
    // the same message. The v1 order against the configuration set has not been probed.
    static void requireBulkDestinationCount(int count) {
        if (count < 1 || count > MAX_BULK_DESTINATIONS) {
            throw new AwsException("InvalidParameterValue",
                    "You must specify at least 1 destination, and no more than "
                            + MAX_BULK_DESTINATIONS + " destinations", 400);
        }
    }

    // SES refuses the send outright for an attachment type it does not accept, unlike the content
    // scan, which accepts the message and rejects it afterwards.
    private static void rejectBlockedAttachments(Message parsed) {
        if (SesContentScan.hasBlockedAttachment(parsed)) {
            throw new AwsException("MessageRejected", "Message contains invalid content.", 400);
        }
    }

    public List<BulkEmailEntryResult> sendBulkEmail(SendBulkEmailRequest request) {
        if (request.defaultContent() instanceof EmailContent.InlineTemplate inline) {
            requireInlineTemplateContent(inline.subject(), inline.textPart(), inline.htmlPart());
        }
        if (request.source() == null || request.source().isBlank()) {
            throw new AwsException("InvalidParameterValue", "Source email is required.", 400);
        }
        requireBulkDestinationCount(sizeOf(request.entries()));
        // A request in which no entry names a recipient is answered entry by entry, whatever its
        // tenant and even when its configuration set is unknown or paused (probe-confirmed on
        // SendBulkEmail, and for the configuration set on SendBulkTemplatedEmail too).
        if (!anyBulkRecipient(request.entries())) {
            return emptyDestinationResults(request);
        }
        // SendBulkEmail refuses a DISABLED tenant before it looks up the configuration set, unlike
        // SendEmail (probe-confirmed).
        Tenant tenant = requireSendingTenant(request.tenantName(), request.region(), null, () -> null);
        // A bulk send looks the configuration set up here and refuses a paused one only after the
        // sender check, unlike a single send (probe-confirmed).
        configSetService.requireExistsForSending(request.configurationSetName(), request.region());
        if (!request.recipientLimitPerEntry()) {
            for (BulkEmailEntry entry : request.entries()) {
                int recipientCount = recipientCount(entry);
                if (recipientCount > MAX_RECIPIENTS_PER_DESTINATION) {
                    throw new AwsException("MessageRejected",
                            "Recipient count (" + recipientCount + ") in a destination exceeds the maximum of "
                                    + MAX_RECIPIENTS_PER_DESTINATION + ".", 400);
                }
            }
        }

        if (request.templateName() != null) {
            SesTemplateService.requireSendTemplateName(request.templateName());
        }
        // The sender and return path are checked once for the whole call, then a stored template is
        // looked up, then the tenant associations, as on a single send (probe-confirmed). A paused
        // account is refused after the sender check (probe-confirmed); placing it ahead of the
        // template lookup is a choice. A paused configuration set is refused after the sender check
        // too (probe-confirmed); placing it ahead of the paused account, as on a single send, is a
        // choice.
        requireIdentityArns(List.of(
                new AuthorizationArn("From", request.sourceArn(), request.source()),
                new AuthorizationArn("Return Path", request.returnPathArn(), request.returnPath())),
                request.region());
        requireVerifiedSenders(List.of(
                new SendingAddress(request.source(), request.sourceArn()),
                new SendingAddress(request.returnPath(), request.returnPathArn())), request.region());
        configSetService.requireSendingNotPaused(request.configurationSetName(), request.region());
        accountService.requireAccountSendingEnabled(request.region());
        EmailContent.InlineTemplate template = switch (request.defaultContent()) {
            case EmailContent.Template stored -> templateService.inline(stored, request.region());
            case EmailContent.InlineTemplate inline -> inline;
        };
        requireTenantAssociations(tenant, request.source(),
                resolveDefaultConfigurationSet(request.configurationSetName(), request.source(),
                        SenderArns.of(request.sourceArn(), null, SesRawMessage.Headers.empty()), request.region()),
                request.templateName(), request.region());
        List<BulkEmailEntryResult> results = new ArrayList<>(request.entries().size());
        for (BulkEmailEntry entry : request.entries()) {
            try {
                // An address syntax error wins over the entry's other failures (probe-confirmed on v1).
                SesAddressSyntax.requireBulkDestination(entry, request.replyToAddresses());
                if (entry.rejection() != null) {
                    throw new AwsException("InvalidParameterValue", entry.rejection(), 400);
                }
                if (request.recipientLimitPerEntry() && recipientCount(entry) > MAX_RECIPIENTS_PER_DESTINATION) {
                    throw new AwsException("InvalidParameterValue",
                            "Recipient count exceeds " + MAX_RECIPIENTS_PER_DESTINATION + ".", 400);
                }
                // An entry with no recipient beside entries with one fails on its own (probe-confirmed
                // on v1 and v2).
                if (!anyBulkRecipient(List.of(entry))) {
                    throw new AwsException("InvalidParameterValue", "Missing required header 'To'.", 400);
                }
                JsonNode merged = mergeTemplateData(template.templateData(), entry.replacementTemplateData());
                List<MessageTag> mergedTags = mergeEmailTags(request.defaultEmailTags(), entry.replacementEmailTags());
                List<MessageHeader> mergedHeaders = mergeHeaders(template.headers(), entry.replacementHeaders());
                EmailContent.Simple rendered = SesTemplateService.render(new EmailContent.InlineTemplate(
                        template.subject(), template.textPart(), template.htmlPart(), merged, mergedHeaders));
                // SendBulkEmail has no ListManagementOptions field, so only the ContactListOptions of
                // the configuration set can put a bulk send under list management.
                SendEmailRequest entryRequest = SendEmailRequest.builder()
                        .source(request.source())
                        .sourceArn(request.sourceArn())
                        .toAddresses(entry.toAddresses())
                        .ccAddresses(entry.ccAddresses())
                        .bccAddresses(entry.bccAddresses())
                        .replyToAddresses(request.replyToAddresses())
                        .returnPath(request.returnPath())
                        .configurationSetName(request.configurationSetName())
                        .emailTags(mergedTags)
                        .tenantName(request.tenantName())
                        .region(request.region())
                        .content(rendered)
                        .build();
                // SesAddressLength is not applied to entries: an over-long bulk destination did not
                // fail the length check ahead of sender verification (probe-confirmed; the
                // verified-sender case is unprobed). The bulk sender and return path were checked
                // above, their syntax by requireBulkAddress and their verification once for the call.
                String messageId = sendSimpleEmail(entryRequest, rendered, validateEnvelope(entryRequest));
                results.add(BulkEmailEntryResult.success(messageId));
            } catch (AwsException e) {
                results.add(BulkEmailEntryResult.failure(
                        mapErrorCodeToBulkStatus(e.getErrorCode()), e.getMessage()));
            } catch (Exception e) {
                results.add(BulkEmailEntryResult.failure(BulkEmailEntryResult.Status.FAILED, e.getMessage()));
            }
        }
        return results;
    }

    // When no entry names a recipient, SES answers every entry the same, whatever its lists hold
    // (probe-confirmed for null elements, empty lists and an empty Destination). No sender is
    // checked then, so a paused account is still refused (unprobed).
    private List<BulkEmailEntryResult> emptyDestinationResults(SendBulkEmailRequest request) {
        accountService.requireAccountSendingEnabled(request.region());
        return request.entries().stream()
                .map(entry -> BulkEmailEntryResult.failure(BulkEmailEntryResult.Status.INVALID_PARAMETER,
                        "Destination cannot be empty"))
                .toList();
    }

    private static boolean anyBulkRecipient(List<BulkEmailEntry> entries) {
        return entries.stream()
                .flatMap(entry -> Stream.of(entry.toAddresses(), entry.ccAddresses(), entry.bccAddresses()))
                .filter(Objects::nonNull)
                .flatMap(List::stream)
                .anyMatch(Objects::nonNull);
    }

    private static List<String> headerText(List<MessageHeader> headers) {
        if (headers == null) {
            return List.of();
        }
        List<String> texts = new ArrayList<>(headers.size() * 2);
        for (MessageHeader header : headers) {
            texts.add(header.name());
            texts.add(header.value());
        }
        return texts;
    }

    // Tags read off the raw message's own header are scanned content; only the request's tags,
    // which the controller validated, are published for a rejected message.
    private static List<MessageTag> requestTags(List<MessageTag> emailTags) {
        return emailTags == null ? List.of() : emailTags;
    }

    private static int recipientCount(BulkEmailEntry entry) {
        return sizeOf(entry.toAddresses()) + sizeOf(entry.ccAddresses()) + sizeOf(entry.bccAddresses());
    }

    private static int sizeOf(List<?> list) {
        return list == null ? 0 : list.size();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    static BulkEmailEntryResult.Status mapErrorCodeToBulkStatus(String errorCode) {
        if ("InvalidParameterValue".equals(errorCode)
                || "MissingRenderingAttribute".equals(errorCode)
                || "InvalidRenderingParameter".equals(errorCode)) {
            return BulkEmailEntryResult.Status.INVALID_PARAMETER;
        }
        return BulkEmailEntryResult.Status.FAILED;
    }

    static List<MessageHeader> mergeHeaders(List<MessageHeader> defaults, List<MessageHeader> replacement) {
        boolean hasDefault = defaults != null && !defaults.isEmpty();
        boolean hasReplacement = replacement != null && !replacement.isEmpty();
        if (!hasDefault && !hasReplacement) {
            return List.of();
        }
        // RFC 5322 header field names are case-insensitive, so the merge key is the
        // lowercased name. The header itself is stored verbatim, so the replacement's
        // original casing wins when it overrides a default.
        LinkedHashMap<String, MessageHeader> byLowerName = new LinkedHashMap<>();
        if (hasDefault) {
            for (MessageHeader h : defaults) {
                if (h != null && h.name() != null && !h.name().isBlank()) {
                    byLowerName.put(h.name().toLowerCase(Locale.ROOT), h);
                }
            }
        }
        if (hasReplacement) {
            for (MessageHeader h : replacement) {
                if (h != null && h.name() != null && !h.name().isBlank()) {
                    byLowerName.put(h.name().toLowerCase(Locale.ROOT), h);
                }
            }
        }
        return new ArrayList<>(byLowerName.values());
    }

    static List<MessageTag> mergeEmailTags(List<MessageTag> defaults, List<MessageTag> replacement) {
        boolean hasDefault = defaults != null && !defaults.isEmpty();
        boolean hasReplacement = replacement != null && !replacement.isEmpty();
        if (!hasDefault && !hasReplacement) {
            return List.of();
        }
        LinkedHashMap<String, MessageTag> byName = new LinkedHashMap<>();
        if (hasDefault) {
            for (MessageTag t : defaults) {
                if (t != null && t.name() != null && !t.name().isBlank()) {
                    byName.put(t.name(), t);
                }
            }
        }
        if (hasReplacement) {
            for (MessageTag t : replacement) {
                if (t != null && t.name() != null && !t.name().isBlank()) {
                    byName.put(t.name(), t);
                }
            }
        }
        return new ArrayList<>(byName.values());
    }

    static JsonNode mergeTemplateData(JsonNode defaults, JsonNode replacement) {
        boolean hasDefault = defaults != null && defaults.isObject();
        boolean hasReplacement = replacement != null && replacement.isObject();
        if (!hasDefault && !hasReplacement) {
            return null;
        }
        if (!hasReplacement) {
            return defaults;
        }
        if (!hasDefault) {
            return replacement;
        }
        if (replacement.isEmpty()) {
            return defaults;
        }
        if (defaults.isEmpty()) {
            return replacement;
        }
        ObjectNode merged = ((ObjectNode) defaults).deepCopy();
        replacement.properties().iterator().forEachRemaining(e -> merged.set(e.getKey(), e.getValue()));
        return merged;
    }
}
