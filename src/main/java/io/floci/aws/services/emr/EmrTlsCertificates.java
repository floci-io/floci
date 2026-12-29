package io.floci.aws.services.emr;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.CertificateMaterialException;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;
import io.floci.core.docker.RetryingTarCopier;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * The TLS certificates a security configuration's in-transit encryption gives a cluster's nodes from a zip file in
 * S3, its PEM ones: "Two artifacts are required within the zip file: privateKey.pem and certificateChain.pem. A third
 * file, trustedCertificates.pem, is optional" (Management Guide, "Create a security configuration"). A node holds them
 * as key stores in EMR's folder of them, where its {@code keystore-thrift.jks} is (Release Guide, Amazon EMR 7.3.0),
 * named by the {@code ssl-server.xml} and {@code ssl-client.xml} of its Hadoop configuration, where EMR's users read
 * them: "reference /etc/hadoop/conf/ssl-server.xml to find the TRUSTSTORE_PATH and TRUSTSTORE_PASSWORD parameter
 * values using configuration ssl.server.truststore.location and ssl.server.truststore.password" (Release Guide,
 * "In-transit encryption in HiveServer2").
 */
final class EmrTlsCertificates {

    static final String PRIVATE_KEY = "privateKey.pem";
    static final String CERTIFICATE_CHAIN = "certificateChain.pem";
    static final String TRUSTED_CERTIFICATES = "trustedCertificates.pem";
    /** The folder of a node's key stores, which holds the ssl-server.xml and ssl-client.xml naming them too. */
    static final String FOLDER = EmrServerlessSparkRunner.SECURITY_CONF;
    static final String KEY_STORE = FOLDER + "/keystore.jks";
    /**
     * A copy of the key store, with its password, which a cluster's Hive metastore serves TLS with from emr-7.3.0
     * (EmrService#HIVE_METASTORE_SSL) and its clients trust, as Java trusts the certificate of a key entry: the file
     * the Release Guide has Spark trust on emr-7.3.0, "spark.hadoop.hive.metastore.truststore.path":
     * "/usr/share/aws/emr/security/conf/keystore-thrift.jks", with no password ("Amazon EMR 7.3.0 release notes",
     * known issues).
     */
    static final String THRIFT_KEY_STORE = FOLDER + "/keystore-thrift.jks";
    static final String TRUST_STORE = FOLDER + "/truststore.jks";
    static final String SSL_SERVER = FOLDER + "/ssl-server.xml";
    static final String SSL_CLIENT = FOLDER + "/ssl-client.xml";
    /**
     * A shell function, {@code ssl_server <key>}, that prints the value of the property {@code ssl.server.<key>} of the
     * ssl-server.xml in a node's Hadoop configuration, where a run has it ({@link #writeOnRun}), its name and value on
     * lines of their own, as {@link #siteFile} writes them, read with the Release Guide's commands for a HiveServer2
     * client on the primary node: "TRUSTSTORE_PATH=$(sed -n '/ssl.server.truststore.location/,+2p'
     * /etc/hadoop/conf/ssl-server.xml | awk -F "[><]" '/value/{print $3}')" ("In-transit encryption in HiveServer2").
     */
    static final String SSL_SERVER_READER = """
            ssl_server() {
              sed -n "/ssl.server.$1/,+2p" %s | awk -F "[><]" '/value/{print $3}'
            }
            """.formatted(EmrServerlessSparkRunner.HADOOP_CONF + "/ssl-server.xml");
    /**
     * The Spark properties a node's Spark History Server serves TLS with where it does (EmrService#SPARK_HISTORY_SSL):
     * Spark's {@code historyServer} settings of the key stores its ssl-server.xml names. They hold the stores'
     * passwords, as ssl-server.xml does, and are read as it is, by the node's daemons, which run as hadoop.
     */
    static final String SPARK_HISTORY = FOLDER + "/spark-history-ssl.conf";
    /**
     * The Hive properties a cluster's Hive serves and reaches TLS with where it does ({@link #hive}), which the
     * hive-site.xml of a Hive on the cluster includes ({@link EmrServerlessSparkRunner}). It holds the stores'
     * passwords, as ssl-server.xml does.
     */
    static final String HIVE = EmrServerlessSparkRunner.HIVE_SSL_SITE;
    /**
     * The folder where a node keeps the zip file's own PEM files, which AWS's error for a private key it cannot read
     * names (KEY_NOT_READ), for a server of the node's that reads PEM files, as Floci's Tez UI does. The key is
     * root's alone, but on a primary node whose Tez UI serves HTTPS, which makes it its daemons' user's
     * ({@link EmrClusterStorage}).
     */
    static final String PEM_FOLDER = "/emr/instance-controller/emr-encryption";
    static final String PEM_PRIVATE_KEY = PEM_FOLDER + "/" + PRIVATE_KEY;
    static final String PEM_CERTIFICATE_CHAIN = PEM_FOLDER + "/" + CERTIFICATE_CHAIN;
    // Each ssl-server.xml property naming a key store, and the setting of Spark's historyServer namespace that does.
    private static final Map<String, String> SPARK_HISTORY_KEYS = sparkHistoryKeys();
    // AWS's words for a private key it cannot read, such as one a passphrase protects: "the cluster fails to start
    // with an error similar to Failed to read the private key from /emr/instance-controller/emr-encryption/
    // privateKey.pem" (Management Guide, "Using PEM certificates").
    static final String KEY_NOT_READ = "Failed to read the private key from " + PEM_PRIVATE_KEY;
    // "If a zip file is specified, it must contain files named exactly privateKey.pem and certificateChain.pem"
    // (Management Guide, "Create a security configuration"); AWS gives no words for one that does not.
    private static final String FILES_MISSING =
            "The zip file %s must contain files named exactly privateKey.pem and certificateChain.pem";
    private static final String CERTIFICATES_NOT_READ = "The %s of the zip file %s %s";
    private static final String KEY_NOT_PAIRED =
            "The privateKey.pem of the zip file %s is not the key of the first certificate of its certificateChain.pem";
    private static final String NOT_A_ZIP = "The certificates %s are not a zip file";
    private static final String ZIP_TOO_LARGE = "The certificates %s are larger than %d bytes";
    private static final String FILES_TOO_LARGE = "The files of the zip file %s are larger than %d bytes";
    // A zip file of PEM certificates is a few kilobytes; one larger than this, or whose files inflate past it, all of
    // them counted, is not read on.
    static final int MAX_BYTES = 1024 * 1024;
    private static final String STORE_TYPE = "jks";
    private static final String KEY_ALIAS = "emr";
    private static final List<String> FILES = List.of(PRIVATE_KEY, CERTIFICATE_CHAIN, TRUSTED_CERTIFICATES);

