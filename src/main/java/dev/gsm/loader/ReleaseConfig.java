package dev.gsm.loader;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;

record ReleaseConfig(
    URI latestReleaseUri,
    URI releaseDownloadBaseUri,
    URI apiLatestReleaseUri,
    Set<String> metadataHosts,
    Set<String> downloadHosts,
    boolean allowLoopbackHttp,
    Duration connectTimeout,
    Duration metadataReadTimeout,
    Duration downloadReadTimeout,
    String userAgent
) {
    static final String DEFAULT_OWNER = "Generic-Skyblock-Inc";
    static final String DEFAULT_REPO = "generic-skyblock-mod";
    static final String LOADER_REPO = "generic-skyblock-loader";
    static final String TEST_BASE_URL_PROPERTY = "gsm.loader.testBaseUrl";
    static final String SKIP_PROPERTY = "gsm.loader.skip";
    static final String OFFLINE_PROPERTY = "gsm.loader.offline";

    static final Set<String> DEFAULT_METADATA_HOSTS = Set.of("github.com", "api.github.com");
    static final Set<String> DEFAULT_DOWNLOAD_HOSTS = Set.of(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "raw.githubusercontent.com"
    );

    static ReleaseConfig production(String loaderVersion) {
        return production(DEFAULT_REPO, loaderVersion);
    }

    private static ReleaseConfig production(String repo, String loaderVersion) {
        String repoBase = "https://github.com/" + DEFAULT_OWNER + "/" + repo;
        return new ReleaseConfig(
            URI.create(repoBase + "/releases/latest"),
            URI.create(repoBase + "/releases/download/"),
            URI.create("https://api.github.com/repos/" + DEFAULT_OWNER + "/" + repo + "/releases/latest"),
            DEFAULT_METADATA_HOSTS,
            DEFAULT_DOWNLOAD_HOSTS,
            false,
            Duration.ofSeconds(4),
            Duration.ofSeconds(6),
            Duration.ofSeconds(25),
            "gsm-loader/" + loaderVersion
        );
    }

    static ReleaseConfig fromSystemProperties(String loaderVersion) {
        String testBase = System.getProperty(TEST_BASE_URL_PROPERTY);
        if (testBase == null || testBase.isBlank()) {
            return production(loaderVersion);
        }
        return loopbackForTests(URI.create(testBase.trim()), loaderVersion);
    }

    static ReleaseConfig loaderFromSystemProperties(String loaderVersion) {
        String testBase = System.getProperty(TEST_BASE_URL_PROPERTY);
        if (testBase == null || testBase.isBlank()) {
            return production(LOADER_REPO, loaderVersion);
        }
        return loopbackForTests(URI.create(testBase.trim()).resolve("/loader"), loaderVersion);
    }

    static ReleaseConfig loopbackForTests(URI baseUri, String loaderVersion) {
        String host = baseUri.getHost() == null ? null : baseUri.getHost().toLowerCase(Locale.ROOT);
        if (!"http".equalsIgnoreCase(baseUri.getScheme())
            || (!"127.0.0.1".equals(host) && !"localhost".equals(host))
            || baseUri.getUserInfo() != null) {
            throw new IllegalArgumentException("testBaseUrl must use http on 127.0.0.1 or localhost");
        }
        String normalized = baseUri.toString().replaceAll("/+$", "");
        Set<String> hosts = Set.of(host);
        return new ReleaseConfig(
            URI.create(normalized + "/releases/latest"),
            URI.create(normalized + "/releases/download/"),
            URI.create(normalized + "/api/releases/latest"),
            hosts,
            hosts,
            true,
            Duration.ofSeconds(5),
            Duration.ofSeconds(10),
            Duration.ofSeconds(15),
            "gsm-loader/" + loaderVersion
        );
    }
}
