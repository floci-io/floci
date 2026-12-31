package io.floci.aws.services.iam;

/**
 * How a request a documented model's route takes is refused, read from the generated {@code documented} block: the
 * status its definition answers a 403 with, and the error wrapper member, the member of that response's body holding
 * the definition's error, whose {@code message}, {@code type} and {@code code} a refusal fills. Glue's Iceberg REST
 * endpoint answers in Apache Iceberg's {@code IcebergErrorResponse}, {@code {"error": {"message", "type", "code"}}}.
 */
public record DocumentedAccessDenied(int status, String errorWrapperMember) {
}