    private EmrTlsCertificates() {
    }

    /**
     * A node's key stores, made from the certificates, the trust store null where there is none, the properties of the
     * ssl-server.xml and ssl-client.xml that name them, the zip file's privateKey.pem and certificateChain.pem, the
     * password of the key store and its key, and that of the trust store, null with it, which the cluster's
     * {@code hadoop-ssl-server} and {@code hadoop-ssl-client} may not name.
     */
    record Stores(byte[] keyStore, byte[] trustStore, Map<String, String> sslServer, Map<String, String> sslClient,
                  String privateKey, String certificateChain, String keyPassword, String trustPassword) {
    }

    /**
     * The key stores the certificates in {@code zip}, read from {@code location}, give a node, each with a password of
     * its own, which its ssl-server.xml properties name, its ssl-client.xml ones the trust store alone, the cluster's
     * {@code hadoop-ssl-server} properties, {@code sslServer}, and {@code hadoop-ssl-client} ones, {@code sslClient},
     * over them. Its key store holds the private key with the certificate chain, its trust store the trusted
     * certificates. Without trustedCertificates.pem there is no trust store, and the node trusts Java's own
     * authorities, which the guide has in mind as it recommends the file for a certificate "that isn't signed by the
     * the Java default trusted root certification authority (CA)" ("Using PEM certificates").
     *
     * @throws IllegalArgumentException where the files are not there or cannot be read, with AWS's words for a private
     *                                  key it cannot read (KEY_NOT_READ)
     */
    static Stores stores(String location, byte[] zip, Map<String, String> sslServer, Map<String, String> sslClient) {
        checkSize(location, zip.length);
        Map<String, String> files = files(location, zip);
        if (!files.containsKey(PRIVATE_KEY) || !files.containsKey(CERTIFICATE_CHAIN)) {
            throw new IllegalArgumentException(FILES_MISSING.formatted(location));
        }
        PrivateKey key;
        try {
            key = Pem.readPrivateKey(files.get(PRIVATE_KEY));
        } catch (CertificateMaterialException e) {
            throw new IllegalArgumentException(KEY_NOT_READ, e);
        }
        List<X509Certificate> chain = certificates(location, CERTIFICATE_CHAIN, files);
        if (!isPair(key, chain.get(0))) {
            throw new IllegalArgumentException(KEY_NOT_PAIRED.formatted(location));
        }
        List<X509Certificate> trusted = files.containsKey(TRUSTED_CERTIFICATES)
                ? certificates(location, TRUSTED_CERTIFICATES, files) : null;
        String keyPassword = password();
        String trustPassword = trusted != null ? password() : null;
        byte[] keyStore = store(keyPassword, keys -> keys.setKeyEntry(KEY_ALIAS, key, keyPassword.toCharArray(),
                chain.toArray(new X509Certificate[0])));
        byte[] trustStore = trusted == null ? null : store(trustPassword, trust -> {
            for (int i = 0; i < trusted.size(); i++) {
                trust.setCertificateEntry("trusted-" + i, trusted.get(i));
            }
        });
        Map<String, String> server = new LinkedHashMap<>();
        server.put("ssl.server.keystore.type", STORE_TYPE);
        server.put("ssl.server.keystore.location", KEY_STORE);
        server.put("ssl.server.keystore.password", keyPassword);
        server.put("ssl.server.keystore.keypassword", keyPassword);
        // A client needs no key store: Hadoop's servers ask for no client certificate unless told to.
        Map<String, String> client = new LinkedHashMap<>();
        if (trustStore != null) {
            putTrustStore(server, "ssl.server.", trustPassword);
            putTrustStore(client, "ssl.client.", trustPassword);
        }
        server.putAll(sslServer);
        client.putAll(sslClient);
        return new Stores(keyStore, trustStore, Collections.unmodifiableMap(server),
                Collections.unmodifiableMap(client), files.get(PRIVATE_KEY), files.get(CERTIFICATE_CHAIN), keyPassword,
                trustPassword);
    }

