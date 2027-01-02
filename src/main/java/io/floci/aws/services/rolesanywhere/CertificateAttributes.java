package io.floci.aws.services.rolesanywhere;

import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.rolesanywhere.model.AttributeMapping;
import io.floci.aws.services.rolesanywhere.model.MappingRule;
import org.jboss.logging.Logger;

import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import javax.security.auth.x500.X500Principal;
import java.math.BigInteger;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What IAM Roles Anywhere reads off an authenticating certificate for the session it opens, as the generated
 * {@code roleSessions} gives it from the IAM Roles Anywhere User Guide: the source identity ("Sessions issued by IAM
 * Roles Anywhere have the source identity set to the common name(s) (CN) of the subject(s)") and the principal tags a
 * profile's mapping rules select ("IAM Roles Anywhere extracts values from the subject, issuer, and Subject Alternative
 * Name (SAN) fields of the authenticating certificate").
 *
 * <p>A distinguished name's RDNs are read as the JDK writes them in RFC 2253 form, in the certificate's order, each by
 * the short name RFC 4514 recognizes for its type; one the JDK writes by its OID has no such name, and maps to no tag
 * ("{@code *} means all recognizable RDNs"). Several values of one RDN are joined in the certificate's order. A SAN
 * value is the first of the GeneralName tag the generated table gives its type code.
 */
final class CertificateAttributes {

    private static final Logger LOG = Logger.getLogger(CertificateAttributes.class);

    private CertificateAttributes() {
    }

    /**
     * Why the source identity rules take nothing from {@code certificate}'s subject, its RDN of a rule longer than
     * they take; null when they do.
     */
    static String unsupportedName(X509Certificate certificate, IamAuthorizedActions.SourceIdentity given) {
        for (IamAuthorizedActions.SourceIdentityRule rule : given.rules()) {
            Optional<String> value = rule.serialNumber() == null ? subjectValue(certificate, rule.rdn(), given)
                    : Optional.empty();
            if (value.isPresent() && value.get().length() > given.refusedAbove()) {
                return "its subject's " + rule.rdn() + " is " + value.get().length() + " characters long, over the "
                        + given.refusedAbove() + " the source identity takes";
            }
        }
        return null;
    }

    /**
     * The source identity {@code certificate} sets: the first rule that holds for the subject's RDN, its value's
     * length within the rule's, or, where the subject has no value of it, the serial number as the rule writes it;
     * null where no rule holds, as for a name {@link #unsupportedName} refuses.
     */
    static String sourceIdentity(X509Certificate certificate, IamAuthorizedActions.SourceIdentity given) {
        for (IamAuthorizedActions.SourceIdentityRule rule : given.rules()) {
            if (rule.serialNumber() != null) {
                continue;
            }
            Optional<String> value = subjectValue(certificate, rule.rdn(), given);
            if (value.isEmpty()) {
                return given.rules().stream().filter(serial -> serial.serialNumber() != null).findFirst()
                        .map(serial -> serial.prefix() + written(certificate.getSerialNumber(), serial.serialNumber()))
                        .orElse(null);
            }
            int length = value.get().length();
            if (length >= rule.minLength() && length <= rule.maxLength()) {
                return rule.prefix() + value.get();
            }
        }
        return null;
    }

    /** The values of the subject's RDN {@code rdn}, joined as the source identity joins them; empty where none. */
    private static Optional<String> subjectValue(X509Certificate certificate, String rdn,
                                                 IamAuthorizedActions.SourceIdentity given) {
        return values(certificate.getSubjectX500Principal()).entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(rdn))
                .map(entry -> String.join(given.separator(), entry.getValue()))
                .findFirst();
    }

    private static String written(BigInteger serialNumber, IamAuthorizedActions.SerialNumberWriting writing) {
        String digits = serialNumber.toString(writing.radix());
        int padded = (digits.length() + writing.padMultiple() - 1) / writing.padMultiple() * writing.padMultiple();
        return writing.pad().repeat(padded - digits.length()) + digits;
    }

    /**
     * The principal tags {@code mappings} select from {@code certificate}, each by its key (the field, then what it
     * maps), in the order of the mapping rules.
     */
    static Map<String, String> principalTags(X509Certificate certificate, List<AttributeMapping> mappings,
                                             IamAuthorizedActions.RoleSession session) {
        IamAuthorizedActions.PrincipalTags format = session.principalTags();
        Map<String, String> tags = new LinkedHashMap<>();
        for (AttributeMapping mapping : mappings) {
            IamAuthorizedActions.CertificateField field = session.fields().get(mapping.getCertificateField());
            if (field == null) {
                continue;
            }
            Set<String> specifiers = mapping.getMappingRules().stream().map(MappingRule::getSpecifier)
                    .collect(Collectors.toSet());
            String key = mapping.getCertificateField() + format.join();
            if (field.first()) {
                sanTags(certificate, specifiers, format).forEach((name, value) -> tags.put(key + name, value));
            } else {
                X500Principal name = name(certificate, field.part());
                if (name != null) {
                    rdnTags(name, specifiers, "", format).forEach((rdn, value) -> tags.put(key + rdn, value));
                }
            }
        }
        return tags;
    }

    /**
     * The distinguished name a field maps, by the part of the certificate the guide names: RFC 5280's subject and
     * issuer, as the JDK reads them; null for a part that is no distinguished name.
     */
    private static X500Principal name(X509Certificate certificate, String part) {
        return switch (part) {
            case "Subject" -> certificate.getSubjectX500Principal();
            case "Issuer" -> certificate.getIssuerX500Principal();
            default -> null;
        };
    }

    /**
     * The tags of a distinguished name's RDNs the specifiers select, each RDN by {@code lead} and its short name: all
     * of them where a specifier is {@code lead} and the guide's specifier of every RDN, else those named.
     */
    private static Map<String, String> rdnTags(X500Principal name, Set<String> specifiers, String lead,
                                               IamAuthorizedActions.PrincipalTags format) {
        boolean all = specifiers.contains(lead + format.all());
        Map<String, String> tags = new LinkedHashMap<>();
        values(name).forEach((rdn, values) -> {
            if (all || specifiers.contains(lead + rdn)) {
                tags.put(lead + rdn, String.join(format.separator(), values));
            }
        });
        return tags;
    }

    /** The tags of the first SAN value of each type code the specifiers select. */
    private static Map<String, String> sanTags(X509Certificate certificate, Set<String> specifiers,
                                               IamAuthorizedActions.PrincipalTags format) {
        Collection<List<?>> names;
        try {
            names = certificate.getSubjectAlternativeNames();
        } catch (CertificateParsingException e) {
            LOG.debugv("Reading no SAN of a certificate whose extension does not parse: {0}", e.getMessage());
            return Map.of();
        }
        Map<String, String> tags = new LinkedHashMap<>();
        for (IamAuthorizedActions.SanType type : format.sanTypes()) {
            Optional<String> first = names == null ? Optional.empty() : names.stream()
                    .filter(entry -> entry.size() == 2 && entry.get(0) instanceof Integer tag
                            && tag == type.generalName() && entry.get(1) instanceof String)
                    .map(entry -> (String) entry.get(1))
                    .findFirst();
            if (first.isEmpty()) {
                continue;
            }
            if (!type.parsed()) {
                if (specifiers.contains(type.code())) {
                    tags.put(type.code(), first.get());
                }
            } else {
                try {
                    tags.putAll(rdnTags(new X500Principal(first.get()), specifiers, type.code() + format.join(),
                            format));
                } catch (IllegalArgumentException e) {
                    LOG.debugv("Reading no RDN of a SAN directory name that does not parse: {0}", e.getMessage());
                }
            }
        }
        return tags;
    }

    /**
     * The values of each RDN of {@code name} the JDK writes by a short name, in the certificate's order, each RDN's
     * values in theirs.
     */
    private static Map<String, List<String>> values(X500Principal name) {
        Map<String, List<String>> values = new LinkedHashMap<>();
        try {
            for (Rdn rdn : new LdapName(name.getName(X500Principal.RFC2253)).getRdns()) {
                NamingEnumeration<? extends Attribute> attributes = rdn.toAttributes().getAll();
                while (attributes.hasMore()) {
                    Attribute attribute = attributes.next();
                    if (attribute.getID().isEmpty() || !Character.isLetter(attribute.getID().charAt(0))) {
                        continue;
                    }
                    NamingEnumeration<?> held = attribute.getAll();
                    while (held.hasMore()) {
                        if (held.next() instanceof String value) {
                            values.computeIfAbsent(attribute.getID(), id -> new ArrayList<>()).add(value);
                        }
                    }
                }
            }
        } catch (NamingException e) {
            LOG.debugv("Reading no further RDN of a name the JDK writes unparseably: {0}", e.getMessage());
        }
        return values;
    }
}
