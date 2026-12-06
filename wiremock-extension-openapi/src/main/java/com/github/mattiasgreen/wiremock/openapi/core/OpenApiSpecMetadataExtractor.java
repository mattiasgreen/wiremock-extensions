package com.github.mattiasgreen.wiremock.openapi.core;

import com.github.mattiasgreen.wiremock.openapi.OpenApiServerInfo;
import com.github.mattiasgreen.wiremock.openapi.OpenApiSpecInfo;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.servers.Server;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * Pure metadata extractor transforming a parsed {@link OpenAPI} model into {@link OpenApiSpecInfo}.
 */
public final class OpenApiSpecMetadataExtractor {

    public static final String DEFAULT_TITLE = "OpenAPI Specification";
    public static final String DEFAULT_VERSION = "1.0.0";

    private OpenApiSpecMetadataExtractor() {}

    public static OpenApiSpecInfo extract(OpenAPI openAPI) {
        Objects.requireNonNull(openAPI, "openAPI must not be null");
        Info info = openAPI.getInfo();
        String title = info != null && info.getTitle() != null ? info.getTitle() : DEFAULT_TITLE;
        String version = info != null && info.getVersion() != null ? info.getVersion() : DEFAULT_VERSION;
        String description = info != null && info.getDescription() != null ? info.getDescription() : "";
        List<OpenApiServerInfo> servers = extractServers(openAPI.getServers());
        int totalOperations = countOperations(openAPI);
        return new OpenApiSpecInfo(title, version, description, servers, totalOperations);
    }

    public static List<OpenApiServerInfo> extractServers(List<Server> rawServers) {
        List<OpenApiServerInfo> servers = new ArrayList<>();
        if (rawServers == null) {
            return servers;
        }
        for (Server server : rawServers) {
            if (server != null && server.getUrl() != null && !server.getUrl().isBlank()) {
                String desc = server.getDescription() != null ? server.getDescription() : "";
                servers.add(new OpenApiServerInfo(server.getUrl(), desc));
            }
        }
        return servers;
    }

    public static int countOperations(OpenAPI openAPI) {
        if (openAPI.getPaths() == null) {
            return 0;
        }
        int total = 0;
        for (PathItem pathItem : openAPI.getPaths().values()) {
            total += countPathItemOperations(pathItem);
        }
        return total;
    }

    public static int countPathItemOperations(PathItem pathItem) {
        if (pathItem == null) {
            return 0;
        }
        return (int) Stream.of(
                        pathItem.getGet(),
                        pathItem.getPost(),
                        pathItem.getPut(),
                        pathItem.getDelete(),
                        pathItem.getPatch(),
                        pathItem.getHead(),
                        pathItem.getOptions(),
                        pathItem.getTrace())
                .filter(Objects::nonNull)
                .count();
    }
}
