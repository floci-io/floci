package io.floci.aws.services.rolesanywhere;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ClosedAccountLookup;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.ServiceRoleSessions;
import io.floci.aws.services.rolesanywhere.X509RequestSignature.SignedRequest;
import io.floci.aws.services.rolesanywhere.X509RequestSignature.Signer;
import io.floci.aws.services.rolesanywhere.model.Crl;
import io.floci.aws.services.rolesanywhere.model.Profile;
import io.floci.aws.services.rolesanywhere.model.Subject;
import io.floci.aws.services.rolesanywhere.model.TrustAnchor;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.security.cert.X509Certificate;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static io.floci.aws.services.rolesanywhere.RolesAnywhereErrors.denied;
import static io.floci.aws.services.rolesanywhere.RolesAnywhereErrors.notFound;
import static io.floci.aws.services.rolesanywhere.RolesAnywhereErrors.validation;

/**
 * IAM Roles Anywhere data plane: {@code CreateSession}, which exchanges a request signed with the key of an X.509
 * certificate for the credentials of a role session.
 *
 * <p>The request carries no AWS credentials, so its account and Region are those of the trust anchor it names, and
 * everything is read and written there. Nothing is decided on what the request says of itself before its signature and
 * its certificate's path to that trust anchor hold.
 */
@ApplicationScoped
public class RolesAnywhereSessionService {

    private static final Logger LOG = Logger.getLogger(RolesAnywhereSessionService.class);

    private static final String SERVICE_PRINCIPAL = ServicePrincipals.of(RolesAnywhereService.SERVICE);
    private static final String CERTIFICATE_BUNDLE = "CERTIFICATE_BUNDLE";
    /** The members of a CreateSession request the session takes its name and duration from. */
    private static final String ROLE_SESSION_NAME = "roleSessionName";
    private static final String DURATION_SECONDS = "durationSeconds";

    /**
     * The patterns the API Reference gives an ARN of a trust anchor (ImportCrl) and of a role (CreateProfile). It gives
     * none for a profile's, which is read like the trust anchor's.
     */
    private static final Map<String, Pattern> ARNS = Map.of(
            "trustAnchorArn", Pattern.compile("arn:aws(-[^:]+)?:rolesanywhere(:.*){2}" // partition-literal[arn-regex]: ImportCrl trustAnchorArn
                    + "(:trust-anchor.*|:alias/trust-anchor/.*)"),
            "roleArn", Pattern.compile("arn:aws(-[^:]+)?:iam(:.*){2}(:role.*)"), // partition-literal[arn-regex]: CreateProfile roleArns
            "profileArn", Pattern.compile("arn:aws(-[^:]+)?:rolesanywhere(:.*){2}" // partition-literal[arn-regex]: as trustAnchorArn
                    + "(:profile.*|:alias/profile/.*)"));

    private final RolesAnywhereService service;
    private final ServiceRoleSessions roleSessions;
    private final Predicate<String> closedAccounts;
    private final Clock clock;

    @Inject
    public RolesAnywhereSessionService(RolesAnywhereService service, ServiceRoleSessions roleSessions,
                                       Instance<ClosedAccountLookup> closedAccountLookup) {
        this(service, roleSessions,
                account -> closedAccountLookup.isResolvable() && closedAccountLookup.get().isClosed(account),
                Clock.systemUTC());
    }

    RolesAnywhereSessionService(RolesAnywhereService service, ServiceRoleSessions roleSessions,
                                Predicate<String> closedAccounts, Clock clock) {
        this.service = service;
        this.roleSessions = roleSessions;
        this.closedAccounts = closedAccounts;
        this.clock = clock;
    }

    /** What CreateSession answers: the role session and the subject the caller was recorded as. */
    record CreatedSession(ServiceRoleSessions.Session session, String subjectArn) {
    }

    /** The members of a CreateSession request; {@code durationSeconds} and {@code roleSessionName} may be null. */
    private record Members(String profileArn, String roleArn, String trustAnchorArn, Integer durationSeconds,
                           String roleSessionName, Map<String, String> instanceProperties) {
    }

