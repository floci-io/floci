package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.codebuild.CodeBuildService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.Set;

/**
 * Provisions {@code AWS::CodeBuild::SourceCredential}, the credential a GitHub project's webhook needs. {@code Ref} and
 * the {@code Arn} attribute are the credential's ARN. A new token is imported over the old one; a new
 * {@code ServerType} or {@code AuthType} makes another credential, and the old one is deleted once the update commits.
 */
@ApplicationScoped
public class CodeBuildSourceCredentialCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::CodeBuild::SourceCredential";

    private final CodeBuildService codeBuild;

    @Inject
    public CodeBuildSourceCredentialCfnProvisioner(CodeBuildService codeBuild) {
        this.codeBuild = codeBuild;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(resource);
        }
        String serverType = required(ctx, props, "ServerType");
        String authType = required(ctx, props, "AuthType");
        String token = required(ctx, props, "Token");
        // A stack takes over no credential that was imported outside it.
        boolean overwrites = codeBuild.listSourceCredentials(ctx.region()).stream()
                .anyMatch(credential -> credential.getArn().equals(resource.getPhysicalId())
                        && credential.getServerType().equals(serverType)
                        && credential.getAuthType().equals(authType));
        String arn = codeBuild.importSourceCredentials(ctx.region(), ctx.accountId(), token, serverType, authType,
                overwrites).getArn();
        resource.setPhysicalId(arn);
        resource.getAttributes().put("Arn", arn);
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    private static String required(ProvisionContext ctx, JsonNode props, String name) {
        return CfnPropertyTypes.requireText(name, ctx.resolveOptional(props, name));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("CodeBuild source credential", physicalId,
                () -> codeBuild.deleteSourceCredentials(region, physicalId), "ResourceNotFoundException");
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return ReplacementCleanup.rollback(resource, this::delete);
    }
}
