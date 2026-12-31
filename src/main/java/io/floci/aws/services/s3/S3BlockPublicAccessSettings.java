package io.floci.aws.services.s3;

import io.floci.aws.core.common.XmlParser;

import java.util.List;
import java.util.Set;

/**
 * The four S3 Block Public Access flags, read back from a stored
 * {@code PublicAccessBlockConfiguration} document.
 *
 * <p>The flags are independent and split into two kinds. {@code BlockPublicAcls} and
 * {@code BlockPublicPolicy} reject the write that would introduce public access, so they are
 * evaluated when a policy or ACL is submitted and apply whoever the caller is.
 * {@code IgnorePublicAcls} and {@code RestrictPublicBuckets} suppress access that an existing
 * public ACL or policy would otherwise grant, so they are evaluated during authorization.
 *
 * <p>AWS evaluates a bucket's configuration together with the bucket owner account's
 * configuration and applies the most restrictive combination, which for four independent
 * booleans is a per-flag OR.
 */
record S3BlockPublicAccessSettings(
        boolean blockPublicAcls,
        boolean ignorePublicAcls,
        boolean blockPublicPolicy,
        boolean restrictPublicBuckets) {

    static final S3BlockPublicAccessSettings NONE =
            new S3BlockPublicAccessSettings(false, false, false, false);

    private static final List<String> FLAGS = List.of("BlockPublicAcls", "IgnorePublicAcls", "BlockPublicPolicy",
            "RestrictPublicBuckets");
    /** The values of an XML Schema boolean, the type botocore gives each flag. */
    private static final Set<String> XML_BOOLEANS = Set.of("true", "false", "1", "0");

    static S3BlockPublicAccessSettings parse(String configurationXml) {
        if (configurationXml == null || configurationXml.isBlank()) {
            return NONE;
        }
        return new S3BlockPublicAccessSettings(
                flag(configurationXml, "BlockPublicAcls"),
                flag(configurationXml, "IgnorePublicAcls"),
                flag(configurationXml, "BlockPublicPolicy"),
                flag(configurationXml, "RestrictPublicBuckets"));
    }

    /** The per-flag OR that AWS describes as "the most restrictive combination". */
    S3BlockPublicAccessSettings mostRestrictive(S3BlockPublicAccessSettings other) {
        if (other == null) {
            return this;
        }
        return new S3BlockPublicAccessSettings(
                blockPublicAcls || other.blockPublicAcls,
                ignorePublicAcls || other.ignorePublicAcls,
                blockPublicPolicy || other.blockPublicPolicy,
                restrictPublicBuckets || other.restrictPublicBuckets);
    }

    boolean blocksAnything() {
        return blockPublicAcls || ignorePublicAcls || blockPublicPolicy || restrictPublicBuckets;
    }

    /** Whether the flag botocore names {@code setting} is on; false for a name that is none of the four. */
    boolean isOn(String setting) {
        int at = FLAGS.indexOf(setting);
        return at >= 0 && List.of(blockPublicAcls, ignorePublicAcls, blockPublicPolicy, restrictPublicBuckets).get(at);
    }

    /**
     * Whether each flag {@code configurationXml} sets holds an XML Schema boolean, S3 refusing a document that does not
     * "validate against our published schema"; a flag holding elements of its own holds none.
     */
    static boolean flagsAreBooleans(String configurationXml) {
        return configurationXml == null || FLAGS.stream().allMatch(name -> {
            XmlParser.XmlElement flag = XmlParser.extractElementTree(configurationXml, name);
            return flag == null || flag.children().isEmpty() && XML_BOOLEANS.contains(flag.text());
        });
    }

    private static boolean flag(String configurationXml, String elementName) {
        String value = XmlParser.extractFirst(configurationXml, elementName, "false").strip();
        return "1".equals(value) || Boolean.parseBoolean(value);
    }
}
