package org.yomgaq.osm;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/** Bulk snapshot download. The downloaded PBF is a cache, never a Git asset. */
public final class Fetcher {
    public static final URI SOURCE = URI.create("https://download.openstreetmap.fr/extracts/russia/volga_federal_district/tatarstan_republic-latest.osm.pbf");
    public static final String LOCAL_NAME = "tatarstan_republic.osm.pbf";
    private static final URI STATE = SOURCE.resolve("tatarstan_republic.state.txt");
    private static final URI MD5 = SOURCE.resolve("tatarstan_republic.osm.pbf.md5");
    private static final String USER_AGENT = "yomgaq/0.1 (Kazan pedestrian accessibility research; https://github.com/Eljah/yomgaq)";

    private Fetcher() {}

    public static Path fetch(Path directory) throws IOException, InterruptedException {
        return fetch(directory, false);
    }

    /** A valid cached snapshot is reused unless refresh is explicitly requested. */
    public static Path fetch(Path directory, boolean refresh) throws IOException, InterruptedException {
        Files.createDirectories(directory);
        Path pbf = directory.resolve(LOCAL_NAME);
        Path checksum = directory.resolve("tatarstan_republic.osm.pbf.md5");
        Path state = directory.resolve("tatarstan_republic.state.txt");
        if (!refresh && Files.isRegularFile(pbf) && Files.isRegularFile(checksum)) {
            try {
                String expected = parseMd5(Files.readString(checksum));
                if (Files.size(pbf) > 0 && digest(pbf, "MD5").equalsIgnoreCase(expected)) {
                    System.out.println("Reusing verified OSM snapshot: " + pbf.getFileName());
                    return pbf;
                }
            } catch (IOException invalidCache) { /* Re-acquire an invalid or unreadable cache. */ }
            System.err.println("Cached OSM snapshot failed checksum; downloading a new snapshot.");
        }
        // A snapshot may be regenerated while downloading. Verify against the checksum
        // fetched immediately before it, and verify that the sidecar stayed unchanged.
        IOException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                String md5Text = readText(MD5);
                String expected = parseMd5(md5Text);
                String stateBefore = readText(STATE);
                Path staging = directory.resolve(LOCAL_NAME + ".snapshot");
                download(SOURCE, staging, expected);
                String md5After = readText(MD5);
                String stateAfter = readText(STATE);
                if (!expected.equalsIgnoreCase(parseMd5(md5After)) || !stateBefore.equals(stateAfter)) {
                    Files.deleteIfExists(staging);
                    throw new IOException("OSM source changed during download; snapshot not committed");
                }
                atomicMove(staging, pbf);
                atomicText(checksum, md5Text);
                atomicText(state, stateBefore);
                Properties manifest = new Properties();
                manifest.setProperty("source", SOURCE.toString());
                manifest.setProperty("downloadedAt", Instant.now().toString());
                manifest.setProperty("bytes", Long.toString(Files.size(pbf)));
                manifest.setProperty("md5", expected);
                manifest.setProperty("sha256", digest(pbf, "SHA-256"));
                Properties replication = new Properties();
                replication.load(new java.io.StringReader(stateBefore));
                manifest.setProperty("osmTimestamp", replication.getProperty("timestamp", "unknown"));
                manifest.setProperty("sequenceNumber", replication.getProperty("sequenceNumber", "unknown"));
                Path manifestPath = directory.resolve("fetch-manifest.properties");
                Path part = partPath(manifestPath);
                try (var out = Files.newOutputStream(part)) {
                    manifest.store(out, "Yomgaq source snapshot provenance");
                }
                atomicMove(part, manifestPath);
                System.out.printf("Verified OSM snapshot: %,d bytes; OSM timestamp %s%n", Files.size(pbf), manifest.getProperty("osmTimestamp"));
                return pbf;
            } catch (IOException ex) {
                last = ex;
                if (attempt < 3) Thread.sleep(attempt * 2000L);
            }
        }
        throw new IOException("Could not acquire a verified OSM snapshot after 3 attempts", last);
    }

    public static Path download(URI source, Path target) throws IOException, InterruptedException {
        return download(source, target, null);
    }

    /** Writes a .part file first; a failed HTTP request or checksum never replaces target. */
    public static Path download(URI source, Path target, String expectedMd5) throws IOException, InterruptedException {
        Path absolute = target.toAbsolutePath();
        Files.createDirectories(absolute.getParent());
        Path part = partPath(absolute);
        Files.deleteIfExists(part);
        HttpRequest request = HttpRequest.newBuilder(source)
                .timeout(Duration.ofMinutes(20)).header("User-Agent", USER_AGENT).GET().build();
        try {
            HttpResponse<Path> response = client(source).send(request, HttpResponse.BodyHandlers.ofFile(part));
            if (response.statusCode() != 200) throw new IOException("Bulk download HTTP " + response.statusCode() + " from " + source.getHost());
            long bytes = Files.size(part);
            if (bytes == 0) throw new IOException("Bulk download returned an empty body");
            var length = response.headers().firstValueAsLong("Content-Length");
            if (length.isPresent() && length.getAsLong() != bytes) throw new IOException("Bulk download length mismatch");
            if (expectedMd5 != null && !digest(part, "MD5").equalsIgnoreCase(expectedMd5)) {
                throw new IOException("Bulk download MD5 mismatch; the partial file was rejected");
            }
            atomicMove(part, absolute);
            return target;
        } finally {
            Files.deleteIfExists(part);
        }
    }

    public static String digest(Path path, String algorithm) throws IOException {
        try {
            MessageDigest hash = MessageDigest.getInstance(algorithm);
            try (InputStream in = Files.newInputStream(path)) {
                byte[] buffer = new byte[1024 * 1024];
                for (int n; (n = in.read(buffer)) >= 0;) if (n > 0) hash.update(buffer, 0, n);
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalArgumentException("Unsupported digest: " + algorithm, e);
        }
    }

    private static String readText(URI source) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(source).timeout(Duration.ofSeconds(90))
                .header("User-Agent", USER_AGENT).GET().build();
        var response = client(source).send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("OSM metadata HTTP " + response.statusCode() + " from " + source.getHost());
        return response.body();
    }

    private static String parseMd5(String text) throws IOException {
        String value = text.strip().split("\\s+", 2)[0];
        if (!value.matches("[0-9a-fA-F]{32}")) throw new IOException("Invalid upstream MD5 sidecar");
        return value.toLowerCase(Locale.ROOT);
    }

    /** Java does not automatically use HTTP(S)_PROXY, so honour the configured proxy. */
    private static HttpClient client(URI uri) {
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NORMAL);
        String host = uri.getHost();
        String noProxy = firstEnv("NO_PROXY", "no_proxy");
        boolean bypass = host != null && ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "::1".equals(host));
        if (noProxy != null && host != null) {
            for (String entry : noProxy.split(",")) {
                String value = entry.strip().split(":", 2)[0];
                if (value.equals("*") || host.equalsIgnoreCase(value) || (value.startsWith(".") && host.endsWith(value))) bypass = true;
            }
        }
        if (!bypass) {
            String configured = "https".equalsIgnoreCase(uri.getScheme())
                    ? firstEnv("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy")
                    : firstEnv("HTTP_PROXY", "http_proxy");
            if (configured != null) {
                URI proxy = URI.create(configured.contains("://") ? configured : "http://" + configured);
                int port = proxy.getPort() < 0 ? 80 : proxy.getPort();
                builder.proxy(ProxySelector.of(new InetSocketAddress(proxy.getHost(), port)));
                if (proxy.getUserInfo() != null) {
                    String[] credentials = proxy.getUserInfo().split(":", 2);
                    builder.authenticator(new java.net.Authenticator() {
                        @Override protected java.net.PasswordAuthentication getPasswordAuthentication() {
                            if (getRequestorType() != RequestorType.PROXY) return null;
                            return new java.net.PasswordAuthentication(credentials[0], (credentials.length > 1 ? credentials[1] : "").toCharArray());
                        }
                    });
                }
            }
        }
        return builder.build();
    }

    private static String firstEnv(String... names) {
        Map<String, String> environment = System.getenv();
        for (String name : names) {
            String value = environment.get(name);
            if (value != null && !value.isBlank()) return value;
        }
        return null;
    }

    private static Path partPath(Path path) { return path.resolveSibling(path.getFileName() + ".part"); }

    private static void atomicText(Path path, String text) throws IOException {
        Path part = partPath(path);
        Files.writeString(part, text);
        atomicMove(part, path);
    }

    static void atomicMove(Path source, Path target) throws IOException {
        try { Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException ex) { Files.move(source, target, StandardCopyOption.REPLACE_EXISTING); }
    }

    /** Standalone helper, useful before the rest of the application has been built. */
    public static void main(String[] args) throws Exception {
        System.out.println(fetch(Path.of(args.length == 0 ? "data" : args[0]), args.length > 1 && "--refresh".equals(args[1])));
    }
}
