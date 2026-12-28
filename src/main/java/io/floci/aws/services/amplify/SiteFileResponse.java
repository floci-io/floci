package io.floci.aws.services.amplify;

import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;

import java.io.IOException;
import java.io.UncheckedIOException;

/** Answers a visitor of a site with one of its files. */
public final class SiteFileResponse {

    private SiteFileResponse() {
    }

    /** Adds the file to {@code response}, or makes it a 304 when the visitor has the file already. */
    public static void add(Response.ResponseBuilder response, S3Service.ObjectRead read, int status, String method,
                           String ifNoneMatch) {
        S3Object file = read.object();
        response.header(HttpHeaders.CONTENT_TYPE, file.getContentType()).header(HttpHeaders.ETAG, file.getETag());
        boolean unchanged = status == 200 && file.getETag().equals(ifNoneMatch);
        if (unchanged) {
            response.status(304);
        } else {
            response.header(HttpHeaders.CONTENT_LENGTH, file.getSize());
        }
        if (HttpMethod.HEAD.equals(method) || unchanged) {
            try {
                read.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        } else {
            response.entity((StreamingOutput) out -> {
                try (read) {
                    read.body().transferTo(out);
                }
            });
        }
    }
}
