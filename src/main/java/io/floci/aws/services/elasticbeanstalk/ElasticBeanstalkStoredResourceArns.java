package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Elastic Beanstalk of the resources a request names: the environment a request names by its name
 * alone, its application left open in the ARN the table renders, whose stored ARN carries its application's name, and
 * the tags Elastic Beanstalk keeps on an application, an application version or an environment, the types the Service
 * Reference gives {@code aws:ResourceTag/<key>}.
 */
@ApplicationScoped
public class ElasticBeanstalkStoredResourceArns implements StoredResourceArns {

    private final ElasticBeanstalkService service;

    @Inject
    public ElasticBeanstalkStoredResourceArns(ElasticBeanstalkService service) {
        this.service = service;
    }

    @Override
    public String namespace() {
        return "elasticbeanstalk";
    }

    /**
     * None: the one value a request fills may be an environment's name or, when the environment's is left out, its
     * application's, so an environment named by its name alone is read from the ARN ({@link #resolveStoredArn}).
     */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /** The environment an ARN names by its name alone, its application open. */
    @Override
    public Optional<String> resolveStoredArn(String arn) {
        return service.storedEnvironmentArn(arn);
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(service.storedTags(arn));
    }
}
