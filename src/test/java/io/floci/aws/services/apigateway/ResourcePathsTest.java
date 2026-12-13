package io.floci.aws.services.apigateway;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ResourcePathsTest {

    @Test
    void variablesNameEachPathVariableInOrder() {
        assertEquals(List.of("id", "proxy"), ResourcePaths.variables("/items/{id}/files/{proxy+}"));
    }

    @Test
    void aPathWithoutVariablesHasNone() {
        assertEquals(List.of(), ResourcePaths.variables("/"));
        assertEquals(List.of(), ResourcePaths.variables("/items/list"));
    }

    @Test
    void anEmptyBraceOrALoneGreedyMarkerNamesNoVariable() {
        // Neither CreateResource nor the import refuses these path parts.
        assertEquals(List.of(), ResourcePaths.variables("/items/{}"));
        assertEquals(List.of(), ResourcePaths.variables("/items/{+}"));
    }

    @Test
    void aGreedyPartNamesAVariableOnlyWhereItEndsThePath() {
        assertEquals(List.of("rest"), ResourcePaths.variables("/files/{rest+}"));
        assertEquals(List.of("id"), ResourcePaths.variables("/files/{rest+}/{id}"));
    }
}