    CreatedSession createSession(SignedRequest request, JsonNode body) {
        Signer signer = X509RequestSignature.verify(request, clock);
        Members members = members(request, body);
        AwsArnUtils.Arn anchorArn = AwsArnUtils.parseOrThrow(members.trustAnchorArn(),
                () -> SmithyValidationErrors.validationException(
                        notAnArn("trustAnchorArn", members.trustAnchorArn())));
        if (!anchorArn.region().equals(signer.region())) {
            throw denied("Credential should be scoped to the Region of the trust anchor.");
        }
        String account = anchorArn.accountId();
        if (closedAccounts.test(account)) {
            throw denied("The account of the trust anchor is closed.");
        }
        return RequestScopes.callAs(account, signer.region(), () -> createSession(signer, members, account));
    }

    private CreatedSession createSession(Signer signer, Members members, String account) {
        String region = signer.region();
        X509Certificate certificate = signer.certificate();
        TrustAnchor anchor = service.findTrustAnchor(members.trustAnchorArn(), region)
                .orElseThrow(() -> notFound("TrustAnchor not found"));
        if (!anchor.isEnabled()) {
            throw denied("The trust anchor is disabled.");
        }
        authenticate(signer, anchor);

        ServiceRoleSessions.Session session;
        try {
            session = openSession(certificate, members, anchor, account, region);
        } catch (AwsException e) {
            service.recordAuthentication(certificate, members.instanceProperties(), true, region);
            throw e;
        }
        Subject subject = service.recordAuthentication(certificate, members.instanceProperties(), false, region);
        return new CreatedSession(session, subject.getSubjectArn());
    }

    private void authenticate(Signer signer, TrustAnchor anchor) {
        if (!CERTIFICATE_BUNDLE.equals(anchor.getSource().getSourceType())) {
            LOG.infov("Refusing a CreateSession certificate: Floci holds no certificates for the source {0} of {1}",
                    anchor.getSource().getSourceType(), anchor.getTrustAnchorArn());
            throw denied("Untrusted signing certificate");
        }
        List<X509Certificate> path = CertificateTrust.authenticate(signer.certificate(), signer.chain(),
                anchor.getSource().getSourceData().getX509CertificateData(), clock.instant(),
                roleSession().sourceIdentity());
        for (Crl crl : service.enabledCrls(anchor.getTrustAnchorArn(), signer.region())) {
            CertificateTrust.requireNotRevoked(path, Base64.getDecoder().decode(crl.getCrlData()), crl.getCrlArn());
        }
    }

    /** The session the generated table gives the service principal: what its certificates are read for. */
    private static IamAuthorizedActions.RoleSession roleSession() {
        return IamAuthorizedActions.roleSession(SERVICE_PRINCIPAL).orElseThrow(() -> new IllegalStateException(
                "The generated table gives " + SERVICE_PRINCIPAL + " no session"));
    }

    private ServiceRoleSessions.Session openSession(X509Certificate certificate, Members members, TrustAnchor anchor,
                                                    String account, String region) {
        Profile profile = service.findProfile(members.profileArn(), region)
                .orElseThrow(() -> notFound("Profile not found"));
        if (!profile.isEnabled()) {
            throw denied("The profile is disabled.");
        }
        if (!profile.getRoleArns().contains(members.roleArn())) {
            throw denied("Requested Role isn't one of those listed in the Profile.");
        }
        int duration = members.durationSeconds() == null ? profile.getDurationSeconds()
                : Math.min(profile.getDurationSeconds(), members.durationSeconds());
        String sessionName = sessionName(certificate, members, profile);
        IamAuthorizedActions.RoleSession session = roleSession();
        Map<String, String> passed = new LinkedHashMap<>();
        passed.put(ROLE_SESSION_NAME, sessionName);
        passed.put(DURATION_SECONDS, Integer.toString(duration));
        try {
            return roleSessions.open(new ServiceRoleSessions.Request(members.roleArn(), sessionName, duration,
                    profile.getSessionPolicy(), profile.getManagedPolicyArns(), SERVICE_PRINCIPAL,
                    anchor.getTrustAnchorArn(), account, passed,
                    CertificateAttributes.sourceIdentity(certificate, session.sourceIdentity()),
                    CertificateAttributes.principalTags(certificate, profile.getAttributeMappings(), session)));
        } catch (ServiceRoleSessions.RefusedException e) {
            LOG.infov("Refusing a CreateSession for the role {0}: {1}",
                    SigV4RequestValidator.sanitizeForLog(members.roleArn()),
                    SigV4RequestValidator.sanitizeForLog(e.getMessage()));
            throw denied("Unable to assume role for " + members.roleArn());
        }
    }

