package io.floci.aws.services.amplify;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.FileTrees;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.SsrfProtection;
import io.floci.aws.services.amplify.model.Job;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.services.s3.S3ConditionKeys;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLConnection;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Gathers the files a deployment is made of, from wherever its request says they are, and stores its site. */
@ApplicationScoped
public class AmplifySiteFiles {

    private static final Logger LOG = Logger.getLogger(AmplifySiteFiles.class);

    static final String ARTIFACT = "artifacts.zip";

    // Amplify Hosting User Guide, "Amplify Hosting service quotas": manual deploy ZIP file size.
    static final long MAX_BYTES = 5L * 1024 * 1024 * 1024;
    private static final int PAGE_SIZE = 1000;
    private static final int COPY_BUFFER_BYTES = 64 * 1024;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofMinutes(5);
    private static final int MAX_REDIRECTS = 5;
    private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);
    private static final String S3_SCHEME = "s3://";
    private static final String DEFAULT_CONTENT_TYPE = "application/octet-stream";

    /** Types of a site's files the JDK's table has no entry for. */
    private static final Map<String, String> WEB_TYPES = Map.of("mjs", "text/javascript", "map", "application/json",
            "webmanifest", "application/manifest+json", "ico", "image/x-icon", "avif", "image/avif",
            "woff", "font/woff", "woff2", "font/woff2", "ttf", "font/ttf", "otf", "font/otf");

    private final S3Service s3Service;
    private final ServiceCallAuthorizer authorizer;
    private final ZipExtractor zipExtractor;
    private final long maxBytes;

    @Inject
    AmplifySiteFiles(S3Service s3Service, ServiceCallAuthorizer authorizer, ZipExtractor zipExtractor) {
        this(s3Service, authorizer, zipExtractor, MAX_BYTES);
    }

    AmplifySiteFiles(S3Service s3Service, ServiceCallAuthorizer authorizer, ZipExtractor zipExtractor,
                     long maxBytes) {
        this.s3Service = s3Service;
        this.authorizer = authorizer;
        this.zipExtractor = zipExtractor;
        this.maxBytes = maxBytes;
    }

    /** Copies the files of one deployment, which together may hold {@code left} bytes. */
    private static final class Download {
        private long left;
        private int files;

        private Download(long left) {
            this.left = left;
        }

        private void copy(InputStream from, Path to) throws IOException {
            if (++files > ZipExtractor.DEFAULT_MAX_ENTRIES) {
                throw new IOException("The deployment has more than " + ZipExtractor.DEFAULT_MAX_ENTRIES + " files.");
            }
            try (OutputStream out = Files.newOutputStream(to)) {
                byte[] buffer = new byte[COPY_BUFFER_BYTES];
                for (int read = from.read(buffer); read >= 0; read = from.read(buffer)) {
                    left -= read;
                    if (left < 0) {
                        throw new IOException("The files of the deployment are larger than Amplify allows.");
                    }
                    out.write(buffer, 0, read);
                }
            }
        }
    }

    /** An object or a prefix an {@code s3://} URL names. */
    record S3Location(String bucket, String key) {

        static S3Location of(String url) {
            String path = url.substring(S3_SCHEME.length());
            int slash = path.indexOf('/');
            return slash < 0 ? new S3Location(path, "") : new S3Location(path.substring(0, slash),
                    path.substring(slash + 1));
        }
    }

    static boolean isS3(String url) {
        return url.startsWith(S3_SCHEME);
    }

    public boolean exists(String bucket, String key) {
        try {
            s3Service.headObject(bucket, key);
            return true;
        } catch (AwsException e) {
            if (e.getHttpStatus() == 404) {
                return false;
            }
            throw e;
        }
    }

    /** As {@link #exists}, and false for a bucket of another account, whose files are not the caller's to deploy. */
    boolean sourceExists(String bucket, String key) {
        return s3Service.ownsBucket(bucket) && exists(bucket, key);
    }

    /**
     * Whether the policy of the bucket lets Amplify deploy a branch from {@code source}, a prefix when it ends in a
     * slash: read its objects, and list a prefix. The guide's example policy (Amplify Hosting User Guide, "Creating a
     * bucket policy to deploy a static website from S3 using the AWS SDKs") allows the listing on the objects of the
     * prefix, with an empty {@code s3:prefix}, and names the branch by its URL-encoded ARN. A bucket that is not the
     * caller's is not a source at all, whatever its policy says.
     */
    boolean mayRead(S3Location source, String branchArn, String accountId) {
        if (!s3Service.ownsBucket(source.bucket())) {
            return true;
        }
        String partition = s3Service.bucketPartition(source.bucket());
        boolean prefix = source.key().isEmpty() || source.key().endsWith("/");
        String object = S3ResourceArns.object(partition, source.bucket(),
                prefix ? source.key() + AmplifyDeploymentService.INDEX : source.key());
        String bucket = S3ResourceArns.bucket(partition, source.bucket());
        String branch = URLEncoder.encode(branchArn, StandardCharsets.UTF_8);
        return IamAuthorizedActions.grantedTo(AmplifyService.SERVICE, "s3").stream()
                .filter(action -> prefix || S3ResourceArns.isOnObject(action))
                .allMatch(action -> S3ResourceArns.isOnObject(action)
                        ? allows(action, object, branch, accountId, Map.of())
                        : allows(action, object, branch, accountId, S3ConditionKeys.listing(source.bucket(), null))
                        || allows(action, bucket, branch, accountId, S3ConditionKeys.listing(source.bucket(), null)));
    }

    private boolean allows(String action, String resource, String branch, String accountId,
                           Map<String, List<String>> keys) {
        return authorizer.authorize(AmplifyService.SERVICE, action, resource, branch, accountId, keys)
                == Decision.ALLOW;
    }

    private S3Location ownSource(Job job) throws IOException {
        S3Location source = S3Location.of(job.sourceUrl());
        if (!s3Service.ownsBucket(source.bucket())) {
            throw new IOException("The bucket " + source.bucket() + " is not one of the account's.");
        }
        return source;
    }

    /** Puts the job's files in {@code site}, and its zip in {@code zip}, which is made when it was sent none. */
    void gather(Job job, String bucket, Path site, Path zip) throws IOException {
        Download download = new Download(maxBytes);
        if (job.files() != null) {
            Files.createDirectories(site);
            for (String file : job.files()) {
                download(download, bucket, AmplifyJobStore.deployKey(job, file), inside(site, file));
            }
            zip(site, zip);
        } else if (AmplifyDeploymentService.BUCKET_PREFIX.equals(job.sourceUrlType())) {
            Files.createDirectories(site);
            downloadPrefix(download, ownSource(job), site);
            zip(site, zip);
        } else {
            if (job.sourceUrl() == null) {
                download(download, bucket, AmplifyJobStore.deployKey(job, ARTIFACT), zip);
            } else if (isS3(job.sourceUrl())) {
                S3Location source = ownSource(job);
                download(download, source.bucket(), source.key(), zip);
            } else {
                downloadHttp(download, job.sourceUrl(), zip);
            }
            unpack(zip, site);
        }
    }

    private void unpack(Path zip, Path site) throws IOException {
        zipExtractor.extractTo(zip, site, ZipExtractor.DEFAULT_MAX_ENTRIES, maxBytes);
    }

    /**
     * Stores what the zip at {@code zipKey} has under {@code folder}, unless {@code wanted} has turned false once it is
     * unpacked. It may hold {@code maxFiles} files of {@code maxFileBytes} each.
     */
    public void deployZip(String bucket, String zipKey, String folder, int maxFiles, long maxFileBytes,
                          BooleanSupplier wanted) throws IOException {
        deployZip(bucket, zipKey, folder, maxFiles, maxFileBytes, wanted, (unpacked, work) -> unpacked);
    }

    /** Makes the folder with the files to deploy from that of an unpacked zip, in the temporary folder {@code work}. */
    @FunctionalInterface
    public interface Preparation {
        Path siteOf(Path unpacked, Path work) throws IOException;
    }

    /** As above, of what {@code preparation} makes of the zip. The limits are those of the zip. */
    public void deployZip(String bucket, String zipKey, String folder, int maxFiles, long maxFileBytes,
                          BooleanSupplier wanted, Preparation preparation) throws IOException {
        deployMade(bucket, folder, wanted, work -> {
            Path zip = work.resolve(ARTIFACT);
            Path unpacked = work.resolve("unpacked");
            download(new Download(maxBytes), bucket, zipKey, zip);
            unpack(zip, unpacked);
            List<Path> files = filesOf(unpacked);
            if (files.size() > maxFiles) {
                throw new IOException("The upload has more than " + maxFiles + " files.");
            }
            for (Path file : files) {
                if (Files.size(file) > maxFileBytes) {
                    throw new IOException("The file " + nameOf(unpacked, file) + " is larger than " + maxFileBytes
                            + " bytes.");
                }
            }
            return preparation.siteOf(unpacked, work);
        });
    }

    /** Makes the folder with the files to deploy in the temporary folder {@code work}. */
    @FunctionalInterface
    public interface Making {
        Path siteIn(Path work) throws IOException;
    }

    /** Stores what {@code making} makes under {@code folder}, unless {@code wanted} has turned false by then. */
    public void deployMade(String bucket, String folder, BooleanSupplier wanted, Making making) throws IOException {
        Path work = Files.createTempDirectory("floci-amplify-");
        try {
            Path site = making.siteIn(work);
            if (wanted.getAsBoolean()) {
                store(site, bucket, folder);
            }
        } finally {
            try {
                FileTrees.delete(work);
            } catch (IOException e) {
                // The site is stored all the same.
                LOG.warnv(e, "Could not delete the temporary folder {0} of a deployment", work);
            }
        }
    }

    /** The first {@code limit} bytes of an object. */
    public byte[] head(String bucket, String key, int limit) throws IOException {
        try (S3Service.ObjectRead read = s3Service.openObject(bucket, key, null)) {
            return read.body().readNBytes(limit);
        }
    }

    public S3Service.ObjectRead open(String bucket, String key) {
        return s3Service.openObject(bucket, key, null);
    }

    /** Stores the files of {@code site} under {@code prefix}, and answers how many there are. */
    int store(Path site, String bucket, String prefix) throws IOException {
        List<Path> files = filesOf(site);
        for (Path file : files) {
            String name = nameOf(site, file);
            storeFile(file, bucket, prefix + name, contentType(name));
        }
        return files.size();
    }

    void storeFile(Path file, String bucket, String key, String contentType) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            s3Service.putObjectFromStream(bucket, key, in, contentType, Map.of());
        }
    }

    static String contentType(String name) {
        String type = URLConnection.guessContentTypeFromName(name);
        return type != null ? type : WEB_TYPES.getOrDefault(
                name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT), DEFAULT_CONTENT_TYPE);
    }

    private void downloadPrefix(Download download, S3Location source, Path site) throws IOException {
        for (String name : namesUnder(source.bucket(), source.key())) {
            download(download, source.bucket(), source.key() + name, inside(site, name));
        }
    }

    /** Writes the files under {@code prefix} to {@code out} as a tar, each named {@code folder} and its path. */
    void tar(String bucket, String prefix, String folder, OutputStream out) throws IOException {
        try (TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(out)) {
            for (String name : namesUnder(bucket, prefix)) {
                try (S3Service.ObjectRead read = open(bucket, prefix + name)) {
                    TarArchiveEntry entry = new TarArchiveEntry(folder + name);
                    entry.setSize(read.object().getSize());
                    // S3 keeps no modes, and a server may run programs it brings.
                    entry.setMode(0755);
                    tar.putArchiveEntry(entry);
                    read.body().transferTo(tar);
                    tar.closeArchiveEntry();
                }
            }
        }
    }

    List<String> namesUnder(String bucket, String prefix) {
        List<String> names = new ArrayList<>();
        String token = null;
        do {
            S3Service.ListObjectsResult page =
                    s3Service.listObjectsWithPrefixes(bucket, prefix, null, PAGE_SIZE, token, null);
            for (S3Object object : page.objects()) {
                String name = object.getKey().substring(prefix.length());
                if (!name.isEmpty() && !name.endsWith("/")) {
                    names.add(name);
                }
            }
            token = page.isTruncated() ? page.nextContinuationToken() : null;
        } while (token != null);
        return names;
    }

    /** Copies the object to {@code target}, if there is one. */
    void fetch(String bucket, String key, Path target) throws IOException {
        if (exists(bucket, key)) {
            download(new Download(maxBytes), bucket, key, target);
        }
    }

    private void download(Download download, String bucket, String key, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        try (S3Service.ObjectRead read = s3Service.openObject(bucket, key, null)) {
            download.copy(read.body(), target);
        }
    }

    /** Local and private hosts are fine for an emulator; the metadata address of the host it runs on is not. */
    private static void requireFetchable(URI uri) throws IOException {
        if (uri.getHost() == null || !isHttp(uri.getScheme())) {
            throw new IOException("The sourceUrl does not lead to an HTTP address.");
        }
        for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
            if (SsrfProtection.isMetadataAddress(address)) {
                throw new IOException("The sourceUrl leads to a link-local or metadata address.");
            }
        }
    }

    public static boolean isHttp(String scheme) {
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    private static void downloadHttp(Download download, String url, Path target) throws IOException {
        // Redirects are followed here, so that each address is checked before it is fetched.
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER).build()) {
            URI uri = URI.create(url);
            for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
                requireFetchable(uri);
                HttpRequest request = HttpRequest.newBuilder(uri).timeout(DOWNLOAD_TIMEOUT).GET().build();
                HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream body = response.body()) {
                    if (response.statusCode() == 200) {
                        download.copy(body, target);
                        return;
                    }
                    Optional<String> location = response.headers().firstValue("Location");
                    if (!REDIRECTS.contains(response.statusCode()) || location.isEmpty()) {
                        throw new IOException("The sourceUrl answered HTTP " + response.statusCode() + ".");
                    }
                    uri = uri.resolve(location.get());
                }
            }
            throw new IOException("The sourceUrl redirects too many times.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("The download of the sourceUrl was interrupted.", e);
        }
    }

    /** The path of a file by its name in a request or a bucket, which must not lead out of {@code site}. */
    static Path inside(Path site, String name) throws IOException {
        Path file = site.resolve(name).normalize();
        if (!file.startsWith(site) || file.equals(site)) {
            throw new IOException("The file name " + name + " leads out of the site.");
        }
        return file;
    }

    static void zip(Path site, Path zip) throws IOException {
        try (OutputStream out = Files.newOutputStream(zip); ZipOutputStream entries = new ZipOutputStream(out)) {
            for (Path file : filesOf(site)) {
                entries.putNextEntry(new ZipEntry(nameOf(site, file)));
                Files.copy(file, entries);
                entries.closeEntry();
            }
        }
    }

    static String nameOf(Path site, Path file) {
        return site.relativize(file).toString().replace('\\', '/');
    }

    static List<Path> filesOf(Path site) throws IOException {
        try (Stream<Path> paths = Files.walk(site)) {
            return paths.filter(Files::isRegularFile).sorted().toList();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }
}
