package io.floci.aws.services.s3.model;

import java.time.Instant;
import java.util.Map;

public class PutObjectOptions {
    private String storageClass;
    private String contentEncoding;
    private String objectLockMode;
    private Instant retainUntilDate;
    private String legalHoldStatus;
    private String contentDisposition;
    private String cacheControl;
    private String websiteRedirectLocation;
    private String serverSideEncryption;
    private String sseKmsKeyId;
    // The write's x-amz-server-side-encryption-bucket-key-enabled choice, null where it makes none, and the
    // encryption context pairs its x-amz-server-side-encryption-context provides, null where it sends none.
    private Boolean bucketKeyEnabled;
    private Map<String, String> sseKmsEncryptionContext;
    private String sseCustomerAlgorithm;
    private String sseCustomerKey;
    private String sseCustomerKeyMd5;
    private String acl;
    private String grantRead;
    private String grantWrite;
    private String grantFullControl;
    private String grantReadAcp;
    private String grantWriteAcp;
    private String checksumAlgorithm;
    private String ifMatch;
    private String ifNoneMatch;
    // The operation storing the object, as botocore names it, which a Block Public Access setting may refuse a public
    // ACL; null for a write no setting refuses one, as a completed multipart upload.
    private String storingOperation;
    private Map<String, String> tagging;

    public String getStorageClass() { return storageClass; }
    public PutObjectOptions withStorageClass(String storageClass) { this.storageClass = storageClass; return this; }

    public String getContentEncoding() { return contentEncoding; }
    public PutObjectOptions withContentEncoding(String contentEncoding) { this.contentEncoding = contentEncoding; return this; }

    public String getObjectLockMode() { return objectLockMode; }
    public PutObjectOptions withObjectLockMode(String objectLockMode) { this.objectLockMode = objectLockMode; return this; }

    public Instant getRetainUntilDate() { return retainUntilDate; }
    public PutObjectOptions withRetainUntilDate(Instant retainUntilDate) { this.retainUntilDate = retainUntilDate; return this; }

    public String getLegalHoldStatus() { return legalHoldStatus; }
    public PutObjectOptions withLegalHoldStatus(String legalHoldStatus) { this.legalHoldStatus = legalHoldStatus; return this; }

    public String getContentDisposition() { return contentDisposition; }
    public PutObjectOptions withContentDisposition(String contentDisposition) { this.contentDisposition = contentDisposition; return this; }

    public String getCacheControl() { return cacheControl; }
    public PutObjectOptions withCacheControl(String cacheControl) { this.cacheControl = cacheControl; return this; }

    public String getWebsiteRedirectLocation() { return websiteRedirectLocation; }
    public PutObjectOptions withWebsiteRedirectLocation(String websiteRedirectLocation) { this.websiteRedirectLocation = websiteRedirectLocation; return this; }

    public String getServerSideEncryption() { return serverSideEncryption; }
    public PutObjectOptions withServerSideEncryption(String serverSideEncryption) { this.serverSideEncryption = serverSideEncryption; return this; }

    public String getSseKmsKeyId() { return sseKmsKeyId; }
    public PutObjectOptions withSseKmsKeyId(String sseKmsKeyId) { this.sseKmsKeyId = sseKmsKeyId; return this; }

    public Boolean getBucketKeyEnabled() { return bucketKeyEnabled; }
    public PutObjectOptions withBucketKeyEnabled(Boolean bucketKeyEnabled) {
        this.bucketKeyEnabled = bucketKeyEnabled;
        return this;
    }

    public Map<String, String> getSseKmsEncryptionContext() { return sseKmsEncryptionContext; }
    public PutObjectOptions withSseKmsEncryptionContext(Map<String, String> sseKmsEncryptionContext) {
        this.sseKmsEncryptionContext = sseKmsEncryptionContext;
        return this;
    }

    public String getSseCustomerAlgorithm() { return sseCustomerAlgorithm; }
    public PutObjectOptions withSseCustomerAlgorithm(String sseCustomerAlgorithm) { this.sseCustomerAlgorithm = sseCustomerAlgorithm; return this; }

    public String getSseCustomerKey() { return sseCustomerKey; }
    public PutObjectOptions withSseCustomerKey(String sseCustomerKey) { this.sseCustomerKey = sseCustomerKey; return this; }

    public String getSseCustomerKeyMd5() { return sseCustomerKeyMd5; }
    public PutObjectOptions withSseCustomerKeyMd5(String sseCustomerKeyMd5) { this.sseCustomerKeyMd5 = sseCustomerKeyMd5; return this; }

    public String getAcl() { return acl; }
    public PutObjectOptions withAcl(String acl) { this.acl = acl; return this; }

    public String getGrantRead() { return grantRead; }
    public PutObjectOptions withGrantRead(String grantRead) { this.grantRead = grantRead; return this; }

    public String getGrantWrite() { return grantWrite; }
    public PutObjectOptions withGrantWrite(String grantWrite) { this.grantWrite = grantWrite; return this; }

    public String getGrantFullControl() { return grantFullControl; }
    public PutObjectOptions withGrantFullControl(String grantFullControl) { this.grantFullControl = grantFullControl; return this; }

    public String getGrantReadAcp() { return grantReadAcp; }
    public PutObjectOptions withGrantReadAcp(String grantReadAcp) { this.grantReadAcp = grantReadAcp; return this; }

    public String getGrantWriteAcp() { return grantWriteAcp; }
    public PutObjectOptions withGrantWriteAcp(String grantWriteAcp) { this.grantWriteAcp = grantWriteAcp; return this; }

    public String getChecksumAlgorithm() { return checksumAlgorithm; }
    public PutObjectOptions withChecksumAlgorithm(String checksumAlgorithm) { this.checksumAlgorithm = checksumAlgorithm; return this; }

    public String getIfMatch() { return ifMatch; }
    public PutObjectOptions withIfMatch(String ifMatch) { this.ifMatch = ifMatch; return this; }

    public String getIfNoneMatch() { return ifNoneMatch; }
    public PutObjectOptions withIfNoneMatch(String ifNoneMatch) { this.ifNoneMatch = ifNoneMatch; return this; }

    public String getStoringOperation() { return storingOperation; }
    public PutObjectOptions withStoringOperation(String storingOperation) {
        this.storingOperation = storingOperation;
        return this;
    }

    public Map<String, String> getTagging() { return tagging; }
    public PutObjectOptions withTagging(Map<String, String> tagging) { this.tagging = tagging; return this; }

    private S3Checksum clientChecksum;
    public S3Checksum getClientChecksum() { return clientChecksum; }
    public PutObjectOptions withClientChecksum(S3Checksum clientChecksum) { this.clientChecksum = clientChecksum; return this; }
}
