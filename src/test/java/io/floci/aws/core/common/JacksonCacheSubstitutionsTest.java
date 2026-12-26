package io.floci.aws.core.common;

import com.oracle.svm.core.annotate.RecomputeFieldValue;
import com.oracle.svm.core.annotate.TargetClass;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URISyntaxException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.jar.JarFile;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Requires a substitution in {@link JacksonCacheSubstitutions} for every lock Jackson keeps in a field, so that no
 * parse made while the native image is built can lead the heap scan to the builder thread that holds one.
 *
 * <p>The JVM does not apply the substitutions, so this checks that they are declared and match Jackson's fields, not
 * what {@code native-image} does with them.
 */
class JacksonCacheSubstitutionsTest {

    /** One class of each jar that parses or binds, for Jackson 3 and for Jackson 2. */
    private static final List<String> JACKSON_JARS = List.of(
            "tools.jackson.core.JsonParser",
            "tools.jackson.databind.ObjectMapper",
            "tools.jackson.dataformat.yaml.YAMLMapper",
            "tools.jackson.dataformat.cbor.CBORMapper",
            "com.fasterxml.jackson.core.JsonParser",
            "com.fasterxml.jackson.databind.ObjectMapper",
            "com.fasterxml.jackson.dataformat.yaml.YAMLMapper");

    /** Taken only when the com.fasterxml.jackson.core.util.BufferRecyclers.trackReusableBuffers property is set. */
    private static final String UNUSED_LOCK =
            "com.fasterxml.jackson.core.util.ThreadLocalBufferManager.RELEASE_LOCK: ReentrantLock";

    @Test
    void everyLockJacksonKeepsInAFieldIsReplacedInTheNativeImage() throws Exception {
        Set<String> locks = new TreeSet<>();
        for (String jarClass : JACKSON_JARS) {
            locks.addAll(lockFields(jarOf(jarClass)));
        }
        locks.remove(UNUSED_LOCK);

        assertEquals(String.join("\n", locks), String.join("\n", replacedLocks()));
    }

    private static Set<String> lockFields(Path jar) throws IOException, ClassNotFoundException {
        List<String> classNames;
        try (JarFile file = new JarFile(jar.toFile())) {
            classNames = file.stream()
                    .map(entry -> entry.getName())
                    .filter(name -> name.endsWith(".class") && !name.startsWith("META-INF/")
                            && !name.equals("module-info.class"))
                    .map(name -> name.substring(0, name.length() - ".class".length()).replace('/', '.'))
                    .toList();
        }
        Set<String> fields = new TreeSet<>();
        for (String className : classNames) {
            for (Field field : load(className).getDeclaredFields()) {
                if (Lock.class.isAssignableFrom(field.getType())
                        || ReadWriteLock.class.isAssignableFrom(field.getType())) {
                    fields.add(describe(className, field));
                }
            }
        }
        return fields;
    }

    /** The fields the substitutions give a new {@link ReentrantLock}, described as the target's. */
    private static Set<String> replacedLocks() throws IOException, URISyntaxException, ClassNotFoundException {
        String packageName = JacksonCacheSubstitutions.class.getPackageName();
        Path directory = jarOf(JacksonCacheSubstitutions.class.getName()).resolve(packageName.replace('.', '/'));
        Set<String> fields = new TreeSet<>();
        try (DirectoryStream<Path> classFiles = Files.newDirectoryStream(directory, "Target_*.class")) {
            for (Path classFile : classFiles) {
                String fileName = classFile.getFileName().toString();
                Class<?> substitution = load(packageName + "."
                        + fileName.substring(0, fileName.length() - ".class".length()));
                String target = substitution.getAnnotation(TargetClass.class).className();
                fields.addAll(Arrays.stream(substitution.getDeclaredFields())
                        .filter(JacksonCacheSubstitutionsTest::getsANewLock)
                        .map(field -> describe(target, field))
                        .collect(Collectors.toSet()));
            }
        }
        return fields;
    }

    private static String describe(String className, Field field) {
        return className + "." + field.getName() + ": " + field.getType().getSimpleName();
    }

    private static boolean getsANewLock(Field field) {
        RecomputeFieldValue recompute = field.getAnnotation(RecomputeFieldValue.class);
        return recompute != null && recompute.kind() == RecomputeFieldValue.Kind.NewInstance
                && recompute.declClass() == ReentrantLock.class;
    }

    private static Path jarOf(String className) throws ClassNotFoundException, URISyntaxException {
        return Path.of(load(className).getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static Class<?> load(String className) throws ClassNotFoundException {
        return Class.forName(className, false, JacksonCacheSubstitutionsTest.class.getClassLoader());
    }
}
