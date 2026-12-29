package io.floci.aws.services.transcribe;

import java.util.Arrays;
import java.util.Optional;

/** The three lists of terms Transcribe keeps, which differ in the text they take and in how AWS words them. */
enum VocabularyKind {
    VOCABULARY("vocabulary", "vocabulary", "Phrases", "VocabularyFileUri", "transcribe-vocabularies",
            "transcribe-vocabularies"),
    MEDICAL("medical-vocabulary", "vocabulary", null, "VocabularyFileUri", "transcribe-medical-vocabularies",
            "transcribe-medical"),
    FILTER("vocabulary-filter", "vocabulary filter", "Words", "VocabularyFilterFileUri",
            "transcribe-vocabulary-filters", "transcribe-filters");

    private final String resourceType;
    private final String noun;
    private final String termsMember;
    private final String fileMember;
    private final String store;
    private final String files;

    VocabularyKind(String resourceType, String noun, String termsMember, String fileMember, String store,
                   String files) {
        this.resourceType = resourceType;
        this.noun = noun;
        this.termsMember = termsMember;
        this.fileMember = fileMember;
        this.store = store;
        this.files = files;
    }

    static Optional<VocabularyKind> ofResourceType(String resourceType) {
        return Arrays.stream(values()).filter(kind -> kind.resourceType.equals(resourceType)).findFirst();
    }

    /** The type in the ARN of one. */
    String resourceType() {
        return resourceType;
    }

    /** What AWS's messages call one. */
    String noun() {
        return noun;
    }

    /** The request member with the terms themselves, null for a medical vocabulary, which only takes a file. */
    String termsMember() {
        return termsMember;
    }

    /** The request member with the URI of the file of terms. */
    String fileMember() {
        return fileMember;
    }

    /** The name of the storage file. */
    String store() {
        return store;
    }

    /** What the bucket of the files for download is named after, short enough for its name to fit in every Region. */
    String files() {
        return files;
    }
}
