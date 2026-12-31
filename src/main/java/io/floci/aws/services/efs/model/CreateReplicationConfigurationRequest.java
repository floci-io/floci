package io.floci.aws.services.efs.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

import java.util.List;

@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy.class)
@RegisterForReflection
public class CreateReplicationConfigurationRequest {

    private List<DestinationToCreate> destinations;

    public List<DestinationToCreate> getDestinations() {
        return destinations;
    }

    public void setDestinations(List<DestinationToCreate> destinations) {
        this.destinations = destinations;
    }
}
