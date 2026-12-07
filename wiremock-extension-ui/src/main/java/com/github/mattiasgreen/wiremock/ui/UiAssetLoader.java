package com.github.mattiasgreen.wiremock.ui;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Resolves embedded Web UI static assets and version metadata for {@link UiAdminApiEndpoint}.
 *
 * <p>Checks local developer resource directories before falling back to classpath resources via
 * {@code UiAssetLoader.class.getResourceAsStream(...)}, rejecting path traversal segments.
 */
public final class UiAssetLoader {

    private static final String DEFAULT_MIME_TYPE = "text/plain; charset=utf-8";

    private static final List<String> DEV_ROOT_CANDIDATES = List.of(
            System.getProperty("wiremock.ui.dev.staticDir", ""),
            "wiremock-extension-ui/src/main/resources",
            "../wiremock-extension-ui/src/main/resources",
            "src/main/resources");

    private static final Map<String, String> EXTENSION_MIME_TYPES = Map.of(
            ".html", "text/html; charset=utf-8",
            ".js", "application/javascript; charset=utf-8",
            ".mjs", "application/javascript; charset=utf-8",
            ".css", "text/css; charset=utf-8",
            ".json", "application/json; charset=utf-8",
            ".svg", "image/svg+xml",
            ".png", "image/png",
            ".gif", "image/gif",
            ".ico", "image/x-icon");

    private UiAssetLoader() {}

    /**
     * Loaded static UI asset payload and MIME classification.
     *
     * @param found whether the asset was resolved safely
     * @param content raw asset bytes when {@code found} is true; empty otherwise
     * @param mimeType resolved HTTP {@code Content-Type} header value
     */
    public record StaticAsset(boolean found, byte[] content, String mimeType) {

        /** Returns the asset content decoded as UTF-8, or an empty string when absent. */
        public String bodyAsString() {
            return content != null ? new String(content, StandardCharsets.UTF_8) : "";
        }
    }

    /**
     * Loads a static Web UI asset from dev resource roots or the packaged classpath.
     */
    public static StaticAsset loadStaticAsset(String resourcePath) {
        if (!isSafeResourcePath(resourcePath)) {
            return notFound();
        }
        String normalizedPath = resourcePath.startsWith("/") ? resourcePath : "/" + resourcePath;
        String relativePath = normalizedPath.substring(1);
        String mimeType = guessMimeType(normalizedPath);

        return loadFromDevRoots(relativePath, mimeType).orElseGet(() -> loadFromClasspath(normalizedPath, mimeType));
    }

    private static boolean isSafeResourcePath(String resourcePath) {
        return resourcePath != null
                && !resourcePath.isBlank()
                && !resourcePath.contains("..")
                && !resourcePath.contains("\\");
    }

    private static Optional<StaticAsset> loadFromDevRoots(String relativePath, String mimeType) {
        for (String candidate : DEV_ROOT_CANDIDATES) {
            if (candidate == null || candidate.isBlank()) {
                continue;
            }
            Optional<StaticAsset> loaded = tryReadDevFile(candidate, relativePath, mimeType);
            if (loaded.isPresent()) {
                return loaded;
            }
        }
        return Optional.empty();
    }

    private static Optional<StaticAsset> tryReadDevFile(String candidateRoot, String relativePath, String mimeType) {
        Path root = Path.of(candidateRoot).toAbsolutePath().normalize();
        Path filePath = root.resolve(relativePath).normalize();
        if (!filePath.startsWith(root) || !Files.isRegularFile(filePath)) {
            return Optional.empty();
        }
        try {
            return Optional.of(new StaticAsset(true, Files.readAllBytes(filePath), mimeType));
        } catch (IOException ignored) {
            return Optional.of(notFound());
        }
    }

    private static StaticAsset loadFromClasspath(String normalizedPath, String mimeType) {
        try (InputStream in = UiAssetLoader.class.getResourceAsStream(normalizedPath)) {
            if (in == null) {
                return notFound();
            }
            return new StaticAsset(true, in.readAllBytes(), mimeType);
        } catch (IOException ignored) {
            return notFound();
        }
    }

    /**
     * Resolves the JSON payload served by {@code GET /__admin/ui/version}.
     */
    public static String resolveVersionJson() {
        StaticAsset asset = loadStaticAsset("/ui/version.json");
        if (asset.found() && asset.content() != null && asset.content().length > 0) {
            String json = new String(asset.content(), StandardCharsets.UTF_8).trim();
            if (json.startsWith("{") && json.contains("\"version\"")) {
                return json;
            }
        }
        String version = resolveVersion();
        String commit = resolveGitCommit();
        String branch = resolveGitBranch();
        return String.format(
                Locale.ROOT,
                "{\"version\":\"%s\",\"commit\":\"%s\",\"branch\":\"%s\"}",
                escapeJsonValue(version),
                escapeJsonValue(commit),
                escapeJsonValue(branch));
    }

    /** Resolves an HTTP {@code Content-Type} value from a resource path extension. */
    public static String guessMimeType(String path) {
        if (path == null) {
            return DEFAULT_MIME_TYPE;
        }
        int dotIdx = path.lastIndexOf('.');
        if (dotIdx < 0) {
            return DEFAULT_MIME_TYPE;
        }
        String ext = path.substring(dotIdx).toLowerCase(Locale.ROOT);
        return EXTENSION_MIME_TYPES.getOrDefault(ext, DEFAULT_MIME_TYPE);
    }

    private static StaticAsset notFound() {
        return new StaticAsset(false, new byte[0], DEFAULT_MIME_TYPE);
    }

    private static String resolveVersion() {
        Package pkg = UiAssetLoader.class.getPackage();
        String ver = pkg != null ? pkg.getImplementationVersion() : null;
        return (ver != null && !ver.isBlank()) ? ver : "dev";
    }

    private static String resolveGitCommit() {
        try {
            return readGitOutput(new ProcessBuilder("git", "rev-parse", "--short", "HEAD").start(), "unknown");
        } catch (IOException | RuntimeException ignored) {
            return "unknown";
        }
    }

    private static String resolveGitBranch() {
        try {
            return readGitOutput(new ProcessBuilder("git", "rev-parse", "--abbrev-ref", "HEAD").start(), "main");
        } catch (IOException | RuntimeException ignored) {
            return "main";
        }
    }

    private static String readGitOutput(Process process, String fallback) throws IOException {
        try (InputStream in = process.getInputStream()) {
            String output = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
            if (!output.isBlank() && !output.contains("fatal")) {
                return output;
            }
        }
        return fallback;
    }

    private static String escapeJsonValue(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
