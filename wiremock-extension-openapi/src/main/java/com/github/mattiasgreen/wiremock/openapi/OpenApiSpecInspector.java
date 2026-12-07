package com.github.mattiasgreen.wiremock.openapi;

import io.swagger.parser.OpenAPIParser;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.servers.Server;
import io.swagger.v3.parser.core.models.ParseOptions;
import io.swagger.v3.parser.core.models.SwaggerParseResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * Parses and extracts high-level metadata, declared servers, and operation counts
 * from OpenAPI 3.0 / 3.1 specifications without creating stub mappings.
 */
public class OpenApiSpecInspector {

    public OpenApiSpecInfo inspect(String specContent) {
        Objects.requireNonNull(specContent, "specContent must not be null");
        OpenAPI openAPI = parseOpenApi(specContent);
        Info info = openAPI.getInfo();

        String title = defaultIfNull(info != null ? info.getTitle() : null, "OpenAPI Specification");
        String version = defaultIfNull(info != null ? info.getVersion() : null, "1.0.0");
        String description = defaultIfNull(info != null ? info.getDescription() : null, "");
        List<OpenApiServerInfo> servers = extractServers(openAPI);
        int totalOperations = countOperations(openAPI);

        return new OpenApiSpecInfo(title, version, description, servers, totalOperations);
    }

    private OpenAPI parseOpenApi(String specContent) {
        ParseOptions parseOptions = new ParseOptions();
        parseOptions.setResolve(true);
        parseOptions.setResolveFully(true);

        SwaggerParseResult parseResult = new OpenAPIParser().readContents(specContent, null, parseOptions);
        OpenAPI openAPI = parseResult.getOpenAPI();
        if (openAPI != null) {
            return openAPI;
        }
        String errorMsg = hasMessages(parseResult)
                ? String.join(", ", parseResult.getMessages())
                : "Failed to parse OpenAPI spec";
        throw new IllegalArgumentException(errorMsg);
    }

    private boolean hasMessages(SwaggerParseResult parseResult) {
        return parseResult.getMessages() != null && !parseResult.getMessages().isEmpty();
    }

    private List<OpenApiServerInfo> extractServers(OpenAPI openAPI) {
        List<OpenApiServerInfo> servers = new ArrayList<>();
        if (openAPI.getServers() == null) {
            return servers;
        }
        for (Server server : openAPI.getServers()) {
            if (server.getUrl() != null && !server.getUrl().isBlank()) {
                servers.add(new OpenApiServerInfo(server.getUrl(), defaultIfNull(server.getDescription(), "")));
            }
        }
        return servers;
    }

    private int countOperations(OpenAPI openAPI) {
        if (openAPI.getPaths() == null) {
            return 0;
        }
        int total = 0;
        for (PathItem pathItem : openAPI.getPaths().values()) {
            total += countPathOperations(pathItem);
        }
        return total;
    }

    private int countPathOperations(PathItem pathItem) {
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

    private String defaultIfNull(String value, String fallback) {
        return value != null ? value : fallback;
    }
}
