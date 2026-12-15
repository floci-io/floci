package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.InstanceProfile;
import io.floci.aws.services.iam.model.SessionCredential;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Owns credentials for the lifetime of each registered EC2 guest. */
final class Ec2InstanceCredentials {
    private static final String IDENTITY_ROLE_NAME = "aws:ec2-instance";

    private final IamService iam;
    private final SecureRandom random = new SecureRandom();
    private final Map<Instance, List<Issued>> sessions = new IdentityHashMap<>();
    private final Map<Instance, List<SessionCredential>> identitySessions = new IdentityHashMap<>();

    Ec2InstanceCredentials(IamService iam) {
        this.iam = iam;
    }

    synchronized void register(Instance instance) {
        sessions.computeIfAbsent(instance, ignored -> new ArrayList<>());
    }

    synchronized void unregister(Instance instance) {
        List<Issued> issued = sessions.remove(instance);
        if (issued != null) {
            issued.forEach(this::revoke);
        }
        List<SessionCredential> identities = identitySessions.remove(instance);
        if (identities != null) {
            identities.forEach(this::revoke);
        }
    }

    synchronized void clear() {
        sessions.values().forEach(issued -> issued.forEach(this::revoke));
        sessions.clear();
        identitySessions.values().forEach(identities -> identities.forEach(this::revoke));
        identitySessions.clear();
    }

    /**
     * Credentials of the instance identity role, which every registered instance has whether or not
     * it carries an instance profile. They are a session of the {@code aws:ec2-instance} role named
     * after the instance. No IAM role can carry that name, so no policy ever grants the session
     * anything: as on AWS, it only identifies the instance. Its user id is the principal id AWS
     * records for these credentials, {@code <account>:aws:ec2-instance:<instance-id>}.
     */
    synchronized Optional<SessionCredential> identity(Instance instance, String accountId, Instant now) {
        if (!sessions.containsKey(instance)) {
            return Optional.empty();
        }
        List<SessionCredential> history = identitySessions.computeIfAbsent(instance, ignored -> new ArrayList<>());
        history.removeIf(issued -> {
            boolean expired = !issued.getExpiration().isAfter(now);
            if (expired) {
                revoke(issued);
            }
            return expired;
        });
        if (!history.isEmpty() && history.getLast().getExpiration().isAfter(now.plusSeconds(300))) {
            return Optional.of(history.getLast());
        }
        String partition = AwsRegions.partitionFor(instance.getRegion());
        String roleArn = AwsArnUtils.Arn.global(partition, "iam", accountId, "role/" + IDENTITY_ROLE_NAME).toString();
        SessionCredential session = new SessionCredential(newAccessKey(), randomString(30), randomString(48),
                roleArn, now.plusSeconds(3600), null, accountId);
        session.setRoleSessionName(instance.getInstanceId());
        session.setEc2InstanceId(instance.getInstanceId());
        session.setAssumedRoleId(accountId + ":" + IDENTITY_ROLE_NAME + ":" + instance.getInstanceId());
        iam.registerEc2InstanceSession(session);
        history.add(session);
        return Optional.of(session);
    }

    synchronized Optional<IamRole> role(Instance instance) {
        return attachedProfile(instance).map(AttachedProfile::role);
    }

    synchronized Optional<InstanceProfile> profile(Instance instance) {
        return attachedProfile(instance).map(AttachedProfile::profile);
    }

    /** Whether IAM holds a profile at the instance's attached ARN, whether or not it carries a role. */
    synchronized boolean holdsProfile(Instance instance) {
        return heldProfile(instance.getIamInstanceProfileArn()).isPresent();
    }

    private Optional<AttachedProfile> attachedProfile(Instance instance) {
        String arn = instance.getIamInstanceProfileArn();
        if (!sessions.containsKey(instance)) {
            return Optional.empty();
        }
        return heldProfile(arn)
                .filter(profile -> profile.getRoleNames() != null && profile.getRoleNames().size() == 1)
                .flatMap(profile -> {
                    AwsArnUtils.Arn profileArn = AwsArnUtils.parse(arn);
                    return iam.findRole(profileArn.accountId(), profile.getRoleNames().getFirst())
                            .filter(role -> isRoleOf(role.getArn(), profileArn))
                            .map(role -> new AttachedProfile(profile, role));
                });
    }

