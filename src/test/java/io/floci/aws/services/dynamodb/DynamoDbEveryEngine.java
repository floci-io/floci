package io.floci.aws.services.dynamodb;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.ArgumentsProvider;
import org.junit.jupiter.params.support.ParameterDeclarations;

import java.nio.file.Path;
import java.util.UUID;
import java.util.stream.Stream;

/** The engines of the setting, and {@code v2} with its items in files. */
final class DynamoDbEveryEngine implements ArgumentsProvider {

    @Override
    public Stream<? extends Arguments> provideArguments(ParameterDeclarations parameters, ExtensionContext context) {
        Path directory = Path.of("target", "dynamodb-every-engine", UUID.randomUUID().toString());
        return Stream.of(Arguments.of(DynamoDbNativeEngine.V1), Arguments.of(DynamoDbNativeEngine.V2),
                Arguments.of(Named.of("V2 on disk", new DynamoDbItemsOnDisk(directory))));
    }
}
