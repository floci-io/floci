package io.floci.aws.services.appsync.graphql;

import io.floci.aws.services.appsync.GraphqlSidecarClient;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class SidecarSchemaCompilerTest {

    private final SidecarSchemaCompiler compiler = new SidecarSchemaCompiler(mock(GraphqlSidecarClient.class));

    @Test
    void customerAwsScalarDeclarationsAreNotDuplicated() {
        String sdl = "\"\"\"customer date scalar\"\"\"\n"
                + "scalar AWSDateTime\n"
                + "type Query { time: AWSDateTime }";

        String prepared = compiler.withDirectivesAndScalars(sdl);

        assertEquals(0, count(prepared.substring(0, prepared.lastIndexOf(sdl)), "scalar AWSDateTime"));
        assertTrue(prepared.endsWith(sdl));
        assertEquals(1, count(prepared, "scalar AWSDateTime"));
        assertEquals(1, count(prepared, "scalar AWSDate\n"));
    }

    @Test
    void scalarMentionsInCommentsAndDescriptionsDoNotSuppressInjection() {
        String sdl = "# scalar AWSDateTime\n"
                + "\"\"\"scalar AWSDateTime\"\"\"\n"
                + "type Query { description: String }";

        String prepared = compiler.withDirectivesAndScalars(sdl);

        assertEquals(1, count(prepared.substring(0, prepared.lastIndexOf(sdl)), "scalar AWSDateTime"));
        assertTrue(prepared.endsWith(sdl));
    }

    @Test
    void enumValuesNamedScalarAndAwsScalarDoNotSuppressInjection() {
        for (String scalarName : List.of("AWSDateTime", "AWSDate")) {
            String sdl = "enum Choice { scalar " + scalarName + " }\n"
                    + "type Query { value: " + scalarName + " }";

            String prepared = compiler.withDirectivesAndScalars(sdl);
            String injected = prepared.substring(0, prepared.lastIndexOf(sdl));

            assertEquals(1, count(injected, "scalar " + scalarName + "\n"));
            assertTrue(prepared.endsWith(sdl));
        }
    }

    @Test
    void scalarNamedImplementsDoesNotHideTheNextDeclaration() {
        String sdl = "scalar implements\nscalar AWSURL\ntype Query { link: AWSURL }";
        assertEquals(1, count(compiler.withDirectivesAndScalars(sdl), "scalar AWSURL"));
        assertEquals("scalar AWSURL", compiler.typeDefinitions(sdl).get("AWSURL"));
        String object = "type Page implements type { id: ID }";
        assertEquals(Map.of("Page", object), compiler.typeDefinitions(object));
    }

    @Test
    void commaBetweenScalarKeywordAndNameIsIgnored() {
        String sdl = "scalar, AWSDateTime\ntype Query { time: AWSDateTime }";

        String prepared = compiler.withDirectivesAndScalars(sdl);
        String injected = prepared.substring(0, prepared.lastIndexOf(sdl));

        assertEquals(0, count(injected, "scalar AWSDateTime"));
        assertTrue(prepared.endsWith(sdl));
    }

    @Test
    void typeDefinitionsUseOnlyTopLevelDeclarationsAndKeepExtensions() {
        String query = "type Root { search(filter: Filter = {text: \"} type Fake {\"}): Result }";
        String extension = "extend type Root { count: Int }";
        String sdl = "schema { query: Root } # type Hidden {\n" + query
                + " \"type Ignored {\" input Filter { text: String } enum Flag { type scalar } "
                + "union Result = Book | Film type Book { title: String } type Film { title: String } " + extension;

        assertEquals(Map.of("Root", query + "\n" + extension,
                "Filter", "\"type Ignored {\" input Filter { text: String }", "Flag", "enum Flag { type scalar }",
                "Result", "union Result = Book | Film", "Book", "type Book { title: String }",
                "Film", "type Film { title: String }"), compiler.typeDefinitions(sdl));
    }

    private static int count(String value, String literal) {
        Matcher matcher = Pattern.compile(Pattern.quote(literal)).matcher(value);
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }
}
