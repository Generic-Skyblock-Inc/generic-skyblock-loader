package dev.gsm.loader;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class ChecksumParser {
    private static final Pattern SUMS_LINE = Pattern.compile("^([0-9a-fA-F]{64}) [ *](.+)$");

    private ChecksumParser() {}

    static Map<String, String> parse(String content) throws IOException {
        Map<String, String> result = new LinkedHashMap<>();
        for (String rawLine : content.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            Matcher matcher = SUMS_LINE.matcher(line);
            if (!matcher.matches()) {
                continue;
            }
            String digest = matcher.group(1).toLowerCase(Locale.ROOT);
            String fileName = matcher.group(2).trim();
            if (!isSafeFileName(fileName)) {
                throw new IOException("Unsafe file name in SHA256SUMS.txt: " + fileName);
            }
            String existing = result.putIfAbsent(fileName, digest);
            if (existing != null && !existing.equals(digest)) {
                throw new IOException("Conflicting SHA-256 entries for " + fileName);
            }
        }
        return Collections.unmodifiableMap(result);
    }

    static boolean isSafeFileName(String fileName) {
        return fileName != null
            && !fileName.isEmpty()
            && !fileName.contains("/")
            && !fileName.contains("\\")
            && !fileName.contains("..")
            && !fileName.equals(".");
    }
}