    /**
     * The S3 object a security configuration's {@code S3Object} names: "The format can be a path (for example,
     * s3://MyConfig/artifacts/CertFiles.zip) or an ARN (for example, arn:aws:s3:::Code/MyCertProvider.jar)" (Management
     * Guide, "Create a security configuration").
     *
     * @throws IllegalArgumentException where it names no object, or is empty, as for a PEM provider with no
     *                                  {@code S3Object}, which "must be a reference to the location in Amazon S3 of a
     *                                  zip file"
     */
    static S3Uri object(String location) {
        if (location.isEmpty()) {
            throw new IllegalArgumentException("The PEM certificates of the security configuration name no S3Object");
        }
        AwsArnUtils.S3ObjectRef arn = AwsArnUtils.parseS3ObjectArn(location);
        S3Uri object = arn != null ? new S3Uri(arn.bucket(), arn.key())
                : S3Uri.isS3(location) ? S3Uri.parseAnyScheme(location) : null;
        if (object == null || object.key().isEmpty() || object.key().endsWith("/")) {
            throw new IllegalArgumentException("The certificates " + location + " name no object in S3");
        }
        return object;
    }

    /**
     * Writes {@code stores} to {@code out} as a tar archive extracted at a node's root, in FOLDER, and the PEM files in
     * PEM_FOLDER.
     */
    static void write(Stores stores, OutputStream out) throws IOException {
        write(stores, out, false);
    }

    /**
     * Writes {@code stores} to {@code out} as {@link #write} does, for the container of a run on the cluster, as on
     * EMR it runs on the primary node, with the ssl-server.xml and ssl-client.xml in the Hadoop configuration of its
     * image as well, where EMR's users read them ({@link EmrServerlessSparkRunner#HADOOP_CONF}).
     */
    static void writeOnRun(Stores stores, OutputStream out) throws IOException {
        write(stores, out, true);
    }

