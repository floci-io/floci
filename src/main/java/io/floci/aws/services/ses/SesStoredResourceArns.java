package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks SES of the resources a request names: the tags it keeps on an identity, a configuration set, a
 * template, a contact list, a custom verification email template, a dedicated IP pool, a tenant or a multi-region
 * endpoint, which the request-resources table's resource-tag keys for those types take as their values
 * ({@code aws:ResourceTag/<key>}), and the configuration set a send naming none uses.
 */
@ApplicationScoped
public class SesStoredResourceArns implements StoredResourceArns {

    private final SesService ses;

    @Inject
    public SesStoredResourceArns(SesService ses) {
        this.ses = ses;
    }

    @Override
    public String namespace() {
        return "ses";
    }

    /**
     * The caller's tenant a request names by its name alone, whose ARN ends in the id SES minted for it
     * ({@code tenant/<name>/<id>}); any other resource a request names by the name its ARN ends in, so nothing to find.
     */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return "tenant".equals(type) && names.size() == 1 ? ses.tenantArn(names.getFirst(), region) : Optional.empty();
    }

    /**
     * What the identity a send from the address {@code value} uses records in {@code described}: its default
     * {@code ConfigurationSetName}, as botocore names that member of GetEmailIdentity's answer, which names the
     * configuration set a send naming none uses ({@link SesService#defaultConfigurationSetArn}); none for a send whose
     * raw message names a set of its own, which the send uses instead, or a delegate sender's send, under another
     * account's identity its sending-authorization ARN names (a v2 body's {@code FromEmailAddressIdentityArn}, a v1
     * form's {@code SourceArn} or {@code FromArn}, or the raw message's headers standing in for them), to which SES
     * applies no default. None for another member.
     */
    @Override
    public Optional<String> describedByKey(String key, String value, String described, SentRequest request,
                                           String region) {
        if (!"ConfigurationSetName".equals(described)) {
            return Optional.empty();
        }
        if (request.body() != null) {
            String identityArn = SesV2Json.fromIdentityArn(request.body());
            return ses.defaultConfigurationSetArn(value, identityArn, identityArn,
                    SesV2Json.rawMessageData(request.body()), region);
        }
        Map<String, String> form = request.form();
        return ses.defaultConfigurationSetArn(value, form.get("SourceArn"), form.get("FromArn"),
                form.get("RawMessage.Data"), region);
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "ses")) {
            return Map.of();
        }
        return StoredResourceArns.withEmptyValues(ses.storedTags(arn));
    }
}
