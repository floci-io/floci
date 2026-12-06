package io.floci.aws.services.amazonmq;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Amazon MQ of the resources a request names: the broker a request names by its id alone, the one
 * variable of its ARN the request-resources table fills, as its ARN also carries the name {@code CreateBroker} gave it
 * ({@code broker:<name>:<id>}), and the tags it keeps on a broker, which the table's resource-tag keys for the type
 * take as their values ({@code aws:ResourceTag/<key>}).
 */
@ApplicationScoped
public class AmazonMqStoredResourceArns implements StoredResourceArns {

    private final AmazonMqService mq;

    @Inject
    public AmazonMqStoredResourceArns(AmazonMqService mq) {
        this.mq = mq;
    }

    @Override
    public String namespace() {
        return "mq";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return "brokers".equals(type) && names.size() == 1 ? mq.brokerArn(region, names.getFirst()) : Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(mq.storedTags(arn));
    }
}