    /**
     * Writes the zip file's own PEM files of {@code stores} to {@code out} as a tar archive extracted at the root of
     * the container of a server beside a node, in PEM_FOLDER, the key root's alone, as the server reads them on EMR's
     * node ({@link ClusterStorage.Sidecar#certificates}).
     */
    static void writePem(Stores stores, OutputStream out) throws IOException {
        try (TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(out)) {
            putFolders(tar, pemFolders());
            putPem(tar, stores);
        }
    }

    /**
     * Writes the key store and trust store of {@code stores} to {@code out} as a tar archive extracted at the root of a
     * query engine's container, in FOLDER, as EMR's engine reads them on the node it runs on.
     */
    static void writeOnEngine(Stores stores, OutputStream out) throws IOException {
        try (TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(out)) {
            putStores(tar, stores, List.of(), List.of(KEY_STORE));
        }
    }

    private static void write(Stores stores, OutputStream out, boolean onRun) throws IOException {
        try (TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(out)) {
            putStores(tar, stores, pemFolders(), List.of(KEY_STORE, THRIFT_KEY_STORE));
            RetryingTarCopier.putEntry(tar, SSL_SERVER.substring(1), siteFile(stores.sslServer()), 0644);
            RetryingTarCopier.putEntry(tar, SSL_CLIENT.substring(1), siteFile(stores.sslClient()), 0644);
            RetryingTarCopier.putEntry(tar, SPARK_HISTORY.substring(1),
                    propertiesFile(sparkHistory(stores.sslServer())), 0644);
            RetryingTarCopier.putEntry(tar, HIVE.substring(1), siteFile(hive(stores)), 0644);
            putPem(tar, stores);
            if (onRun) {
                String conf = EmrServerlessSparkRunner.HADOOP_CONF.substring(1);
                RetryingTarCopier.putEntry(tar, conf + SSL_SERVER.substring(FOLDER.length()),
                        siteFile(stores.sslServer()), 0644);
                RetryingTarCopier.putEntry(tar, conf + SSL_CLIENT.substring(FOLDER.length()),
                        siteFile(stores.sslClient()), 0644);
            }
        }
    }

    // Puts FOLDER, then the other folders, the key store of stores at each of keyStores, and its trust store, in tar.
    private static void putStores(TarArchiveOutputStream tar, Stores stores, List<String> folders,
                                  List<String> keyStores) throws IOException {
        String folder = FOLDER.substring(1);
        List<String> made = new ArrayList<>(List.of(folder.substring(0, folder.lastIndexOf('/')), folder));
        made.addAll(folders);
        putFolders(tar, made);
        for (String keyStore : keyStores) {
            RetryingTarCopier.putEntry(tar, keyStore.substring(1), stores.keyStore(), 0644);
        }
        if (stores.trustStore() != null) {
            RetryingTarCopier.putEntry(tar, TRUST_STORE.substring(1), stores.trustStore(), 0644);
        }
    }

    // PEM_FOLDER and the folders above it, as a tar archive names them.
    private static List<String> pemFolders() {
        String pemFolder = PEM_FOLDER.substring(1);
        return List.of(pemFolder.substring(0, pemFolder.indexOf('/')),
                pemFolder.substring(0, pemFolder.lastIndexOf('/')), pemFolder);
    }

    // Puts folders, each a tar archive's name of one, in tar.
    private static void putFolders(TarArchiveOutputStream tar, List<String> folders) throws IOException {
        for (String name : folders) {
            TarArchiveEntry entry = new TarArchiveEntry(name + "/", TarArchiveEntry.LF_DIR);
            entry.setMode(0755);
            tar.putArchiveEntry(entry);
            tar.closeArchiveEntry();
        }
    }

    // Puts the zip file's own PEM files of stores in PEM_FOLDER, the key root's alone, in tar.
    private static void putPem(TarArchiveOutputStream tar, Stores stores) throws IOException {
        RetryingTarCopier.putEntry(tar, PEM_PRIVATE_KEY.substring(1),
                stores.privateKey().getBytes(StandardCharsets.UTF_8), 0600);
        RetryingTarCopier.putEntry(tar, PEM_CERTIFICATE_CHAIN.substring(1),
                stores.certificateChain().getBytes(StandardCharsets.UTF_8), 0644);
    }

