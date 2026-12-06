package dev.gsm.loader;

import java.net.URI;

record ReleaseAsset(
    String tag,
    String modVersion,
    String fileName,
    URI downloadUri,
    String sha256
) {}
