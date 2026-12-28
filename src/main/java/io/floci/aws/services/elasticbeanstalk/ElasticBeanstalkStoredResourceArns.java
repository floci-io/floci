package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Elastic Beanstalk of the resources a request names: the environment a request names by its name
 * alone, its application left open in the ARN the table renders, whose stored ARN carries its application's name, the
 * one a request names by its id alone, and the tags Elastic Beanstalk keeps on an application, an application version
 * or an environment, the types the Service Reference gives {@code aws:ResourceTag/<key>}.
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

    /**
     * The environment a request names by its id alone, its name left out, the one member the table finds an
     * environment by; empty for another type or when no environment of the caller's has that id.
     */
    @Override
    public Optional<String> findByMembers(String type, List<String> members, List<String> names, String region) {
        if (!"environment".equals(type) || names.size() != 1) {
            return Optional.empty();
        }
        return service.storedEnvironmentArnById(region, names.getFirst());
    }

    /** The environment an ARN names by its name alone, its application open. */
    @Override
    public Optional<String> resolveStoredArn(String arn) {
        return service.storedEnvironmentArn(arn);
    }

    /**
     * Whether Elastic Beanstalk holds the application, version, template or environment of those names, which settles
     * an ARN whose names hold a {@code /}.
     */
    @Override
    public boolean holds(String type, Map<String, String> values) {
        return service.holds(type, values);
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(service.storedTags(arn));
    }
}
