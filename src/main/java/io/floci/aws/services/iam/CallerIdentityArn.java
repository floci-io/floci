package io.floci.aws.services.iam;

import io.floci.aws.core.common.RegionResolver;

/** The ARN a request's credentials act as, the one {@code GetCallerIdentity} reports for them. */
public final class CallerIdentityArn {

    private CallerIdentityArn() {
    }

    /**
     * The identity {@code accessKeyId} stands for, as {@link IamService#resolveCallerArn} reads it: an IAM user's ARN,
     * or a role session's {@code assumed-role} ARN. A key no IAM identity holds, the emulator's default test
     * credentials among them, acts as the root of {@code accountId}, in the request's partition.
     */
    public static String of(IamService iamService, RegionResolver regionResolver, String accessKeyId,
                            String accountId) {
        return iamService.resolveCallerArn(accessKeyId)
                .orElseGet(() -> regionResolver.buildGlobalArn("iam", accountId, "root"));
    }
}
