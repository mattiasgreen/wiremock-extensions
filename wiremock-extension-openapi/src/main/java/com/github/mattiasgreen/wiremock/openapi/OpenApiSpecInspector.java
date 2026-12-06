package com.github.mattiasgreen.wiremock.openapi;

import com.github.mattiasgreen.wiremock.openapi.core.OpenApiSpecMetadataExtractor;
import io.swagger.parser.OpenAPIParser;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.parser.core.models.ParseOptions;
import io.swagger.v3.parser.core.models.SwaggerParseResult;
import java.util.Objects;

/**
 * Parses and extracts high-level metadata, declared servers, and operation counts
 * from OpenAPI 3.0 / 3.1 specifications without creating stub mappings.
 */
public class OpenApiSpecInspector {

    public OpenApiSpecInfo inspect(String specContent) {
        Objects.requireNonNull(specContent, "specContent must not be null");

        ParseOptions parseOptions = new ParseOptions();
        parseOptions.setResolve(true);
        parseOptions.setResolveFully(true);

        SwaggerParseResult parseResult = new OpenAPIParser().readContents(specContent, null, parseOptions);
        OpenAPI openAPI = parseResult.getOpenAPI();

        if (openAPI == null) {
            throw new IllegalArgumentException(formatParseError(parseResult));
        }

        return OpenApiSpecMetadataExtractor.extract(openAPI);
    }

    private static String formatParseError(SwaggerParseResult parseResult) {
        if (parseResult.getMessages() != null && !parseResult.getMessages().isEmpty()) {
            return String.join(", ", parseResult.getMessages());
        }
        return "Failed to parse OpenAPI spec";
    }
}
