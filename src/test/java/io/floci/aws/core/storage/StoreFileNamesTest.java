package io.floci.aws.core.storage;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.testing.MainSources;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A reset leaves the files of the services that keep their state in memory, and knows a file's service by the start of
 * its name. So the stores of a service that can have a storage mode of its own are named after it, or in
 * {@link EmulatorStorageSettings}'s list.
 */
class StoreFileNamesTest {

    /** A service and the name of its file side by side, or a call that opens a store under a name from elsewhere. */
    private static final Pattern STORE = Pattern.compile(
            "(\"[\\w-]+\"|\\b[A-Z_]+)\\s*,\\s*(\"[\\w.-]+\\.json\")|\\bcreate\\w*\\(\\s*(\"[\\w-]+\"|\\w+)\\s*,\\s*(\\w+)\\s*,");
    private static final Pattern CONSTANT = Pattern.compile("String (\\w+)\\s*=\\s*(\"[^\"]*\")");
    private static final Pattern FILE_NAME = Pattern.compile("\"[\\w.-]+\\.json\"");
    private static final String OWN = "own";
    private static final String GLOBAL = "global";

    @Test
    void theNameOfAStoreTellsAServiceThatCanHaveItsOwnMode() throws IOException {
        Map<String, String> modes = new ServiceConfigAccess(new ResolvedServiceCatalog(config()), config()).storageModes();
        Set<String> withOwnMode = modes.entrySet().stream().filter(service -> OWN.equals(service.getValue()))
                .map(Map.Entry::getKey).collect(Collectors.toCollection(TreeSet::new));
        EmulatorStorageSettings settings = settingsWhereAServicesModeIsItsKey(modes.keySet());

        Map<String, Set<String>> files = storeFilesByService(modes.keySet());
        Set<String> wrong = new TreeSet<>();
        files.forEach((service, names) -> names.forEach(name -> {
            String told = settings.modeOfFile(name);
            if (withOwnMode.contains(service) ? !service.equals(told) : withOwnMode.contains(told)) {
                wrong.add(name + " of " + service + " is taken for one of " + told);
            }
        }));

        assertEquals(Set.of(), wrong);
        assertTrue(withOwnMode.size() > 40, "services with a mode of their own: " + withOwnMode);
        Set<String> unseen = new TreeSet<>(withOwnMode);
        unseen.removeAll(files.keySet());
        // Transcribe puts its names together: transcribe-vocabularies.json and its like, from VocabularyKind.
        assertEquals(Set.of("transcribe"), unseen, "no store file found in the sources");
    }

    private static EmulatorConfig config() {
        Answer<?> ownMode = call -> "mode".equals(call.getMethod().getName())
                ? Optional.of(OWN) : RETURNS_DEEP_STUBS.answer(call);
        EmulatorConfig.ServiceStorageOverrides services = mock(EmulatorConfig.ServiceStorageOverrides.class,
                call -> mock(call.getMethod().getReturnType(), ownMode));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().services()).thenReturn(services);
        when(config.storage().mode()).thenReturn(GLOBAL);
        return config;
    }

    private static EmulatorStorageSettings settingsWhereAServicesModeIsItsKey(Set<String> services) {
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageModes())
                .thenReturn(services.stream().collect(Collectors.toMap(Function.identity(), Function.identity())));
        return new EmulatorStorageSettings(config(), access);
    }

    /** The names the sources open stores under; where the call names a variable, every file name in its class. */
    private static Map<String, Set<String>> storeFilesByService(Set<String> services) throws IOException {
        Map<String, Set<String>> files = new TreeMap<>();
        List<Path> sources;
        try (Stream<Path> all = Files.walk(MainSources.BASE_DIR)) {
            sources = all.filter(path -> path.toString().endsWith(".java")).toList();
        }
        for (Path source : sources) {
            String text = Files.readString(source);
            if (!text.contains("torageFactory")) {
                continue;
            }
            Map<String, String> constants = CONSTANT.matcher(text).results()
                    .collect(Collectors.toMap(match -> match.group(1), match -> match.group(2), (first, last) -> first));
            Matcher store = STORE.matcher(text);
            while (store.find()) {
                boolean named = store.group(1) != null;
                String service = literal(store.group(named ? 1 : 3), constants);
                if (service == null || !services.contains(service)) {
                    continue;
                }
                Set<String> names = files.computeIfAbsent(service, key -> new TreeSet<>());
                String file = literal(store.group(named ? 2 : 4), constants);
                if (file != null) {
                    names.add(file);
                } else {
                    FILE_NAME.matcher(text).results().forEach(name -> names.add(literal(name.group(), constants)));
                }
            }
        }
        return files;
    }

    private static String literal(String argument, Map<String, String> constants) {
        String value = argument.startsWith("\"") ? argument : constants.get(argument);
        return value == null ? null : value.substring(1, value.length() - 1);
    }
}
