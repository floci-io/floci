package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import static io.floci.aws.services.cloudformation.provisioners.IotCfnProvisionerTestSupport.ctx;
import static io.floci.aws.services.cloudformation.provisioners.IotCfnProvisionerTestSupport.resource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class IamServiceLinkedRoleCfnProvisionerTest {

    private final IamService iam = mock(IamService.class);
    private final IamServiceLinkedRoleCfnProvisioner provisioner = new IamServiceLinkedRoleCfnProvisioner(iam);
    private final StackResource scaling = resource("AWS::IAM::ServiceLinkedRole", "Scaling");
    private final JsonNode props = JacksonConfig.jsonMapper().createObjectNode()
            .put("AWSServiceName", "autoscaling.amazonaws.com");

    @Test
    void publishesTheNameAssignedByIamWithoutASuffix() {
        IamRole role = new IamRole();
        role.setRoleName("AWSServiceRoleForAutoScaling");
        when(iam.createServiceLinkedRole("autoscaling.amazonaws.com", null, null)).thenReturn(role);

        provisioner.provision(scaling, props, ctx());

        assertEquals(role.getRoleName(), scaling.getPhysicalId());
        assertEquals(role.getRoleName(), scaling.getAttributes().get("RoleName"));
    }

    @Test
    void removingTheDescriptionClearsItOnTheSameRole() {
        IamRole role = new IamRole();
        role.setRoleName("AWSServiceRoleForAutoScaling");
        role.setRoleId("original-id");
        role.setDescription("old");
        when(iam.createServiceLinkedRole("autoscaling.amazonaws.com", null, "old")).thenReturn(role);
        when(iam.getRole(role.getRoleName())).thenReturn(role);
        JsonNode prior = JacksonConfig.jsonMapper().createObjectNode()
                .put("AWSServiceName", "autoscaling.amazonaws.com").put("Description", "old");

        provisioner.provision(scaling, prior, ctx());
        provisioner.provision(scaling, props, ctx(role.getRoleName(), prior));

        assertEquals(role.getRoleName(), scaling.getPhysicalId());
        verify(iam).updateRole(role.getRoleName(), "", 0, role.getRoleId());
    }
}
