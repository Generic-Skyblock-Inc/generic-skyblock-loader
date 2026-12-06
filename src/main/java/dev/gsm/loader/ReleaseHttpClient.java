package dev.gsm.loader;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import net.fabricmc.loader.impl.lib.gson.JsonReader;
import net.fabricmc.loader.impl.lib.gson.JsonToken;

final class ReleaseHttpClient {
    static final long MAX_CHECKSUMS_BYTES = 64L * 1024;
    static final long MAX_METADATA_BYTES = 512L * 1024;
    static final long MAX_JAR_BYTES = 32L * 1024 * 1024;
    private static final int MAX_REDIRECTS = 5;
    private static final String RELEASE_TAG_MARKER = "/releases/tag/";

    record ApiAsset(String name, URI downloadUri, String sha256) {}

    record ApiRelease(String tag, boolean draft, boolean prerelease, List<ApiAsset> assets) {}

    private final ReleaseConfig config;

    ReleaseHttpClient(ReleaseConfig config) {
        this.config = config;
    }

    Set<String> downloadHosts() {
        return config.downloadHosts();
    }

    String resolveLatestTag() throws IOException {
        URI current = config.latestReleaseUri();
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            validateUri(current, config.metadataHosts());
            HttpURLConnection connection = openConnection(current, "HEAD", config.metadataReadTimeout(), null);
            try {
                int status = connection.getResponseCode();
                if (status == 405) {
                    connection.disconnect();
                    connection = openConnection(current, "GET", config.metadataReadTimeout(), null);
                    status = connection.getResponseCode();
                }
                if (isRedirect(status)) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || location.isBlank()) {
                        throw new IOException("Release redirect missing Location header");
                    }
                    URI next = current.resolve(location.trim());
                    validateUri(next, config.metadataHosts());
                    String tag = extractTagFromReleaseUri(next);
                    if (tag != null) {
                        AssetSelector.extractModVersion(tag);
                        return tag;
                    }
                    if (hop == MAX_REDIRECTS) {
                        throw new IOException("Too many redirects resolving latest release");
                    }
                    current = next;
                    continue;
                }
                throw new IOException("Expected redirect from latest release endpoint, got HTTP " + status);
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Could not resolve latest release tag");
    }

    String fetchChecksums(String tag) throws IOException {
        URI sumsUri = config.releaseDownloadBaseUri().resolve(tag + "/SHA256SUMS.txt");
        return fetchText(sumsUri, config.downloadHosts(), MAX_CHECKSUMS_BYTES, "text/plain");
    }

    URI releaseAssetUri(String tag, String fileName) {
        if (!ChecksumParser.isSafeFileName(fileName)) {
            throw new IllegalArgumentException("Unsafe asset file name: " + fileName);
        }
        return config.releaseDownloadBaseUri().resolve(tag + "/" + fileName);
    }

    ApiRelease fetchGitHubApiLatest() throws IOException {
        String body = fetchText(
            config.apiLatestReleaseUri(),
            config.metadataHosts(),
            MAX_METADATA_BYTES,
            "application/vnd.github+json"
        );
        return parseApiRelease(body);
    }

    String fetchText(URI uri, Set<String> allowedHosts, long maxBytes, String accept) throws IOException {
        URI current = uri;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            validateUri(current, allowedHosts);
            HttpURLConnection connection = openConnection(current, "GET", config.metadataReadTimeout(), accept);
            try {
                int status = connection.getResponseCode();
                if (isRedirect(status)) {
                    if (hop == MAX_REDIRECTS) {
                        throw new IOException("Too many redirects fetching " + uri);
                    }
                    String location = connection.getHeaderField("Location");
                    if (location == null || location.isBlank()) {
                        throw new IOException("Redirect missing Location header");
                    }
                    current = current.resolve(location.trim());
                    continue;
                }
                if (status != 200) {
                    throw new IOException("HTTP " + status + " fetching " + current);
                }
                long contentLength = connection.getContentLengthLong();
                if (contentLength > maxBytes) {
                    throw new IOException("Response exceeds size limit (" + contentLength + " bytes)");
                }
                try (InputStream input = connection.getInputStream()) {
                    byte[] bytes = input.readNBytes((int) maxBytes + 1);
                    if (bytes.length > maxBytes) {
                        throw new IOException("Response exceeds size limit");
                    }
                    return new String(bytes, StandardCharsets.UTF_8);
                }
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Too many redirects fetching " + uri);
    }

    String downloadToPart(URI uri, Path partFile, long maxBytes) throws IOException {
        URI current = uri;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            validateUri(current, config.downloadHosts());
            HttpURLConnection connection = openConnection(current, "GET", config.downloadReadTimeout(), "application/octet-stream");
            try {
                int status = connection.getResponseCode();
                if (isRedirect(status)) {
                    if (hop == MAX_REDIRECTS) {
                        throw new IOException("Too many redirects downloading " + uri);
                    }
                    String location = connection.getHeaderField("Location");
                    if (location == null || location.isBlank()) {
                        throw new IOException("Download redirect missing Location header");
                    }
                    current = current.resolve(location.trim());
                    continue;
                }
                if (status != 200) {
                    throw new IOException("HTTP " + status + " downloading " + current);
                }
                long contentLength = connection.getContentLengthLong();
                if (contentLength > maxBytes) {
                    throw new IOException("Download exceeds size limit (" + contentLength + " bytes)");
                }
                MessageDigest digest = JarVerifier.newSha256();
                long total = 0L;
                byte[] buffer = new byte[64 * 1024];
                try (InputStream input = connection.getInputStream();
                     OutputStream output = Files.newOutputStream(partFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    int read;
                    while ((read = input.read(buffer)) >= 0) {
                        if (read == 0) {
                            continue;
                        }
                        total += read;
                        if (total > maxBytes) {
                            throw new IOException("Download exceeds size limit");
                        }
                        digest.update(buffer, 0, read);
                        output.write(buffer, 0, read);
                    }
                }
                return HexFormat.of().formatHex(digest.digest());
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Too many redirects downloading " + uri);
    }

    void validateUri(URI uri, Set<String> allowedHosts) throws IOException {
        if (uri == null || uri.getScheme() == null || uri.getHost() == null || uri.getUserInfo() != null) {
            throw new IOException("Invalid URI: " + uri);
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (!allowedHosts.contains(host)) {
            throw new IOException("Disallowed host: " + host);
        }
        if ("https".equals(scheme)) {
            int port = uri.getPort();
            if (port != -1 && port != 443) {
                throw new IOException("Disallowed HTTPS port: " + port);
            }
            return;
        }
        if (config.allowLoopbackHttp()
            && "http".equals(scheme)
            && ("127.0.0.1".equals(host) || "localhost".equals(host))) {
            return;
        }
        throw new IOException("Disallowed URI scheme: " + scheme);
    }

    private HttpURLConnection openConnection(URI uri, String method, Duration readTimeout, String accept) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setRequestMethod(method);
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(Math.toIntExact(config.connectTimeout().toMillis()));
        connection.setReadTimeout(Math.toIntExact(readTimeout.toMillis()));
        connection.setRequestProperty("User-Agent", config.userAgent());
        if (accept != null) {
            connection.setRequestProperty("Accept", accept);
        }
        return connection;
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static String extractTagFromReleaseUri(URI uri) {
        String path = uri.getPath();
        if (path == null) {
            return null;
        }
        int marker = path.indexOf(RELEASE_TAG_MARKER);
        if (marker < 0) {
            return null;
        }
        String tail = path.substring(marker + RELEASE_TAG_MARKER.length());
        int slash = tail.indexOf('/');
        String tag = slash >= 0 ? tail.substring(0, slash) : tail;
        return tag.isBlank() ? null : tag;
    }

    private static ApiRelease parseApiRelease(String json) throws IOException {
        String tag = null;
        boolean draft = false;
        boolean prerelease = false;
        List<ApiAsset> assets = new ArrayList<>();
        try (JsonReader reader = new JsonReader(new StringReader(json))) {
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                if ("tag_name".equals(name) && reader.peek() == JsonToken.STRING) {
                    tag = reader.nextString();
                } else if ("draft".equals(name) && reader.peek() == JsonToken.BOOLEAN) {
                    draft = reader.nextBoolean();
                } else if ("prerelease".equals(name) && reader.peek() == JsonToken.BOOLEAN) {
                    prerelease = reader.nextBoolean();
                } else if ("assets".equals(name) && reader.peek() == JsonToken.BEGIN_ARRAY) {
                    reader.beginArray();
                    while (reader.hasNext()) {
                        ApiAsset asset = parseApiAsset(reader);
                        if (asset != null) {
                            assets.add(asset);
                        }
                    }
                    reader.endArray();
                } else {
                    reader.skipValue();
                }
            }
            reader.endObject();
        } catch (RuntimeException e) {
            throw new IOException("Malformed GitHub release JSON", e);
        }
        if (tag == null || tag.isBlank()) {
            throw new IOException("GitHub release JSON missing tag_name");
        }
        return new ApiRelease(tag, draft, prerelease, List.copyOf(assets));
    }

    private static ApiAsset parseApiAsset(JsonReader reader) throws IOException {
        String name = null;
        String url = null;
        String digest = null;
        reader.beginObject();
        while (reader.hasNext()) {
            String key = reader.nextName();
            if ("name".equals(key) && reader.peek() == JsonToken.STRING) {
                name = reader.nextString();
            } else if ("browser_download_url".equals(key) && reader.peek() == JsonToken.STRING) {
                url = reader.nextString();
            } else if ("digest".equals(key) && reader.peek() == JsonToken.STRING) {
                digest = reader.nextString();
            } else {
                reader.skipValue();
            }
        }
        reader.endObject();
        if (name == null || url == null || !ChecksumParser.isSafeFileName(name)) {
            return null;
        }
        String sha256 = null;
        if (digest != null && digest.toLowerCase(Locale.ROOT).startsWith("sha256:")) {
            String hex = digest.substring("sha256:".length()).trim();
            if (JarVerifier.isValidSha256(hex)) {
                sha256 = hex.toLowerCase(Locale.ROOT);
            }
        }
        return new ApiAsset(name, URI.create(url), sha256);
    }
}