    /** "The default role session name [...] is the serial number of the X.509 certificate", hex-encoded. */
    private static String sessionName(X509Certificate certificate, Members members, Profile profile) {
        if (members.roleSessionName() == null) {
            return certificate.getSerialNumber().toString(16);
        }
        if (!profile.isAcceptRoleSessionName()) {
            throw denied("The profile does not accept a role session name.");
        }
        return members.roleSessionName();
    }

    /** The request's members: the three ARNs from the query string or the JSON body, the others from the body. */
    private static Members members(SignedRequest request, JsonNode body) {
        if (!body.isObject()) {
            throw validation("Request body must be a JSON object");
        }
        Map<String, String> query = SigV4Canonicalization.queryParameters(request.rawQuery());
        List<String> violations = new ArrayList<>();
        String profileArn = arn("profileArn", query, body, violations);
        String roleArn = arn("roleArn", query, body, violations);
        String trustAnchorArn = arn("trustAnchorArn", query, body, violations);
        Integer durationSeconds = null;
        JsonNode duration = body.path(DURATION_SECONDS);
        if (!duration.isMissingNode() && !duration.isNull()) {
            if (!duration.isIntegralNumber() || !duration.canConvertToInt()) {
                throw validation(DURATION_SECONDS + " must be an integer");
            }
            durationSeconds = duration.asInt();
            String violation = RolesAnywhereService.durationViolation(durationSeconds);
            if (violation != null) {
                violations.add(violation);
            }
        }
        String roleSessionName = text(body, ROLE_SESSION_NAME);
        if (roleSessionName != null) {
            violations.addAll(ServiceRoleSessions.passedViolations(SERVICE_PRINCIPAL, ROLE_SESSION_NAME,
                    roleSessionName));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        return new Members(profileArn, roleArn, trustAnchorArn, durationSeconds, roleSessionName,
                instanceProperties(body.path("instanceProperties")));
    }

    private static Map<String, String> instanceProperties(JsonNode properties) {
        if (properties.isMissingNode() || properties.isNull()) {
            return Map.of();
        }
        if (!properties.isObject()) {
            throw validation("instanceProperties must be a map of strings");
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> property : properties.properties()) {
            if (!property.getValue().isString()) {
                throw validation("instanceProperties must be a map of strings");
            }
            values.put(property.getKey(), JsonNodes.asText(property.getValue()));
        }
        return values;
    }

    /** The string member {@code member} of the body; null when it is left out or null. */
    private static String text(JsonNode body, String member) {
        JsonNode value = body.path(member);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            throw validation(member + " must be a string");
        }
        return JsonNodes.asText(value);
    }

    private static String arn(String member, Map<String, String> query, JsonNode body, List<String> violations) {
        String value = query.containsKey(member) ? query.get(member) : text(body, member);
        if (value == null) {
            violations.add(SmithyValidationErrors.notNullWithoutValue(member));
        } else if (!ARNS.get(member).matcher(value).matches()) {
            violations.add(notAnArn(member, value));
        }
        return value;
    }

    private static String notAnArn(String member, String value) {
        return SmithyValidationErrors.pattern(member, value, ARNS.get(member).pattern());
    }
}
