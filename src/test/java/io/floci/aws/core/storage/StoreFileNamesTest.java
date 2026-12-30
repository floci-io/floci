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
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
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

    /** A service and the name of its file side by side, whatever call they are handed to. */
    private static final Pattern NAMED = Pattern.compile("(\"[\\w-]+\"|[\\w.]+)\\s*,\\s*(\"[\\w.-]+\\.json\")");
    /** The service and the file of a call that opens a store. */
    private static final Pattern OPENED = Pattern.compile("(?:[sS]torageFactory|\\bfactory|\\bstorage)\\s*\\.\\s*"
            + "(?:<[^()]*>\\s*)?create(?:Global|Partitioned|Regional|Scoped|Unscoped)?"
            + "\\(\\s*([^,;]+?)\\s*,\\s*([^,;]+?)\\s*,");
    private static final Pattern CONSTANT = Pattern.compile("String (\\w+)\\s*=\\s*(\"[^\"]*\")");
    private static final Pattern VARIABLE = Pattern.compile("[\\w.]+");
    private static final Pattern FILE_NAME = Pattern.compile("\"[\\w.-]+\\.json\"");
    private static final String OWN = "own";
    private static final String GLOBAL = "global";

    @Test
    void theNameOfAStoreTellsAServiceThatCanHaveItsOwnMode() throws IOException {
        Map<String, String> modes = new ServiceConfigAccess(new ResolvedServiceCatalog(config()), config()).storageModes();
        Set<String> withOwnMode = modes.entrySet().stream().filter(service -> OWN.equals(service.getValue()))
                .map(Map.Entry::getKey).collect(Collectors.toCollection(TreeSet::new));
        EmulatorStorageSettings settings = settingsWhereAServicesModeIsItsKey(modes.keySet());

        Stores stores = storesInTheSources(modes.keySet());
        Set<String> wrong = new TreeSet<>();
        stores.files().forEach((service, names) -> names.forEach(name -> {
            String told = settings.modeOfFile(name);
            if (withOwnMode.contains(service) ? !service.equals(told) : withOwnMode.contains(told)) {
                wrong.add(name + " of " + service + " is taken for one of " + told);
            }
        }));

        assertEquals(Set.of(), wrong);
        assertTrue(withOwnMode.size() > 40, "services with a mode of their own: " + withOwnMode);
        Set<String> unseen = new TreeSet<>(withOwnMode);
        unseen.removeAll(stores.files().keySet());
        // VocabularyKindTest looks at the names that Transcribe puts together.
        assertEquals(Set.of("transcribe"), unseen, "no store file found in the sources");
        assertEquals(Set.of("VocabularyService", "RegionScopedStorage", "StorageFactory"), stores.unread(),
                "the names of a further class here need a case of their own, as Transcribe's have");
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

    /**
     * The files of the stores by service, and the classes that open one under a name that this cannot read. Where a
     * call names a variable, every file name in its class counts.
     */
    private record Stores(Map<String, Set<String>> files, Set<String> unread) {}

    private static Stores storesInTheSources(Set<String> services) throws IOException {
        Map<Path, String> sources = new TreeMap<>();
        Map<String, String> constants = new HashMap<>();
        try (Stream<Path> all = Files.walk(MainSources.BASE_DIR)) {
            for (Path source : all.filter(path -> path.toString().endsWith(".java")).toList()) {
                String text = Files.readString(source);
                CONSTANT.matcher(text).results()
                        .forEach(match -> constants.putIfAbsent(type(source) + "." + match.group(1), match.group(2)));
                if (text.contains("torageFactory")) {
                    sources.put(source, text);
                }
            }
        }
        Stores stores = new Stores(new TreeMap<>(), new TreeSet<>());
        sources.forEach((source, text) -> {
            String type = type(source);
            NAMED.matcher(text).results().forEach(named -> {
                String service = literal(named.group(1), type, constants);
                if (service != null && services.contains(service)) {
                    stores.files().computeIfAbsent(service, key -> new TreeSet<>())
                            .add(literal(named.group(2), type, constants));
                }
            });
            OPENED.matcher(text).results().forEach(opened -> {
                String service = literal(opened.group(1), type, constants);
                String file = literal(opened.group(2), type, constants);
                Set<String> names = file != null ? Set.of(file) : FILE_NAME.matcher(text).results()
                        .map(name -> literal(name.group(), type, constants)).collect(Collectors.toSet());
                boolean read = file != null || VARIABLE.matcher(opened.group(2)).matches() && !names.isEmpty();
                if (service == null || !read) {
                    stores.unread().add(type);
                } else if (services.contains(service)) {
                    stores.files().computeIfAbsent(service, key -> new TreeSet<>()).addAll(names);
                }
            });
        });
        return stores;
    }

    private static String type(Path source) {
        return source.getFileName().toString().replace(".java", "");
    }

    private static String literal(String argument, String type, Map<String, String> constants) {
        String value = argument.matches("\"[^\"]*\"") ? argument
                : constants.get(argument.contains(".") ? argument : type + "." + argument);
        return value == null ? null : value.substring(1, value.length() - 1);
    }
}
