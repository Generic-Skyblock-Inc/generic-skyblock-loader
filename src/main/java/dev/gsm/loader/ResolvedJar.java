package dev.gsm.loader;

import java.nio.file.Path;

record ResolvedJar(
    Path jarPath,
    String version,
    String tag,
    String sha256,
    boolean fromCache
) {}
