package com.github.mattiasgreen.wiremock.ui;

import com.github.mattiasgreen.wiremock.ui.core.BuildProvenance;
import com.github.mattiasgreen.wiremock.ui.core.JournalQuery;
import com.github.mattiasgreen.wiremock.ui.core.UiAssetPolicy;
import com.github.tomakehurst.wiremock.admin.Router;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.common.Json;
import com.github.tomakehurst.wiremock.core.Admin;
import com.github.tomakehurst.wiremock.extension.AdminApiExtension;
import com.github.tomakehurst.wiremock.http.QueryParameter;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

public class UiAdminApiEndpoint implements AdminApiExtension {

    public static final String EXTENSION_NAME = "ui-admin-endpoint";

    private static final List<String> DEV_ROOT_CANDIDATES = List.of(
            System.getProperty("wiremock.ui.dev.staticDir", ""),
            "wiremock-extension-ui/src/main/resources",
            "../wiremock-extension-ui/src/main/resources",
            "src/main/resources");

    private static final BuildProvenance BUILD_PROVENANCE = loadBuildProvenance();

    private final JournalFilterService journalFilterService = new JournalFilterService();

    @Override
    public String getName() {
        return EXTENSION_NAME;
    }

    @Override
    public void contributeAdminApiRoutes(Router router) {
        router.add(RequestMethod.GET, "/ui", (admin, serveEvent, pathParams) -> serveResource("/ui/index.html"));
        router.add(RequestMethod.GET, "/ui/", (admin, serveEvent, pathParams) -> serveResource("/ui/index.html"));
        router.add(
                RequestMethod.GET,
                "/ui/index.html",
                (admin, serveEvent, pathParams) -> serveResource("/ui/index.html"));

        router.add(RequestMethod.GET, "/ui/version", (admin, serveEvent, pathParams) -> serveVersionInfo());
        router.add(
                RequestMethod.GET,
                "/ui/api/requests",
                (admin, serveEvent, pathParams) -> serveJournalRequests(admin, serveEvent));
        router.add(
                RequestMethod.GET,
                "/ui/{file}",
                (admin, serveEvent, pathParams) -> serveResource("/ui/" + pathParams.get("file")));
        router.add(
                RequestMethod.GET,
                "/ui/modules/{module}",
                (admin, serveEvent, pathParams) -> serveResource("/ui/modules/" + pathParams.get("module")));
        router.add(
                RequestMethod.GET,
                "/ui/modules/core/{module}",
                (admin, serveEvent, pathParams) -> serveResource("/ui/modules/core/" + pathParams.get("module")));
    }

    private ResponseDefinition serveJournalRequests(Admin admin, ServeEvent serveEvent) {
        JournalQuery.FilterCriteria criteria = JournalQuery.FilterCriteria.parse(
                queryParam(serveEvent, "q"),
                queryParam(serveEvent, "verdict"),
                queryParam(serveEvent, "unmatched"),
                queryParam(serveEvent, "status"),
                queryParam(serveEvent, "since"),
                queryParam(serveEvent, "until"),
                queryParam(serveEvent, "limit"));

        List<ServeEvent> allEvents = admin.getServeEvents().getServeEvents();
        JournalFilterService.JournalFilterResult result = journalFilterService.filter(allEvents, criteria);

        Map<String, Object> respMap = Map.of(
                "requests", result.requests(),
                "meta",
                        Map.of(
                                "total", result.total(),
                                "filtered", result.filtered(),
                                "limit", criteria.limit()),
                "requestJournalDisabled", false);

        return ResponseDefinitionBuilder.responseDefinition()
                .withStatus(200)
                .withHeader("Content-Type", "application/json; charset=utf-8")
                .withHeader("Cache-Control", "no-cache, no-store, must-revalidate")
                .withBody(Json.write(respMap))
                .build();
    }

    private static String queryParam(ServeEvent serveEvent, String name) {
        QueryParameter param = serveEvent.getRequest().queryParameter(name);
        return (param != null && param.isPresent()) ? param.firstValue() : null;
    }

