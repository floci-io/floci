package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * A bulk put items operation asks, for each request it makes to Amazon S3, each action the generated table gives the
 * member naming what it is on, on that resource alone: the bulk put items page's s3:ListBucket "on the bucket" and
 * s3:GetObject "on the input prefix" for the input, and s3:PutObject and s3:AbortMultipartUpload "on the output prefix"
 * for the output. For those it asks the requests S3 makes to AWS KMS as its caller, on the KMS key the object is read
 * or written under: kms:Decrypt for a GetObject, kms:GenerateDataKey for a PutObject.
 */
class DynamoDbCallerAccessTest {

    private static final String BUCKET = "arn:aws:s3:::input";
    private static final String OBJECT = "arn:aws:s3:::input/in/part-1.json";
    private static final String TABLE = "arn:aws:dynamodb:us-east-1:111122223333:table/MyTable";
    private static final String ROLE = "arn:aws:iam::111122223333:role/task";
    private static final S3Service.NamedKmsKey KEY = new S3Service.NamedKmsKey("alias/data", "111122223333",
            "us-east-1", "input", "in/part-1.json", false, Map.of());
    private static final JsonNode KEY_REQUEST = JsonNodeFactory.instance.objectNode().put("KeyId", "alias/data");

    private final List<String> asked = new ArrayList<>();
    private int keysLooked;

    @Test
    void listingTheInputBucketAsksListBucketOnTheBucket() {
        allowingAll().requireAllowed(DynamoDbCallerAccess.INPUT, BUCKET);

        assertEquals(List.of("s3:ListBucket on " + BUCKET), asked);
    }

    @Test
    void readingAnInputObjectAsksGetObjectOnTheObjectAndDecryptOnItsKey() {
        DynamoDbCallerAccess.Caller caller = allowingAll();

        caller.requireAllowed(DynamoDbCallerAccess.INPUT, OBJECT);
        caller.requireKeyAllowed(DynamoDbCallerAccess.INPUT, OBJECT, looking(KEY));

        assertEquals(List.of("s3:GetObject on " + OBJECT,
                "kms:Decrypt on alias/data in 111122223333 us-east-1 sending " + KEY_REQUEST), asked);
    }

    @Test
    void writingAnOutputObjectAsksPutObjectAndAbortMultipartUploadOnTheObjectAndGenerateDataKeyOnItsKey() {
        DynamoDbCallerAccess.Caller caller = allowingAll();

        caller.requireAllowed(DynamoDbCallerAccess.OUTPUT, OBJECT);
        caller.requireKeyAllowed(DynamoDbCallerAccess.OUTPUT, OBJECT, looking(KEY));

        assertEquals(List.of("s3:PutObject on " + OBJECT, "s3:AbortMultipartUpload on " + OBJECT,
                "kms:GenerateDataKey on alias/data in 111122223333 us-east-1 sending " + KEY_REQUEST), asked);
        assertEquals(1, keysLooked);
    }

    /** An object under no KMS key has S3 ask KMS nothing; a bucket's request has no key looked up at all. */
    @Test
    void anObjectUnderNoKeyAsksNothingOfKmsAndABucketNoKey() {
        allowingAll().requireKeyAllowed(DynamoDbCallerAccess.INPUT, OBJECT, looking(null));
        allowingAll().requireKeyAllowed(DynamoDbCallerAccess.INPUT, BUCKET, looking(KEY));

        assertEquals(List.of(), asked);
        assertEquals(1, keysLooked);
    }

    /**
     * The IAM user guide: "When FAS requests are made, aws:CalledVia, aws:CalledViaFirst, and aws:CalledViaLast
     * condition keys are populated with the service principal of the service that initiated the FAS call", and
     * "aws:CalledVia key contains an ordered list of each service in the chain": each request DynamoDB makes as the
     * caller is called via DynamoDB, and each S3 makes to AWS KMS for one via DynamoDB and then S3.
     */
    @Test
    void eachRequestIsCalledViaDynamoDbAndAKeyUseViaDynamoDbThenS3() {
        List<String> via = new ArrayList<>();
        DynamoDbCallerAccess.Caller caller = new DynamoDbCallerAccess.Caller((endpoint, action, resource) -> {
            via.add(action + " via " + endpoint);
            return Optional.empty();
        }, (first, use, name, account, region, request) -> {
            via.add(use.action() + " via " + first + " then " + use.endpoint());
            return Optional.empty();
        }, (context, key) -> KEY_REQUEST, IamEnforcementFilter.OperationRecheck.UNCHECKED);

        caller.requireAllowed(DynamoDbCallerAccess.INPUT, OBJECT);
        caller.requireKeyAllowed(DynamoDbCallerAccess.INPUT, OBJECT, looking(KEY));
        caller.requireRequestAllowed("ImportTable", OBJECT);

        assertEquals(List.of("s3:GetObject via dynamodb", "kms:Decrypt via dynamodb then s3",
                "s3:GetObject via dynamodb"), via);
    }