    /**
     * The Spark History Server's TLS settings on a node whose ssl-server.xml has {@code sslServer}: on, with the key
     * stores, their passwords and types it names.
     */
    static Map<String, String> sparkHistory(Map<String, String> sslServer) {
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put(EmrService.SPARK_HISTORY_SSL, "true");
        SPARK_HISTORY_KEYS.forEach((property, setting) -> {
            if (sslServer.containsKey(property)) {
                settings.put(setting, sslServer.get(property));
            }
        });
        return settings;
    }

    /**
     * The TLS settings of a cluster's Hive on a node with {@code stores}, each used only where its hive-site turns that
     * TLS on: HiveServer2's key store, the one its ssl-server.xml names, and its password, for its Thrift service and
     * its web interface; its metastore's, {@link #THRIFT_KEY_STORE}; and the trust store of the metastore's clients,
     * the same file, with the password the Hive client needs to open it. Hive opens a store and its key with the one
     * password, as Floci's are made.
     */
    static Map<String, String> hive(Stores stores) {
        Map<String, String> sslServer = stores.sslServer();
        Map<String, String> settings = new LinkedHashMap<>();
        for (String prefix : List.of("hive.server2.", "hive.server2.webui.")) {
            if (sslServer.containsKey("ssl.server.keystore.location")) {
                settings.put(prefix + "keystore.path", sslServer.get("ssl.server.keystore.location"));
            }
            if (sslServer.containsKey("ssl.server.keystore.password")) {
                settings.put(prefix + "keystore.password", sslServer.get("ssl.server.keystore.password"));
            }
        }
        for (String store : List.of("hive.metastore.keystore.", "hive.metastore.truststore.")) {
            settings.put(store + "path", THRIFT_KEY_STORE);
            settings.put(store + "password", stores.keyPassword());
        }
        return settings;
    }

