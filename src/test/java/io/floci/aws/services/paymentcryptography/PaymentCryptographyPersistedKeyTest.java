package io.floci.aws.services.paymentcryptography;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.paymentcryptography.model.PaymentCryptographyKey;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.StorageJson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A key that is persisted carries what it was written with.
 *
 * <p>The service writes its keys to a file, and a record that names no usage reads back with
 * none: the member of the key has no initialiser, so a file written by an older build, or a
 * file a hand edited, is a key of no purpose. Such a key is refused by the gate on the usage,
 * the way a key of a usage the operation does not serve is.
 */
class PaymentCryptographyPersistedKeyTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    @TempDir
    Path directory;

    /** The factory the last {@link #service} opened: a restart stops it first, as the emulator does. */
    private StorageFactory running;

    @Test
    void aKeyPersistedWithoutAUsageCarriesNoneAndIsRefused() throws Exception {
        // A key the service made, written to the file the service persists to.
        PaymentCryptographyService service = service();
        PaymentCryptographyKey key = service.createKey(REGION, attributes(), modes(), true, true,
                Map.of());

        // The record is written as the key is, so a record that names no usage is a key of
        // no purpose: the member is taken out of the file, the way an older build or a hand
        // would have left it.
        // Stop the first instance before editing the file: its shutdown flush would write the file back.
        stopTheRunningFactory();
        Path file = directory.resolve("payment-cryptography-keys.json");
        String written = Files.readString(file);
        Files.writeString(file, written.replace("\"keyUsage\"", "\"anOlderName\""));

        // A service over the same file is the service after a restart, and it reads the key
        // back with no usage.
        PaymentCryptographyKey reread = service().findKey(REGION, key.getKeyId());
        assertNull(reread.getKeyUsage());

        // The gate on the usage refuses it, the way it refuses a usage the operation does
        // not serve.
        AwsException refused = assertThrows(AwsException.class,
                () -> PaymentCryptographyKeyRules.requireUsage(reread,
                        List.of("TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY"), "encrypt data"));
        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void aKeyPersistedWithoutItsModesCarriesNoneAndMayDoNothing() throws Exception {
        // A key the service made, written to the file the service persists to.
        PaymentCryptographyService service = service();
        PaymentCryptographyKey key = service.createKey(REGION, attributes(), modes(), true, true,
                Map.of());

        // The record is written as the key is, so a record that names no modes is a key of
        // no purpose: the member is emptied in the file, the way an older build or a hand
        // would have left it.
        stopTheRunningFactory();
        Path file = directory.resolve("payment-cryptography-keys.json");
        ObjectMapper mapper = StorageJson.mapper();
        Map<String, Map<String, Object>> records = mapper.readValue(file.toFile(),
                new TypeReference<>() {});
        for (Map<String, Object> record : records.values()) {
            record.put("keyModesOfUse", null);
        }
        mapper.writeValue(file.toFile(), records);

        // A service over the same file is the service after a restart, and it reads the key
        // back with no modes.
        PaymentCryptographyKey reread = service().findKey(REGION, key.getKeyId());
        assertEquals(Map.of(), reread.getKeyModesOfUse());

        // The gate on the modes refuses it, the way it refuses a mode the key does not have.
        AwsException refused = assertThrows(AwsException.class,
                () -> PaymentCryptographyKeyRules.requireMode(reread, "Encrypt", "encrypt data"));
        assertEquals("ValidationException", refused.getErrorCode());
    }

    @AfterEach
    void stopTheRunningFactory() {
        if (running != null) {
            running.shutdownAll();
            running = null;
        }
    }

    /** The service over the persistent files of the directory; a restart stops the running one first. */
    private PaymentCryptographyService service() {
        stopTheRunningFactory();
        running = StorageFactories.open(directory, "persistent", ACCOUNT);
        return new PaymentCryptographyService(running, new RegionResolver(REGION, ACCOUNT),
                new PaymentCryptographyRequestContext(), new CertificateGenerator());
    }

    /** The attributes of an AES-256 data encryption key. */
    private static Map<String, Object> attributes() {
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("KeyAlgorithm", "AES_256");
        attributes.put("KeyClass", "SYMMETRIC_KEY");
        attributes.put("KeyUsage", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY");
        return attributes;
    }

    /** The modes of use of a data encryption key. */
    private static Map<String, Boolean> modes() {
        Map<String, Boolean> modes = new LinkedHashMap<>();
        modes.put("Encrypt", Boolean.TRUE);
        modes.put("Decrypt", Boolean.TRUE);
        return modes;
    }
}
