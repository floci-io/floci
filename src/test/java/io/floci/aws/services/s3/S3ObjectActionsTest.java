package io.floci.aws.services.s3;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class S3ObjectActionsTest {

    private static final Pattern NAMED_OPERATION = Pattern.compile("S3ObjectActions\\.forOperation\\(\"(\\w+)\"\\)");
    private static final Pattern NAMED_CONTROL_OPERATION =
            Pattern.compile("S3ObjectActions\\.forControlOperation\\(\"(\\w+)\"\\)");

    /**
     * S3's own checks name the action of the operation they handle as the IAM table gives it, so a rename the table
     * reads from the Service Reference, by S3's model or as a version's counterpart applies to them as it does to IAM.
     */
    @ParameterizedTest
    @CsvSource({
            "CreateBucket, s3:CreateBucket",
            "DeleteBucketCors, s3:PutBucketCORS",
            "GetPublicAccessBlock, s3:GetBucketPublicAccessBlock",
            "DeleteBucketReplication, s3:PutReplicationConfiguration",
            "ListObjectVersions, s3:ListBucketVersions",
            "HeadBucket, s3:ListBucket",
            "HeadObject, s3:GetObject",
            "UploadPartCopy, s3:PutObject",
            "ListParts, s3:ListMultipartUploadParts",
            "GetObjectTagging, s3:GetObjectTagging"
    })
    void anOperationIsCheckedAsTheActionTheIamTableGivesIt(String operation, String action) {
        assertEquals(action, S3ObjectActions.forOperation(operation));
    }

    /** S3 Control's operations are checked as the IAM table gives them for that model's requests. */
    @ParameterizedTest
    @CsvSource({
            "GetPublicAccessBlock, s3:GetAccountPublicAccessBlock",
            "PutAccessPointPolicy, s3:PutAccessPointPolicy"
    })
    void aControlOperationIsCheckedAsTheActionTheIamTableGivesItsModel(String operation, String action) {
        assertEquals(action, S3ObjectActions.forControlOperation(operation));
    }

    /**
     * S3's own checks, and S3 Control's, take the operation the generated route tables resolve the request being
     * served to, so none names one by hand: a name written in the code is checked as {@code s3:<name>} whatever it
     * is, and a misspelt or stale one would leave a Deny on the real action unread.
     */
    @Test
    void s3sOwnChecksNameNoOperationByHand() throws IOException {
        assertEquals(List.of(), named(NAMED_OPERATION));
        assertEquals(List.of(), named(NAMED_CONTROL_OPERATION));
    }

    private static List<String> named(Pattern naming) throws IOException {
        List<String> named = new ArrayList<>();
        try (Stream<Path> sources = Files.walk(Path.of("src/main/java"))) {
            for (Path source : sources.filter(path -> path.toString().endsWith(".java")).toList()) {
                Matcher matcher = naming.matcher(Files.readString(source));
                while (matcher.find()) {
                    named.add(source.getFileName() + ": " + matcher.group(1));
                }
            }
        }
        return named;
    }
}