    // Spark reads its properties files as java.util.Properties, whose own escaping this keeps.
    private static byte[] propertiesFile(Map<String, String> settings) {
        Properties properties = new Properties();
        properties.putAll(settings);
        StringWriter out = new StringWriter();
        try {
            properties.store(out, null);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static Map<String, String> sparkHistoryKeys() {
        Map<String, String> keys = new LinkedHashMap<>();
        String spark = EmrService.SPARK_HISTORY_SSL_PREFIX;
        keys.put("ssl.server.keystore.location", spark + "keyStore");
        keys.put("ssl.server.keystore.password", spark + "keyStorePassword");
        keys.put("ssl.server.keystore.keypassword", spark + "keyPassword");
        keys.put("ssl.server.keystore.type", spark + "keyStoreType");
        keys.put("ssl.server.truststore.location", spark + "trustStore");
        keys.put("ssl.server.truststore.password", spark + "trustStorePassword");
        keys.put("ssl.server.truststore.type", spark + "trustStoreType");
        return Collections.unmodifiableMap(keys);
    }

    /**
     * A Hadoop {@code *-site.xml} of {@code properties}, as its bytes, laid out as Hadoop's own are, each property's
     * name and value on lines of their own, which AWS's commands for reading the trust store out of ssl-server.xml
     * take it to have: {@code sed -n '/ssl.server.truststore.location/,+2p' /etc/hadoop/conf/ssl-server.xml | awk -F
     * "[><]" '/value/{print $3}'} (Release Guide, "In-transit encryption in HiveServer2").
     */
    static byte[] siteFile(Map<String, String> properties) {
        StringBuilder file = new StringBuilder("<?xml version=\"1.0\"?>\n<configuration>\n");
        properties.forEach((name, value) -> file.append("<property>\n  <name>").append(XmlBuilder.escape(name))
                .append("</name>\n  <value>").append(XmlBuilder.escape(value)).append("</value>\n</property>\n"));
        return file.append("</configuration>\n").toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * A placeholder, in a server's configuration file, for the value of the node's {@code ssl-server.xml} property
     * {@code ssl.server.<key>}, which the server's command fills ({@link #sslServerFiller}).
     */
    static String sslServerPlaceholder(String key) {
        return "@ssl.server." + key + "@";
    }

    /**
     * A server's settings for HTTPS: {@code property} {@code true}, then each of {@code keyStoreSettings}, a setting of
     * the server's by the key of the node's {@code ssl-server.xml} whose value it takes, as that key's placeholder
     * ({@link #sslServerPlaceholder}), in that order.
     */
    static Map<String, String> httpsSettings(String property, Map<String, String> keyStoreSettings) {
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put(property, "true");
        keyStoreSettings.forEach((setting, key) -> settings.put(setting, sslServerPlaceholder(key)));
        return Collections.unmodifiableMap(settings);
    }

    /**
     * The lines of a server's command that fill, where the shell variable {@code tlsVariable} is set, each placeholder
     * of {@code keys} ({@link #sslServerPlaceholder}) in the shell variable {@code variable}, a configuration file's
     * text, with the value of the node's {@code ssl-server.xml} ({@link #SSL_SERVER_READER}), as written there, so in
     * that file's escaping, which a configuration file in XML reads as that file does.
     */
    static String sslServerFiller(String variable, String tlsVariable, Collection<String> keys) {
        return SSL_SERVER_READER + """
                if [ -n "${%2$s:-}" ]; then
                  for key in %3$s; do
                    %1$s=${%1$s//"%4$s"/"$(ssl_server "$key")"}
                  done
                fi
                """.formatted(variable, tlsVariable, String.join(" ", keys), sslServerPlaceholder("$key"));
    }

    /**
     * Refuses certificates of {@code size} bytes, the size of their zip file, where it is larger than MAX_BYTES.
     *
     * @throws IllegalArgumentException where it is
     */
    static void checkSize(String location, long size) {
        if (size > MAX_BYTES) {
            throw new IllegalArgumentException(ZIP_TOO_LARGE.formatted(location, MAX_BYTES));
        }
    }

    // The files of the zip file that are among FILES, by name: those at its top, named exactly so. Every file is read,
    // so that what it inflates to is counted, up to MAX_BYTES in all.
    private static Map<String, String> files(String location, byte[] zip) {
        Map<String, String> files = new HashMap<>();
        boolean anyEntry = false;
        int left = MAX_BYTES;
        try (ZipInputStream entries = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry entry = entries.getNextEntry(); entry != null; entry = entries.getNextEntry()) {
                anyEntry = true;
                byte[] bytes = entries.readNBytes(left + 1);
                if (bytes.length > left) {
                    throw new IllegalArgumentException(FILES_TOO_LARGE.formatted(location, MAX_BYTES));
                }
                left -= bytes.length;
                if (!entry.isDirectory() && FILES.contains(entry.getName())) {
                    files.put(entry.getName(), new String(bytes, StandardCharsets.UTF_8));
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException(NOT_A_ZIP.formatted(location), e);
        }
        if (!anyEntry) {
            throw new IllegalArgumentException(NOT_A_ZIP.formatted(location));
        }
        return files;
    }

    // Whether key is the private key of certificate, the first of a chain, as a TLS server's must be; a key of another
    // algorithm is not.
    private static boolean isPair(PrivateKey key, X509Certificate certificate) {
        try {
            return Pem.isPair(key, certificate.getPublicKey());
        } catch (Exception e) {
            return false;
        }
    }

    private static List<X509Certificate> certificates(String location, String name, Map<String, String> files) {
        try {
            return Pem.parseCertificates(files.get(name));
        } catch (CertificateMaterialException e) {
            throw new IllegalArgumentException(CERTIFICATES_NOT_READ.formatted(name, location, e.getMessage()), e);
        }
    }

    // The properties naming a node's trust store, each with that prefix.
    private static void putTrustStore(Map<String, String> properties, String prefix, String password) {
        properties.put(prefix + "truststore.type", STORE_TYPE);
        properties.put(prefix + "truststore.location", TRUST_STORE);
        properties.put(prefix + "truststore.password", password);
    }

    // A store's password, random, of letters, digits, '-' and '_'.
    private static String password() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private interface StoreFiller {
        void fill(KeyStore store) throws GeneralSecurityException;
    }

    // A new JKS store, filled, as the bytes of its file, with that password.
    private static byte[] store(String password, StoreFiller filler) {
        try {
            KeyStore store = KeyStore.getInstance(STORE_TYPE.toUpperCase(Locale.ROOT));
            store.load(null, null);
            filler.fill(store);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            store.store(out, password.toCharArray());
            return out.toByteArray();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not make a key store: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
