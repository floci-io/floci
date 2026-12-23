package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.util.List;

/** Supplies effective request values that a service computes, such as the dimensions in an entire group. */
public interface ComputedRequestConditions {

    String namespace();

    List<String> values(String operation, String field, JsonNode body);
}
