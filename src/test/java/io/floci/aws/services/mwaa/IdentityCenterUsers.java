package io.floci.aws.services.mwaa;

import io.floci.aws.services.identitystore.IdentityStoreService;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Users, groups and Permission Sets in Floci's own IAM Identity Center, for environments to sign in with. */
record IdentityCenterUsers(SsoAdminService ssoAdmin, IdentityStoreService identityStore) {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** Creates a user and returns its ID. */
    String user(String name) {
        return identityStore.createUser(inStore().put("UserName", name)).userId();
    }

    /** Creates a group with the user in it and returns its ID. */
    String groupOf(String userId, String name) {
        String groupId = identityStore.createGroup(inStore().put("DisplayName", name)).groupId();
        ObjectNode membership = inStore().put("GroupId", groupId);
        membership.putObject("MemberId").put("UserId", userId);
        identityStore.createMembership(membership);
        return groupId;
    }

    /**
     * Creates a Permission Set, assigns it for the account and returns its ARN; {@code type} is {@code USER} or
     * {@code GROUP}.
     */
    String assign(String permissionSet, String session, String account, String principalId, String type) {
        ObjectNode request = MAPPER.createObjectNode().put("InstanceArn", ssoAdmin.getInstanceArn())
                .put("Name", permissionSet).put("SessionDuration", session);
        String arn = ssoAdmin.createPermissionSet(request).arn();
        ssoAdmin.createAssignment(MAPPER.createObjectNode().put("InstanceArn", ssoAdmin.getInstanceArn())
                .put("PermissionSetArn", arn)
                .put("TargetId", account).put("TargetType", "AWS_ACCOUNT")
                .put("PrincipalId", principalId).put("PrincipalType", type));
        return arn;
    }

    private ObjectNode inStore() {
        return MAPPER.createObjectNode().put("IdentityStoreId", ssoAdmin.getIdentityStoreId());
    }
}
