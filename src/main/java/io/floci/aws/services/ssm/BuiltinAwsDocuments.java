package io.floci.aws.services.ssm;

import io.floci.aws.services.ssm.model.SsmDocument;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The AWS-owned documents Floci serves without anyone creating them, each under the document type AWS
 * publishes it with. The type is carried per entry rather than assumed for the whole set: it is what
 * {@code ListDocuments} filters on, and it is what decides whether an association may run the document.
 */
final class BuiltinAwsDocuments {
    static final String OWNER = "Amazon";
    private static final String SESSION_TYPE = "Session";
    private static final String COMMAND_TYPE = "Command";

    private record Managed(String documentType, String content) {}

    private static final Map<String, Managed> MANAGED = Map.of(
            "AWS-StartSSHSession", session("AWS-StartSSHSession"),
            "AWS-StartPortForwardingSession", session("AWS-StartPortForwardingSession"),
            "AWS-StartPortForwardingSessionToRemoteHost", session("AWS-StartPortForwardingSessionToRemoteHost"),
            "AWS-UpdateSSMAgent", command("AWS-UpdateSSMAgent"));

    private BuiltinAwsDocuments() {}

    static boolean contains(String name) {
        return name != null && MANAGED.containsKey(name);
    }

    static Optional<SsmDocument> find(String name) {
        return Optional.ofNullable(name == null ? null : MANAGED.get(name))
                .map(managed -> document(name, managed));
    }

    /** The managed document an association runs, when that name is one. Session documents cannot run. */
    static Optional<SsmDocument> findAssociable(String name) {
        return find(name).filter(document -> COMMAND_TYPE.equals(document.getDocumentType()));
    }

    static List<SsmDocument> list() {
        return MANAGED.entrySet().stream()
                .map(entry -> document(entry.getKey(), entry.getValue()))
                .toList();
    }

    private static Managed session(String name) {
        return new Managed(SESSION_TYPE, load(name));
    }

    private static Managed command(String name) {
        return new Managed(COMMAND_TYPE, load(name));
    }

    private static SsmDocument document(String name, Managed managed) {
        SsmDocument document = new SsmDocument(name, managed.content(), managed.documentType());
        document.setOwner(OWNER);
        document.setCreatedDate(null);
        return document;
    }

    private static String load(String name) {
        String path = "/ssm/" + name + ".json";
        try (InputStream input = Objects.requireNonNull(BuiltinAwsDocuments.class.getResourceAsStream(path), path)) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Could not read built-in AWS document " + name, e);
        }
    }
}
