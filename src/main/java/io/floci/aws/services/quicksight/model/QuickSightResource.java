package io.floci.aws.services.quicksight.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.node.ObjectNode;

@RegisterForReflection
public record QuickSightResource(ObjectNode document) {}