    @Test
    void aRefusalIsS3sAccessDeniedWithTheRefusalAsItsMessage() {
        DynamoDbCallerAccess.Caller refusing = new DynamoDbCallerAccess.Caller((via, action, resource) -> {
            asked.add(action + " on " + resource);
            return Optional.of("User: arn:aws:iam::000000000000:user/u is not authorized to perform: " + action);
        }, IamEnforcementFilter.ForwardedRequestCheck.UNCHECKED, (context, key) -> null,
                IamEnforcementFilter.OperationRecheck.UNCHECKED);

        AwsException refused = assertThrows(AwsException.class,
                () -> refusing.requireAllowed(DynamoDbCallerAccess.OUTPUT, OBJECT));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertEquals("User: arn:aws:iam::000000000000:user/u is not authorized to perform: s3:PutObject",
                refused.getMessage());
        assertEquals(List.of("s3:PutObject on " + OBJECT), asked);
    }

    /**
     * The running page's table of failure codes gives the code of a lost table key to "an AWS KMS key for the table or
     * the Amazon S3 objects": a key use KMS refuses for an object read or written fails the operation with it, the
     * refusal its message.
     */
    @Test
    void aRefusedKeyUseFailsTheOperationWithTheCodeOfALostTableKey() {
        DynamoDbCallerAccess.Caller refusing = new DynamoDbCallerAccess.Caller((via, action, resource) -> {
            asked.add(action + " on " + resource);
            return Optional.empty();
        }, (via, use, name, account, region, request) -> Optional.of("not authorized to perform: "
                + use.action()), (context, key) -> KEY_REQUEST, IamEnforcementFilter.OperationRecheck.UNCHECKED);

        AwsException written = assertThrows(DynamoDbCallerAccess.OperationFailure.class,
                () -> refusing.requireKeyAllowed(DynamoDbCallerAccess.OUTPUT, OBJECT, looking(KEY)));
        AwsException read = assertThrows(DynamoDbCallerAccess.OperationFailure.class,
                () -> refusing.requireKeyAllowed(DynamoDbCallerAccess.INPUT, OBJECT, looking(KEY)));

        assertEquals("KmsAccessDeniedException", written.getErrorCode());
        assertEquals(403, written.getHttpStatus());
        assertEquals("not authorized to perform: kms:GenerateDataKey", written.getMessage());
        assertEquals("KmsAccessDeniedException", read.getErrorCode());
        assertEquals("not authorized to perform: kms:Decrypt", read.getMessage());
    }

    /**
     * The import page's policy of a caller starting one: s3:ListBucket on the bucket, s3:GetObject on each object, and
     * "make sure that the role or user initiating the import has access to decrypt using the AWS KMS key".
     */
    @Test
    void anImportAsksListBucketOnTheBucketAndGetObjectOnAnObjectAndDecryptOnItsKey() {
        DynamoDbCallerAccess.Caller caller = allowingAll();

        caller.requireRequestAllowed(DynamoDbCallerAccess.IMPORT_OPERATION, BUCKET);
        caller.requireRequestAllowed(DynamoDbCallerAccess.IMPORT_OPERATION, OBJECT);
        caller.requireRequestKeyAllowed(DynamoDbCallerAccess.IMPORT_OPERATION, OBJECT, looking(KEY));

        assertEquals(List.of("s3:ListBucket on " + BUCKET, "s3:GetObject on " + OBJECT,
                "kms:Decrypt on alias/data in 111122223333 us-east-1 sending " + KEY_REQUEST), asked);
    }