    /** A role ARN in the profile's own partition and account. */
    private static boolean isRoleOf(String roleArn, AwsArnUtils.Arn profileArn) {
        if (!AwsArnUtils.isArn(roleArn)) {
            return false;
        }
        AwsArnUtils.Arn role = AwsArnUtils.parse(roleArn);
        return role.partition().equals(profileArn.partition()) && "iam".equals(role.service())
                && role.region().isEmpty() && role.accountId().equals(profileArn.accountId())
                && role.resource().startsWith("role/");
    }

    private Optional<InstanceProfile> heldProfile(String arn) {
        if (!AwsArnUtils.isArn(arn)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!"iam".equals(parsed.service()) || !parsed.region().isEmpty()
                || !parsed.accountId().matches("[0-9]{12}") || !parsed.resource().startsWith("instance-profile/")) {
            return Optional.empty();
        }
        return IamService.instanceProfileNamed(iam, parsed.accountId(), arn);
    }

    /**
     * The credentials of the instance's role, as the metadata service version {@code delivery}
     * hands them out. Each version has credentials of its own, which carry it: "API calls made with
     * EC2 Role credentials obtained from IMDSv1" are the ones a policy testing {@code ec2:RoleDelivery}
     * for 2.0 refuses
     * (https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/instance-metadata-transition-to-version-2.html),
     * so a session fetched with a token is never the one handed to a request without one.
     */
    synchronized Optional<SessionCredential> get(Instance instance, String roleName, RoleDelivery delivery,
                                                 Instant now) {
        List<Issued> history = sessions.get(instance);
        if (history == null) {
            return Optional.empty();
        }
        Optional<IamRole> resolved = role(instance);
        history.removeIf(issued -> {
            boolean obsolete = !issued.session().getExpiration().isAfter(now) || resolved.isEmpty()
                    || !Objects.equals(issued.roleId(), resolved.get().getRoleId())
                    || !Objects.equals(issued.session().getRoleArn(), resolved.get().getArn())
                    || !Objects.equals(issued.profileArn(), instance.getIamInstanceProfileArn());
            if (obsolete) {
                revoke(issued);
            }
            return obsolete;
        });
        if (resolved.isEmpty() || !resolved.get().getRoleName().equals(roleName)) {
            return Optional.empty();
        }
        for (int i = history.size() - 1; i >= 0; i--) {
            Issued issued = history.get(i);
            if (issued.delivery() == delivery) {
                if (issued.session().getExpiration().isAfter(now.plusSeconds(300))) {
                    return Optional.of(issued.session());
                }
                break;
            }
        }
        IamRole role = resolved.get();
        String account = AwsArnUtils.parse(role.getArn()).accountId();
        SessionCredential session = new SessionCredential(newAccessKey(), randomString(30), randomString(48),
                role.getArn(), now.plusSeconds(3600), null, account);
        session.setEc2InstanceId(instance.getInstanceId());
        session.setEc2RoleId(role.getRoleId());
        session.setAssumedRoleId(role.getRoleId() + ":" + instance.getInstanceId());
        session.setEc2RoleDelivery(delivery.version());
        iam.registerEc2InstanceSession(session);
        history.add(new Issued(session, role.getRoleId(), instance.getIamInstanceProfileArn(), delivery));
        return Optional.of(session);
    }

    private String newAccessKey() {
        byte[] key = new byte[10];
        random.nextBytes(key);
        return "ASIA" + HexFormat.of().withUpperCase().formatHex(key).substring(0, 16);
    }

    private String randomString(int size) {
        byte[] bytes = new byte[size];
        random.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private void revoke(Issued issued) {
        revoke(issued.session());
    }

    private void revoke(SessionCredential session) {
        iam.unregisterSession(session.getOriginAccountId(), session.getAccessKeyId());
    }

    private record Issued(SessionCredential session, String roleId, String profileArn, RoleDelivery delivery) {}

    /**
     * The metadata service version that delivers role credentials, as CloudTrail records it in
     * {@code ec2RoleDelivery}: "The value is 1.0 if the credentials were provided by Amazon EC2
     * Instance Metadata Service Version 1 (IMDSv1). The value is 2.0 if the credentials were provided
     * using the new IMDS scheme."
     */
    enum RoleDelivery {
        IMDS_V1("1.0"),
        IMDS_V2("2.0");

        private final String version;

        RoleDelivery(String version) {
            this.version = version;
        }

        String version() {
            return version;
        }
    }

    private record AttachedProfile(InstanceProfile profile, IamRole role) {}
}
