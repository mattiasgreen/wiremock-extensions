package com.github.mattiasgreen.wiremock.openapi.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.mattiasgreen.wiremock.openapi.GenerationMode;
import com.github.mattiasgreen.wiremock.openapi.OpenApiSpecInfo;
import com.github.mattiasgreen.wiremock.openapi.OpenApiStubOptions;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import io.swagger.v3.oas.models.examples.Example;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.BooleanSchema;
import io.swagger.v3.oas.models.media.DateSchema;
import io.swagger.v3.oas.models.media.DateTimeSchema;
import io.swagger.v3.oas.models.media.EmailSchema;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.NumberSchema;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.media.UUIDSchema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.servers.Server;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class OpenApiCoreHelpersTest {

    @Test
    @DisplayName("OpenApiSpecMetadataExtractor applies defaults, filters blank servers, and counts all HTTP methods")
    void shouldExtractSpecMetadataWithDefaultsAndAllMethods() {
        PathItem fullPath = new PathItem()
                .get(new Operation())
                .post(new Operation())
                .put(new Operation())
                .delete(new Operation())
                .patch(new Operation())
                .head(new Operation())
                .options(new Operation())
                .trace(new Operation());

        OpenAPI openAPI = new OpenAPI()
                .servers(List.of(
                        new Server().url("   "),
                        new Server().url("https://api.example.com"),
                        new Server().url("https://staging.example.com").description("Staging")))
                .paths(new Paths().addPathItem("/all", fullPath));

        OpenApiSpecInfo info = OpenApiSpecMetadataExtractor.extract(openAPI);

        assertThat(info.title()).isEqualTo(OpenApiSpecMetadataExtractor.DEFAULT_TITLE);
        assertThat(info.version()).isEqualTo(OpenApiSpecMetadataExtractor.DEFAULT_VERSION);
        assertThat(info.description()).isEmpty();
        assertThat(info.totalOperations()).isEqualTo(8);
        assertThat(info.servers()).hasSize(2);
        assertThat(info.servers().get(0).url()).isEqualTo("https://api.example.com");
        assertThat(info.servers().get(0).description()).isEmpty();
        assertThat(info.servers().get(1).description()).isEqualTo("Staging");
    }

    @Test
    @DisplayName("OpenApiOperationRules resolves names, status codes, proxy URLs, and query strings")
    void shouldApplyOperationRules() {
        assertThat(OpenApiOperationRules.hasPathParameters("/users/{id}")).isTrue();
        assertThat(OpenApiOperationRules.hasPathParameters("/users")).isFalse();

        assertThat(OpenApiOperationRules.parseStatusCode("201")).isEqualTo(201);
        assertThat(OpenApiOperationRules.parseStatusCode("default")).isEqualTo(200);
        assertThat(OpenApiOperationRules.parseStatusCode("invalid")).isEqualTo(200);

        OpenApiStubOptions successOnly =
                OpenApiStubOptions.builder().includeOnlySuccessResponses(true).build();
        assertThat(OpenApiOperationRules.shouldIncludeStatusCode(successOnly, 204))
                .isTrue();
        assertThat(OpenApiOperationRules.shouldIncludeStatusCode(successOnly, 404))
                .isFalse();

        Operation opWithId = new Operation().operationId("getUser");
        assertThat(OpenApiOperationRules.buildSyntheticStubName(opWithId, "GET", "/users", 200))
                .isEqualTo("[GET 200] getUser");
        assertThat(OpenApiOperationRules.buildSyntheticStubName(new Operation(), "GET", "/users", 200))
                .isEqualTo("[GET 200] /users");
        assertThat(OpenApiOperationRules.buildProxyStubName(new Operation(), "GET", "/users"))
                .isEqualTo("[PROXY GET] /users");

        Map<String, String> queryParams = new LinkedHashMap<>();
        queryParams.put("a", "1");
        queryParams.put("b", "2");
        assertThat(OpenApiOperationRules.appendQueryString("/search", queryParams))
                .isEqualTo("/search?a=1&b=2");
        assertThat(OpenApiOperationRules.appendQueryString("/search", Map.of())).isEqualTo("/search");

        PathItem pathItem = new PathItem().parameters(List.of(new Parameter().name("p1")));
        Operation opWithParam = new Operation().parameters(List.of(new Parameter().name("p2")));
        assertThat(OpenApiOperationRules.collectParameters(pathItem, opWithParam))
                .extracting(Parameter::getName)
                .containsExactly("p1", "p2");
    }

    @Test
    @DisplayName("OpenApiOperationRules resolves project and proxyBaseUrl with server fallback and validation")
    void shouldResolveProjectAndProxyBaseUrl() {
        OpenAPI openAPI = new OpenAPI()
                .info(new Info().title("Catalog API"))
                .servers(List.of(new Server().url("https://catalog.internal")));

        assertThat(OpenApiOperationRules.resolveProject(OpenApiStubOptions.defaults(), openAPI))
                .isEqualTo("Catalog API");
        assertThat(OpenApiOperationRules.resolveProject(OpenApiStubOptions.defaults(), new OpenAPI()))
                .isEqualTo("Ungrouped");

        OpenApiStubOptions proxyModeNoUrl = OpenApiStubOptions.builder()
                .generationMode(GenerationMode.PROXY)
                .build();
        assertThat(OpenApiOperationRules.isProxyMode(proxyModeNoUrl)).isTrue();
        assertThat(OpenApiOperationRules.resolveProxyBaseUrl(proxyModeNoUrl, openAPI))
                .isEqualTo("https://catalog.internal");

        assertThatThrownBy(() -> OpenApiOperationRules.resolveProxyBaseUrl(proxyModeNoUrl, new OpenAPI()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("proxyBaseUrl");
    }

    @Test
    @DisplayName("PrimitiveSchemaSampler generates deterministic samples for formats and types")
    void shouldSamplePrimitiveFormatsAndTypes() {
        assertThat(PrimitiveSchemaSampler.sample(new UUIDSchema())).isEqualTo("3fa85f64-5717-4562-b3fc-2c963f66afa6");
        assertThat(PrimitiveSchemaSampler.sample(new DateTimeSchema())).isEqualTo("2026-10-04T12:00:00Z");
        assertThat(PrimitiveSchemaSampler.sample(new DateSchema())).isEqualTo("2026-10-04");
        assertThat(PrimitiveSchemaSampler.sample(new EmailSchema())).isEqualTo("user@example.com");
        assertThat(PrimitiveSchemaSampler.sample(new StringSchema().format("uri")))
                .isEqualTo("https://example.com/resource");
        assertThat(PrimitiveSchemaSampler.sample(new StringSchema().format("ipv4")))
                .isEqualTo("192.168.1.1");
        assertThat(PrimitiveSchemaSampler.sample(new IntegerSchema())).isEqualTo(1);
        assertThat(PrimitiveSchemaSampler.sample(new NumberSchema())).isEqualTo(9.99);
        assertThat(PrimitiveSchemaSampler.sample(new BooleanSchema())).isEqualTo(true);
        assertThat(PrimitiveSchemaSampler.sample(new StringSchema().name("username")))
                .isEqualTo("username");
        assertThat(PrimitiveSchemaSampler.sample(new StringSchema())).isEqualTo("string");
        assertThat(PrimitiveSchemaSampler.sample(new Schema<>())).isEqualTo("sample");
    }

    @Test
    @DisplayName("OpenApiSchemaHelpers resolves component refs, extracts first example, and detects object schemas")
    void shouldResolveSchemasAndExtractExamples() {
        Schema<?> target = new ObjectSchema().description("Resolved");
        OpenAPI openAPI = new OpenAPI().components(new Components().addSchemas("Order", target));

        Schema<?> refSchema = new Schema<>().$ref("#/components/schemas/Order");
        assertThat(OpenApiSchemaHelpers.resolveSchema(refSchema, openAPI)).isSameAs(target);

        Schema<?> unknownRef = new Schema<>().$ref("#/components/schemas/Missing");
        assertThat(OpenApiSchemaHelpers.resolveSchema(unknownRef, openAPI)).isSameAs(unknownRef);

        Map<String, Example> examples = new LinkedHashMap<>();
        examples.put("empty", new Example());
        examples.put("real", new Example().value("hello"));
        assertThat(OpenApiSchemaHelpers.firstExampleValue(examples)).isEqualTo("hello");
        assertThat(OpenApiSchemaHelpers.firstExampleValue(Map.of())).isNull();

        assertThat(OpenApiSchemaHelpers.isObjectSchema(new ObjectSchema())).isTrue();
        assertThat(OpenApiSchemaHelpers.isObjectSchema(new StringSchema())).isFalse();
    }
}
