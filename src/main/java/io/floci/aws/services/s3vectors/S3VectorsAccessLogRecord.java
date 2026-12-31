package io.floci.aws.services.s3vectors;

import io.floci.aws.services.s3.ServerAccessLogFields;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

import static io.floci.aws.services.s3.ServerAccessLogFields.field;
import static io.floci.aws.services.s3.ServerAccessLogFields.quoted;

/**
 * One request in a vector bucket's server access log, in the 28 space-delimited fields of the S3 User Guide's "S3
 * Vectors server access log format". A field Floci can't tell, or that doesn't apply, is {@code -}, as the guide lets
 * any field be: the TLS cipher suite, and the source Region, which S3 Vectors leaves {@code -} for a request from
 * outside AWS.
 *
 * @param indexArn         the index the request was made to, or null for a request to the bucket and a failed CreateIndex
 * @param indexName        the index the request names, or null
 * @param requester        the caller's ARN, or null when unsigned
 * @param bytesSent        the bytes of the response body
 * @param totalMillis      the milliseconds from receiving the request to sending the last of its response
 * @param turnaroundMillis the milliseconds from receiving the request to having its response ready
 * @param query            what a QueryVectors request gives, or null for another operation
 */
record S3VectorsAccessLogRecord(String bucketArn, String bucketName, String indexArn, String indexName, Instant time,
                                String remoteIp, String requester, String requestId, String operation, int status,
                                String errorCode, long bytesSent, long totalMillis, long turnaroundMillis,
                                String referer, String userAgent, String signatureVersion, String authenticationType,
                                String hostHeader, String tlsVersion, Query query) {

    private static final DateTimeFormatter ISO_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    /** What a QueryVectors request gives; {@code texts} is the number of its query texts. */
    record Query(boolean vector, int texts, boolean filter, boolean nextToken) {
    }

    /** This record once its response has been sent. */
    S3VectorsAccessLogRecord sent(long bytes, long millis) {
        return new S3VectorsAccessLogRecord(bucketArn, bucketName, indexArn, indexName, time, remoteIp, requester,
                requestId, operation, status, errorCode, bytes, millis, turnaroundMillis, referer, userAgent,
                signatureVersion, authenticationType, hostHeader, tlsVersion, query);
    }

    /** The record as a line of the log, without its newline. */
    String line() {
        return String.join(" ",
                field(bucketArn),
                field(bucketName),
                field(indexArn),
                field(indexName),
                ServerAccessLogFields.time(time),
                field(remoteIp),
                field(requester),
                field(requestId),
                "S3Vectors." + operation,
                String.valueOf(status),
                field(errorCode),
                bytesSent == 0 ? "-" : String.valueOf(bytesSent),
                String.valueOf(totalMillis),
                String.valueOf(turnaroundMillis),
                quoted(referer),
                quoted(userAgent),
                field(signatureVersion),
                "-",
                field(authenticationType),
                field(hostHeader),
                field(tlsVersion),
                ISO_TIME.format(time),
                yes(query != null && query.vector()),
                yes(query != null && query.texts() > 0),
                query != null && query.texts() > 0 ? String.valueOf(query.texts()) : "-",
                yes(query != null && query.filter()),
                yes(query != null && query.nextToken()),
                "-");
    }

    private static String yes(boolean given) {
        return given ? "Yes" : "-";
    }
}
