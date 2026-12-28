package io.floci.aws.services.xray.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** How X-Ray encrypts the traces of an account in a Region: {@code KMS} with a key, or {@code NONE} without one. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record XrayEncryption(String type, String keyArn) {
}
