package dev.gsm.loader;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import net.fabricmc.loader.impl.lib.gson.JsonReader;
import net.fabricmc.loader.impl.lib.gson.JsonToken;

final class JarVerifier {
    static final String TARGET_MOD_ID = "gsm";
    static final int MAX_MOD_JSON_BYTES = 512 * 1024;
    private static final Pattern SHA256_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");

    record ModIdentity(String id, String version) {}

    private JarVerifier() {}

    static boolean isValidSha256(String digest) {
        return digest != null && SHA256_PATTERN.matcher(digest).matches();
    }

    static String sha256(Path file) throws IOException {
        MessageDigest digest = newSha256();
        byte[] buffer = new byte[64 * 1024];
        try (InputStream input = Files.newInputStream(file)) {
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read > 0) {
                    digest.update(buffer, 0, read);
                }
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static void verifySha256(String actualHex, String expectedHex) throws IOException {
        if (!isValidSha256(expectedHex)) {
            throw new IOException("Expected SHA-256 is invalid");
        }
        if (actualHex == null || !actualHex.toLowerCase(Locale.ROOT).equals(expectedHex.toLowerCase(Locale.ROOT))) {
            throw new IOException("SHA-256 mismatch: expected " + expectedHex + ", got " + actualHex);
        }
    }

    static ModIdentity verifyModJar(Path jarFile, String expectedVersion) throws IOException {
        try (ZipFile zip = new ZipFile(jarFile.toFile())) {
            ZipEntry entry = zip.getEntry("fabric.mod.json");
            if (entry == null || entry.isDirectory()) {
                throw new IOException("Downloaded jar is missing fabric.mod.json");
            }
            String content;
            try (InputStream input = zip.getInputStream(entry)) {
                byte[] bytes = input.readNBytes(MAX_MOD_JSON_BYTES + 1);
                if (bytes.length > MAX_MOD_JSON_BYTES) {
                    throw new IOException("fabric.mod.json exceeds size limit");
                }
                content = new String(bytes, StandardCharsets.UTF_8);
            }
            ModIdentity identity = parseIdentity(content);
            if (!TARGET_MOD_ID.equals(identity.id())) {
                throw new IOException("Unexpected mod id in jar: " + identity.id());
            }
            if (identity.version() == null || identity.version().isBlank()) {
                throw new IOException("Missing mod version in jar");
            }
            if (expectedVersion != null && !expectedVersion.equals(identity.version())) {
                throw new IOException("Jar version mismatch: expected " + expectedVersion + ", got " + identity.version());
            }
            return identity;
        }
    }

    private static ModIdentity parseIdentity(String json) throws IOException {
        String id = null;
        String version = null;
        try (JsonReader reader = new JsonReader(new StringReader(json))) {
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                if ("id".equals(name) && reader.peek() == JsonToken.STRING) {
                    id = reader.nextString();
                } else if ("version".equals(name) && reader.peek() == JsonToken.STRING) {
                    version = reader.nextString();
                } else {
                    reader.skipValue();
                }
            }
            reader.endObject();
        } catch (RuntimeException e) {
            throw new IOException("Malformed fabric.mod.json", e);
        }
        return new ModIdentity(id, version);
    }
}
