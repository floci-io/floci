package io.floci.aws.services.autoscaling;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elbv2.ElbV2Service;

import static org.mockito.Mockito.mock;

/** Reconcilers for tests that look at neither Classic Load Balancers, launch commands nor topic messages. */
final class AutoScalingReconcilers {

    private AutoScalingReconcilers() {
    }

    static AutoScalingReconciler create(AutoScalingService groups, Ec2Service ec2, ElbV2Service elb) {
        return new AutoScalingReconciler(groups, ec2, elb, null, null, mock(AutoScalingNotifications.class));
    }
}
