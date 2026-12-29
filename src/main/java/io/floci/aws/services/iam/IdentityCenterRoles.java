package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import io.floci.aws.services.iam.model.IamRole;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * The roles IAM Identity Center makes in an account, and what IAM answers a change to one of them, as the IAM Identity
 * Center User Guide says: {@code aws/identity-center-guide.json}, which
 * {@code tools/aws/fetch_identity_center_guide.py} vendors from the guide and nothing else writes. Identity Center
 * makes its roles on the path the guide gives them, with a name of the prefix it gives with it ({@code reservedRoles}).
 * The guide's error is IAM's answer to a change to "the roles which the IAM Identity Center service has created in the
 * account", so each operation it answers ({@code protectedRoles}) refuses a role Identity Center made
 * ({@link IamRole#isIdentityCenterRole}), the role's name in place of the request member naming it: not one the
 * account created on that path itself, which the account changes and deletes as any other. Identity Center changes its
 * own roles through its service-linked role, which those operations do not stand for.
 */
final class IdentityCenterRoles {

    private static final String RESOURCE_NAME = "aws/identity-center-guide.json";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Table TABLE = VendoredResources.read(RESOURCE_NAME, "IAM Identity Center guide",
            IdentityCenterRoles::parse);

    /** The path and name prefix of the roles Identity Center makes. */
    record Reserved(String path, String namePrefix) {
    }

    /** The error a change to a role of {@code namePrefix} is answered with, by the operations answering it. */
    record Refusal(String namePrefix, String message, String roleMember, String code, int status,
                   Set<String> operations) {
    }

    record Table(List<Reserved> reserved, List<Refusal> refusals) {
    }

    private IdentityCenterRoles() {
    }

    /**
     * The path and name prefix Identity Center makes its roles with: the one the guide gives. A guide giving several
     * leaves which one a role is made with unsaid, so it is refused where the table is read.
     */
    static Reserved madeWith() {
        return TABLE.reserved().getFirst();
    }

    /** The refusal of {@code operation} on {@code role} when Identity Center made the role, or empty. */
    static Optional<AwsException> refusal(String operation, IamRole role) {
        return refusal(TABLE, operation, role);
    }

    static Optional<AwsException> refusal(Table table, String operation, IamRole role) {
        for (Refusal refusal : table.refusals()) {
            if (refusal.operations().contains(operation) && madeByIdentityCenter(table, role, refusal.namePrefix())) {
                return Optional.of(new AwsException(refusal.code(),
                        refusal.message().replace("{" + refusal.roleMember() + "}", role.getRoleName()),
                        refusal.status()));
            }
        }
        return Optional.empty();
    }

    private static boolean madeByIdentityCenter(Table table, IamRole role, String namePrefix) {
        return role.isIdentityCenterRole() && role.getRoleName().startsWith(namePrefix) && table.reserved().stream()
                .anyMatch(reserved -> reserved.namePrefix().equals(namePrefix)
                        && role.getPath().startsWith(reserved.path()));
    }

    static Table parse(InputStream in) throws IOException {
        JsonNode document = MAPPER.readTree(in);
        List<Reserved> reserved = new ArrayList<>();
        for (JsonNode node : document.path("reservedRoles")) {
            reserved.add(new Reserved(node.path("path").asString(), node.path("namePrefix").asString()));
        }
        List<Refusal> refusals = new ArrayList<>();
        for (JsonNode node : document.path("protectedRoles")) {
            Set<String> operations = new TreeSet<>();
            node.path("operations").forEach(operation -> operations.add(operation.asString()));
            refusals.add(new Refusal(node.path("namePrefix").asString(), node.path("message").asString(),
                    node.path("roleMember").asString(), node.path("code").asString(), node.path("status").asInt(),
                    Set.copyOf(operations)));
        }
        if (reserved.size() != 1 || refusals.isEmpty()) {
            throw new IllegalStateException(RESOURCE_NAME + " gives " + reserved.size() + " paths of the roles "
                    + "Identity Center makes, not one, or no refusal");
        }
        return new Table(List.copyOf(reserved), List.copyOf(refusals));
    }
}