    /**
     * The export page: "perform S3 actions (s3:AbortMultipartUpload, s3:PutObject, and s3:PutObjectAcl)", each on the
     * file written, and S3's kms:GenerateDataKey on the key it writes the file under.
     */
    @Test
    void anExportAsksEachOfItsWritesOnTheFileAndGenerateDataKeyOnItsKey() {
        DynamoDbCallerAccess.Caller caller = allowingAll();

        caller.requireRequestAllowed(DynamoDbCallerAccess.EXPORT_OPERATION, OBJECT);
        caller.requireRequestKeyAllowed(DynamoDbCallerAccess.EXPORT_OPERATION, OBJECT, looking(KEY));
        caller.requireRequestAllowed(DynamoDbCallerAccess.EXPORT_OPERATION, BUCKET);

        assertEquals(List.of("s3:AbortMultipartUpload on " + OBJECT, "s3:PutObject on " + OBJECT,
                "s3:PutObjectAcl on " + OBJECT,
                "kms:GenerateDataKey on alias/data in 111122223333 us-east-1 sending " + KEY_REQUEST), asked);
        assertEquals(1, keysLooked);
    }

    /**
     * The table checks no import again while it runs, so a key use KMS refuses for an object it reads is S3's own
     * refusal, as a refused read is, and never the code of a bulk operation's lost key.
     */
    @Test
    void aRefusedKeyUseOfAnImportIsS3sAccessDenied() {
        DynamoDbCallerAccess.Caller refusing = new DynamoDbCallerAccess.Caller(
                IamEnforcementFilter.CallerRequestCheck.UNCHECKED,
                (via, use, name, account, region, request) -> Optional.of("not authorized to perform: " + use.action()),
                (context, key) -> KEY_REQUEST, IamEnforcementFilter.OperationRecheck.UNCHECKED);

        AwsException read = assertThrows(AwsException.class, () -> refusing.requireRequestKeyAllowed(
                DynamoDbCallerAccess.IMPORT_OPERATION, OBJECT, looking(KEY)));

        assertEquals(AwsException.class, read.getClass());
        assertEquals("AccessDenied", read.getErrorCode());
        assertEquals("not authorized to perform: kms:Decrypt", read.getMessage());
    }

    /**
     * "DynamoDB checks the caller's permissions again while the operation runs": dynamodb:BulkPutItems on the table,
     * then the requests on what the table holds, its customer managed key's kms:Decrypt.
     */
    @Test
    void aCallerStillAllowedIsAskedBulkPutItemsOnTheTableAndTheTablesKeyAgain() {
        rechecked(Optional.empty(), Optional.empty()).requireStillAllowed(TABLE);

        assertEquals(List.of("again dynamodb:BulkPutItems on " + TABLE, "again kms:Decrypt on what " + TABLE
                + " holds"), asked);
    }

    @Test
    void aLostBulkPutItemsFailsWithDynamoDbAccessDeniedBeforeTheKeyIsAsked() {
        AwsException lost = assertThrows(DynamoDbCallerAccess.OperationFailure.class,
                () -> rechecked(Optional.of("no BulkPutItems"), Optional.empty()).requireStillAllowed(TABLE));

        assertEquals("DynamoDBAccessDeniedException", lost.getErrorCode());
        assertEquals("no BulkPutItems", lost.getMessage());
        assertEquals(List.of("again dynamodb:BulkPutItems on " + TABLE), asked);
    }

    @Test
    void aLostKeyFailsWithKmsAccessDenied() {
        AwsException lost = assertThrows(DynamoDbCallerAccess.OperationFailure.class,
                () -> rechecked(Optional.empty(), Optional.of("no kms:Decrypt")).requireStillAllowed(TABLE));

        assertEquals("KmsAccessDeniedException", lost.getErrorCode());
        assertEquals("no kms:Decrypt", lost.getMessage());
    }

    @Test
    void anUncheckedCallerIsStillAllowed() {
        DynamoDbCallerAccess.Caller.UNCHECKED.requireStillAllowed(TABLE);
    }

    /** With nothing to decide, as with IAM enforcement off, no key is looked up for a read or a write. */
    @Test
    void anUncheckedCallerIsAllowedEveryRequestAndLooksNoKeyUp() {
        DynamoDbCallerAccess.Caller.UNCHECKED.requireAllowed(DynamoDbCallerAccess.OUTPUT, OBJECT);
        DynamoDbCallerAccess.Caller.UNCHECKED.requireRequestAllowed(DynamoDbCallerAccess.IMPORT_OPERATION, OBJECT);
        DynamoDbCallerAccess.Caller.UNCHECKED.requireRequestKeyAllowed(DynamoDbCallerAccess.EXPORT_OPERATION, OBJECT,
                looking(KEY));
        DynamoDbCallerAccess.Caller.UNCHECKED.requireKeyAllowed(DynamoDbCallerAccess.INPUT, OBJECT,
                looking(KEY));
        DynamoDbCallerAccess.Caller.UNCHECKED.requireKeyAllowed(DynamoDbCallerAccess.OUTPUT, OBJECT,
                looking(KEY));

        assertEquals(0, keysLooked);
    }

