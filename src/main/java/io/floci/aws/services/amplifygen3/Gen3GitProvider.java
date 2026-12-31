package io.floci.aws.services.amplifygen3;

import io.floci.aws.services.amplifygen3.model.Gen3GitConnection;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/** What Amplify asks of the API of a Git provider, with the token of a connection. */
interface Gen3GitProvider {

    /** The provider refused a request or gave no answer that can be used. */
    final class GitProviderException extends Exception {

        /** What became of the request. */
        enum Kind { REFUSED, LIMITED, FAILED }

        private final Kind kind;

        GitProviderException(Kind kind, String message) {
            super(message);
            this.kind = kind;
        }

        Kind kind() {
            return kind;
        }
    }

    /** A page of a list, and whether another one follows. */
    record Listed<T>(List<T> items, boolean more) {
    }

    /** @param updatedAt when it last changed, or null when the provider does not say */
    record Repository(String name, String path, String defaultBranch, Instant updatedAt, String cloneUrl) {
    }

    /** @param content null for one that is larger than what was asked for */
    record File(String sha, long size, byte[] content) {
    }

    /** The paths of what is directly inside a folder. */
    record Folder(List<String> folders, List<String> files) {

        /** Adds {@code entry} when its type is one of a folder or of a file, and nothing for another type. */
        void add(JsonNode entry, String path, Set<String> folderTypes, Set<String> fileTypes) {
            String type = entry.path("type").stringValue("");
            if (folderTypes.contains(type)) {
                folders.add(path);
            } else if (fileTypes.contains(type)) {
                files.add(path);
            }
        }
    }

    /** The name of the user {@code token} is of. */
    String user(String token) throws GitProviderException;

    /** The organization {@code name} as the provider spells it, whose repositories {@code token} can list. */
    String organization(String name, String token) throws GitProviderException;

    /** @param page the number of the page, from 1 on */
    Listed<Repository> repositories(Gen3GitConnection connection, int page, int size) throws GitProviderException;

    Listed<String> branches(Gen3GitConnection connection, String repository, int page, int size)
            throws GitProviderException;

    /** Succeeds when the connection can read the repository. */
    void checkRepository(Gen3GitConnection connection, String repository) throws GitProviderException;

    String commitMessage(Gen3GitConnection connection, String repository, String commit) throws GitProviderException;

    File file(Gen3GitConnection connection, String repository, String path, String branch, int maxBytes)
            throws GitProviderException;

    /** @param path an empty text for the root of the repository */
    Folder folder(Gen3GitConnection connection, String repository, String path, String branch)
            throws GitProviderException;
}
