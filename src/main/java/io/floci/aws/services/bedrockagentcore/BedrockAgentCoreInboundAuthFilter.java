package io.floci.aws.services.bedrockagentcore;

import io.floci.aws.core.common.AccountContextFilter;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.ResteasyRequests;
import io.floci.aws.core.common.auth.BearerTokens;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreControlService;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreHarnessRegistry;
import jakarta.annotation.Priority;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.Provider;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads an AgentCore invocation that carries a bearer token as the inbound auth of the runtime or harness it names,
 * when that target takes JWT bearer tokens ({@code customJWTAuthorizer}): the developer guide's "An AgentCore Runtime
 * can support either IAM SigV4 or JWT Bearer Token based inbound auth, but not both simultaneously", and a harness is
 * invoked "with a Bearer token instead of SigV4 credentials". Such a call carries no AWS credential, so it runs as the
 * account and in the Region the target's ARN names ({@link AccountContextFilter#PINNED_ACCOUNT_PROPERTY}), and IAM
 * enforcement leaves it to the target. Floci does not validate the token against the authorizer's discovery URL. A
 * bearer token on a target that takes SigV4 is left as it is, for enforcement to refuse.
 */
@Provider
@PreMatching
@Priority(5000)
public class BedrockAgentCoreInboundAuthFilter implements ContainerRequestFilter {

    private static final Pattern RUNTIME_INVOCATION = Pattern.compile("/runtimes/(.+)/invocations");
    private static final String HARNESS_INVOCATION = "/harnesses/invoke";

    // A @PreMatching filter is wired into the request pipeline at build time, so the services it reads are resolved
    // per bearer request rather than held, which would place them in the native-image build heap.
    private final Instance<BedrockAgentCoreControlService> runtimes;
    private final Instance<BedrockAgentCoreHarnessRegistry> harnesses;

    @Inject
    public BedrockAgentCoreInboundAuthFilter(Instance<BedrockAgentCoreControlService> runtimes,
                                             Instance<BedrockAgentCoreHarnessRegistry> harnesses) {
        this.runtimes = runtimes;
        this.harnesses = harnesses;
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        if (!"POST".equals(ctx.getMethod()) || !BearerTokens.isBearerToken(ctx.getHeaderString("Authorization"))) {
            return;
        }
        String path = ctx.getUriInfo().getPath();
        String normalizedPath = path.startsWith("/") ? path : "/" + path;
        MultivaluedMap<String, String> query = ResteasyRequests.queryParameters(ctx);
        Matcher runtime = RUNTIME_INVOCATION.matcher(normalizedPath);
        String arn;
        boolean takesJwt;
        if (runtime.matches()) {
            arn = runtime.group(1);
            takesJwt = runtimes.get().takesJwtBearerToken(arn, query.getFirst("qualifier"));
        } else if (HARNESS_INVOCATION.equals(normalizedPath)) {
            arn = query.getFirst("harnessArn");
            takesJwt = arn != null && harnesses.get().takesJwtBearerToken(arn, query.getFirst("qualifier"));
        } else {
            return;
        }
        if (takesJwt) {
            AwsArnUtils.Arn target = AwsArnUtils.parse(arn);
            ctx.setProperty(AccountContextFilter.PINNED_ACCOUNT_PROPERTY, target.accountId());
            ctx.setProperty(AccountContextFilter.PINNED_REGION_PROPERTY, target.region());
        }
    }
}