    /**
     * An operation another service calls as a role it acts as reads and writes as that role: the caller it takes is
     * the role's checks, only while it runs, the signer's again after, a failure included.
     */
    @Test
    void anOperationCalledAsARoleTakesTheRolesChecksWhileItRuns() throws Exception {
        IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenReturn(true);
        IamEnforcementFilter.CallerRequestCheck signers = (via, action, resource) -> Optional.of("signer");
        when(enforcement.callerRequestCheck()).thenReturn(signers);
        RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
        IamEnforcementFilter.CallerRequestCheck roles = (via, action, resource) -> Optional.of("role");
        IamEnforcementFilter.ForwardedRequestCheck rolesForwarded =
                (via, use, name, account, region, request) -> Optional.of("role key");
        IamEnforcementFilter.OperationRecheck rolesRecheck = rechecking(Optional.of("again"), Optional.empty());
        when(roleAccess.requestCheck(ROLE, "eu-west-1")).thenReturn(roles);
        when(roleAccess.forwardedRequestCheck(ROLE)).thenReturn(rolesForwarded);
        when(roleAccess.operationRecheck(ROLE, "eu-west-1")).thenReturn(rolesRecheck);
        DynamoDbCallerAccess access = new DynamoDbCallerAccess(enforcement, mock(S3Service.class), roleAccess);

        DynamoDbCallerAccess.Caller during = access.asRole(ROLE, "eu-west-1", access::currentCaller);

        assertSame(roles, during.check());
        assertSame(rolesForwarded, during.forwarded());
        assertSame(rolesRecheck, during.recheck());
        assertSame(signers, access.currentCaller().check());
        assertThrows(IllegalStateException.class, () -> access.asRole(ROLE, "eu-west-1", () -> {
            throw new IllegalStateException("failed");
        }));
        assertSame(signers, access.currentCaller().check());
    }

    /** With IAM enforcement off an operation called as a role checks nothing, as one its signer calls. */
    @Test
    void anOperationCalledAsARoleWithEnforcementOffIsUnchecked() throws Exception {
        IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
        RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
        DynamoDbCallerAccess access = new DynamoDbCallerAccess(enforcement, mock(S3Service.class), roleAccess);

        assertSame(DynamoDbCallerAccess.Caller.UNCHECKED, access.asRole(ROLE, "eu-west-1", access::currentCaller));
        verifyNoInteractions(roleAccess);
    }

    private DynamoDbCallerAccess.Caller allowingAll() {
        return new DynamoDbCallerAccess.Caller((via, action, resource) -> {
            asked.add(action + " on " + resource);
            return Optional.empty();
        }, (via, use, name, account, region, request) -> {
            asked.add(use.action() + " on " + name + " in " + account + " " + region + " sending " + request);
            return Optional.empty();
        }, (context, key) -> KEY_REQUEST, rechecking(Optional.empty(), Optional.empty()));
    }

    /** A re-check recording what it is asked, answering {@code action} for an action and {@code held} for the rest. */
    private IamEnforcementFilter.OperationRecheck rechecking(Optional<String> action, Optional<String> held) {
        return new IamEnforcementFilter.OperationRecheck() {
            @Override
            public Optional<String> action(String checked, String resource) {
                asked.add("again " + checked + " on " + resource);
                return action;
            }

            @Override
            public Optional<String> held(IamAuthorizedActions.HeldUse use, String resource) {
                asked.add("again " + use.use().action() + " on what " + resource + " holds");
                return held;
            }
        };
    }

    private DynamoDbCallerAccess.Caller rechecked(Optional<String> action, Optional<String> held) {
        return new DynamoDbCallerAccess.Caller((via, checked, resource) -> Optional.empty(),
                IamEnforcementFilter.ForwardedRequestCheck.UNCHECKED, (context, key) -> null,
                rechecking(action, held));
    }

    /** {@code key}, counting each time it is looked up. */
    private Supplier<S3Service.NamedKmsKey> looking(S3Service.NamedKmsKey key) {
        return () -> {
            keysLooked++;
            return key;
        };
    }
}
