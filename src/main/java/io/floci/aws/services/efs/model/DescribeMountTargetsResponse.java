package io.floci.aws.services.efs.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

import java.util.List;

@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy.class)
@RegisterForReflection
public class DescribeMountTargetsResponse {

    private String marker;
    private List<MountTarget> mountTargets;
    private String nextMarker;

    public String getMarker() {
        return marker;
    }

    public void setMarker(String marker) {
        this.marker = marker;
    }

    public List<MountTarget> getMountTargets() {
        return mountTargets;
    }

    public void setMountTargets(List<MountTarget> mountTargets) {
        this.mountTargets = mountTargets;
    }

    public String getNextMarker() {
        return nextMarker;
    }

    public void setNextMarker(String nextMarker) {
        this.nextMarker = nextMarker;
    }
}