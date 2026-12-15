package io.floci.aws.services.emrserverless;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestShapeModel;
import io.floci.aws.services.emrserverless.model.CreateApplicationRequest;
import io.floci.aws.services.emrserverless.model.StartJobRunRequest;
import io.floci.aws.services.emrserverless.model.UpdateApplicationRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.introspect.BeanPropertyDefinition;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The request classes against botocore's model: a member a class has no property for is one the API
 * takes that Floci would drop, or refuse when a Step Functions Task sends it.
 */
class EmrServerlessRequestModelTest {

    private static final RequestShapeModel SHAPES =
            RequestShapeModel.load("aws/emr-serverless-shapes.json", "EMR Serverless shapes");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void theRequestClassesTakeEveryMemberOfTheModel() {
        List<String> missing = new ArrayList<>();
        collectMissing("CreateApplicationRequest", type(CreateApplicationRequest.class), "CreateApplication", missing);
        collectMissing("UpdateApplicationRequest", type(UpdateApplicationRequest.class), "UpdateApplication", missing);
        collectMissing("StartJobRunRequest", type(StartJobRunRequest.class), "StartJobRun", missing);

        assertEquals(List.of(), missing);
    }

    /**
     * The members under {@code path} that {@code type} has no property for, at every level. A map, or
     * a class that takes any property, holds whatever it is given.
     */
    private static void collectMissing(String shapeName, JavaType type, String path, List<String> missing) {
        RequestShapeModel.Shape shape = SHAPES.shapes().get(shapeName);
        if (shape == null) {
            return;
        }
        switch (shape.type()) {
            case "list", "map" -> {
                if (type.getContentType() != null) {
                    collectMissing(shape.element(), type.getContentType(), path + "[]", missing);
                }
            }
            case "structure" -> {
                if (type.isContainerType() || type.getRawClass() == Object.class) {
                    return;
                }
                BeanDescription bean = MAPPER._deserializationContext().introspectBeanDescription(type);
                if (bean.findAnySetterAccessor() != null) {
                    return;
                }
                Map<String, BeanPropertyDefinition> properties = new HashMap<>();
                bean.findProperties().forEach(property -> properties.put(property.getName(), property));
                shape.members().forEach((member, memberShape) -> {
                    BeanPropertyDefinition property = properties.get(member);
                    if (property == null) {
                        missing.add(path + "." + member);
                    } else {
                        collectMissing(memberShape, property.getPrimaryType(), path + "." + member, missing);
                    }
                });
            }
            default -> {
            }
        }
    }

    private static JavaType type(Class<?> type) {
        return MAPPER.constructType(type);
    }
}