    private ResponseDefinition serveVersionInfo() {
        return ResponseDefinitionBuilder.responseDefinition()
                .withStatus(200)
                .withHeader("Content-Type", "application/json; charset=utf-8")
                .withHeader("Cache-Control", "no-cache, no-store, must-revalidate")
                .withHeader("X-Content-Type-Options", "nosniff")
                .withBody(Json.write(BUILD_PROVENANCE.toMap()))
                .build();
    }

    private static BuildProvenance loadBuildProvenance() {
        Properties props = new Properties();
        try (InputStream in = UiAdminApiEndpoint.class.getResourceAsStream("/ui/build-provenance.properties")) {
            if (in != null) {
                props.load(in);
            }
        } catch (IOException ignored) {
            // Fallback to UNKNOWN fields handled by BuildProvenance
        }
        String javaVersion = System.getProperty("java.version", BuildProvenance.UNKNOWN);
        String osName = System.getProperty("os.name", BuildProvenance.UNKNOWN);
        return BuildProvenance.fromProperties(props, javaVersion, osName);
    }

    private ResponseDefinition serveResource(String resourcePath) {
        if (!UiAssetPolicy.isSafeResourcePath(resourcePath)) {
            return plainText(400, "Invalid resource path");
        }
        String contentType = UiAssetPolicy.resolveContentType(resourcePath);
        Optional<ResponseDefinition> devResponse = tryServeFromDevFilesystem(resourcePath, contentType);
        return devResponse.orElseGet(() -> serveFromClasspath(resourcePath, contentType));
    }

    private Optional<ResponseDefinition> tryServeFromDevFilesystem(String resourcePath, String contentType) {
        String relativePath = UiAssetPolicy.toRelativePath(resourcePath);
        for (String candidate : DEV_ROOT_CANDIDATES) {
            Optional<ResponseDefinition> response = tryReadDevFile(candidate, relativePath, resourcePath, contentType);
            if (response.isPresent()) {
                return response;
            }
        }
        return Optional.empty();
    }

    private Optional<ResponseDefinition> tryReadDevFile(
            String candidate, String relativePath, String resourcePath, String contentType) {
        if (candidate == null || candidate.isBlank()) {
            return Optional.empty();
        }
        Path filePath = Path.of(candidate, relativePath);
        if (!Files.isRegularFile(filePath)) {
            return Optional.empty();
        }
        try {
            String content = Files.readString(filePath, StandardCharsets.UTF_8);
            return Optional.of(buildAssetResponse(
                    content, resourcePath, contentType, "no-cache, no-store, must-revalidate", true));
        } catch (IOException e) {
            return Optional.of(plainText(500, "Error reading dev resource from disk: " + e.getMessage()));
        }
    }

    private ResponseDefinition serveFromClasspath(String resourcePath, String contentType) {
        try (InputStream in = UiAdminApiEndpoint.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                return plainText(404, "Asset not found: " + resourcePath);
            }
            String content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return buildAssetResponse(content, resourcePath, contentType, "public, max-age=3600", false);
        } catch (IOException e) {
            return plainText(500, "Error reading resource: " + e.getMessage());
        }
    }

    private static ResponseDefinition buildAssetResponse(
            String content, String resourcePath, String contentType, String cacheControl, boolean devFilesystem) {
        ResponseDefinitionBuilder builder = ResponseDefinitionBuilder.responseDefinition()
                .withStatus(200)
                .withHeader("Content-Type", contentType)
                .withHeader("Cache-Control", cacheControl)
                .withHeader("X-Content-Type-Options", "nosniff")
                .withHeader("Referrer-Policy", "no-referrer")
                .withBody(content);
        if (devFilesystem) {
            builder.withHeader("X-Served-From", "dev-filesystem");
        }
        if (UiAssetPolicy.requiresCsp(resourcePath)) {
            builder.withHeader("Content-Security-Policy", UiAssetPolicy.UI_CSP_HEADER);
        }
        return builder.build();
    }

    private static ResponseDefinition plainText(int status, String body) {
        return ResponseDefinitionBuilder.responseDefinition()
                .withStatus(status)
                .withHeader("Content-Type", "text/plain")
                .withBody(body)
                .build();
    }
}
