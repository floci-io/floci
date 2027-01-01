package io.floci.aws.services.s3;

import io.floci.core.xml.XmlParser;

import java.util.ArrayList;
import java.util.List;

/**
 * A key paired with an optional version id and an optional {@code If-Match} ETag, extracted from a
 * {@code Delete} request's {@code <Object>} block.
 */
public record DeleteObjectsEntry(String key, String versionId, String eTag) {

    public DeleteObjectsEntry(String key, String versionId) {
        this(key, versionId, null);
    }

    /**
     * The value of the {@code <Object>} block's element {@code name}, as botocore's model names the members of an
     * entry ({@code Key}, {@code VersionId}, {@code ETag}); null where the block carries none. An element this
     * record does not keep is refused.
     */
    public String element(String name) {
        return switch (name) {
            case "Key" -> key;
            case "VersionId" -> versionId;
            case "ETag" -> eTag;
            default -> throw new IllegalArgumentException("A DeleteObjects entry keeps no " + name + " element");
        };
    }

    /**
     * Extracts {@code (Key, VersionId, ETag)} entries from a parsed S3 {@code DeleteObjects} request body,
     * one entry per {@code <Object>} block.
     *
     * <p>Unlike {@link XmlParser#extractAll(String, String)}, which flattens every {@code <Key>} across
     * the whole document, this keeps each key paired with the {@code VersionId} from the same
     * {@code <Object>} block. This is needed so a batch delete can target the exact version named,
     * rather than discarding it and always falling back to "no version specified".
     *
     * <p>{@code <VersionId>} and {@code <ETag>} are optional per the {@code Delete} request schema; an
     * {@code <Object>} block that omits one yields an entry with {@code null} in its place. The ETag is a
     * conditional-delete precondition, checked like an {@code If-Match} header on DeleteObject.
     */
    public static List<DeleteObjectsEntry> parseAll(XmlParser.XmlElement document) {
        List<DeleteObjectsEntry> result = new ArrayList<>();
        if (document == null) {
            return result;
        }
        for (XmlParser.XmlElement object : document.children()) {
            if (!"Object".equals(object.name())) {
                continue;
            }
            String key = null;
            String versionId = null;
            String eTag = null;
            for (XmlParser.XmlElement member : object.children()) {
                switch (member.name()) {
                    case "Key" -> key = member.rawText();
                    case "VersionId" -> versionId = member.rawText();
                    case "ETag" -> eTag = member.rawText();
                    default -> {
                        // S3DeleteRefusals refuses those S3 doesn't take.
                    }
                }
            }
            if (key != null) {
                result.add(new DeleteObjectsEntry(key, versionId, eTag));
            }
        }
        return result;
    }
}
