package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import tools.jackson.databind.JsonNode;

import java.util.List;

/**
 * Exceptions shared by extracted CloudFormation resource provisioners.
 */
public final class CfnExceptions {

    private CfnExceptions() {
    }

    /**
     * Thrown when an update requires replacing a custom-named resource that kept its name.
     */
    public static AwsException customNamedReplacement(String name) {
        return new AwsException("ValidationError",
                "CloudFormation cannot update a stack when a custom-named resource requires replacing. "
                        + "Rename " + name + " and update the stack again.", 400);
    }

    /**
     * Thrown when a create meets an entity that already holds the resource's identifier, as a resource handler fails
     * such a create with {@code AlreadyExists}.
     */
    public static AwsException alreadyExists(String resourceType, String identifier) {
        return new AwsException("AlreadyExists", "Resource of type '" + resourceType + "' with identifier '"
                + identifier + "' already exists.", 400);
    }

    /**
     * Thrown when the service does not find what a resource handler asked it for. {@code identifier} is null when the
     * resource has none yet, which AWS then writes out.
     */
    public static AwsException notFound(String resourceType, String identifier) {
        return new AwsException("NotFound", "Resource of type '" + resourceType + "' with identifier '"
                + identifier + "' was not found.", 404);
    }

    /**
     * Refuses the first of {@code readOnly}, the schema's {@code readOnlyProperties}, that {@code template} sets: a
     * read-only property can be returned by a read "but can't be set by the user".
     */
    public static void refuseReadOnly(JsonNode template, List<String> readOnly) {
        for (String name : readOnly) {
            if (template.has(name)) {
                throw new AwsException("InvalidRequest",
                        name + " is a ReadOnly property which cannot be specified in the template", 400);
            }
        }
    }
}
