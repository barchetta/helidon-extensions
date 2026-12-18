/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.helidon.openapi.generator;

import java.io.File;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import io.swagger.v3.core.util.Yaml;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.servers.Server;
import org.apache.commons.text.StringEscapeUtils;
import org.openapitools.codegen.CodegenComposedSchemas;
import org.openapitools.codegen.CodegenModel;
import org.openapitools.codegen.CodegenOperation;
import org.openapitools.codegen.CodegenParameter;
import org.openapitools.codegen.CodegenProperty;
import org.openapitools.codegen.CodegenResponse;
import org.openapitools.codegen.CodegenType;
import org.openapitools.codegen.SupportingFile;
import org.openapitools.codegen.languages.AbstractJavaCodegen;
import org.openapitools.codegen.model.ModelMap;
import org.openapitools.codegen.model.ModelsMap;
import org.openapitools.codegen.model.OperationMap;
import org.openapitools.codegen.model.OperationsMap;
import org.openapitools.codegen.utils.ModelUtils;

import static org.openapitools.codegen.utils.StringUtils.camelize;

/**
 * openapi-generator SPI implementation that generates Helidon SE 4.x declarative code.
 *
 * <p>Register via SPI: {@code META-INF/services/org.openapitools.codegen.CodegenConfig}
 * pointing to this class. Use with {@code -g helidon-declarative}.</p>
 *
 * <p>Generates per tag group:</p>
 * <ul>
 *   <li>{Tag}Api.java — {@code @Http.Path} interface (shared contract)</li>
 *   <li>{Tag}Endpoint.java — {@code @RestServer.Endpoint @Service.Singleton} implementation</li>
 *   <li>{Tag}Client.java — {@code @RestClient.Endpoint} interface (if generateClient=true)</li>
 *   <li>{Tag}Exception.java — RuntimeException subclass (if generateErrorHandler=true)</li>
 *   <li>{Tag}ErrorHandler.java — ErrorHandler implementation (if generateErrorHandler=true)</li>
 * </ul>
 * Plus per model: {Model}.java (Helidon build-time JSON binding POJO)
 * Plus supporting files: pom.xml, build.gradle, settings.gradle, Main.java,
 * application.yaml, logging.properties.
 */
public class HelidonDeclarativeCodegen extends AbstractJavaCodegen {
    static final String OPT_HELIDON_VERSION = "helidonVersion";
    static final String OPT_JAVA_VERSION = "javaVersion";
    static final String OPT_GENERATE_CLIENT = "generateClient";
    static final String OPT_GENERATE_ERROR_HANDLER = "generateErrorHandler";
    static final String OPT_SERVER_OPENAPI = "serverOpenApi";
    static final String OPT_SERVER_BASE_PATH = "serverBasePath";
    static final String OPT_LEGACY_SERVE_OPENAPI = "serveOpenApi";
    static final String OPT_LEGACY_SERVE_BASE_PATH = "serveBasePath";
    static final String OPT_CORS_ENABLED = "corsEnabled";
    static final String OPT_FT_ENABLED = "ftEnabled";
    static final String OPT_TRACING_ENABLED = "tracingEnabled";
    static final String OPT_METRICS_ENABLED = "metricsEnabled";
    static final String OPT_AVOID_OPTIONAL_LIST_PARAMS = "avoidOptionalListParams";
    static final String OPT_ENUM_CASE_INSENSITIVE = "enumCaseInsensitive";
    static final String OPT_MODEL_REGISTRY_SERVICES = "modelRegistryServices";
    private static final Set<String> MODEL_SUFFIX_TOKENS = Set.of(
            "DETAIL",
            "DETAILS",
            "SHAPE",
            "SHAPES",
            "VALUE",
            "VALUES",
            "TYPE",
            "TYPES",
            "CONFIG",
            "CONFIGS",
            "CATEGORY",
            "CATEGORIES",
            "MODEL",
            "MODELS",
            "REQUEST",
            "REQUESTS",
            "RESPONSE",
            "RESPONSES");

    static final String OPT_DISCRIMINATOR_REPRESENTATION = "discriminatorRepresentation";
    private static final String EXT_DISCRIMINATOR_REPRESENTATION =
            "x-helidon-discriminator-representation";
    private static final String DEFAULT_HELIDON_VERSION = "v4";
    private String helidonVersion = DEFAULT_HELIDON_VERSION;
    private String javaVersion = "21";
    private boolean generateClient = true;
    private boolean generateErrorHandler = true;
    private boolean serverOpenApi = true;
    private String serverBasePath = "";
    private boolean corsEnabled = false;
    private boolean ftEnabled = false;
    private boolean tracingEnabled = false;
    private boolean metricsEnabled = false;
    private boolean avoidOptionalListParams = false;
    private final ModelRegistryServicesSupport modelServices = new ModelRegistryServicesSupport();
    private DiscriminatorRepresentation discriminatorRepresentation;
    private List<SecurityRequirement> globalSecurityRequirements = List.of();
    private final JsonStringEnumSupport jsonStringEnums;
    private Map<String, Map<String, String>> rawDiscriminatorMappingsBySchema = Map.of();
    private AllOfValidationSupport.Snapshot allOfValidationSnapshot = AllOfValidationSupport.Snapshot.empty();
    private Map<String, Map<String, List<CodegenProperty>>> allOfValidationPropertiesBySchema = Map.of();
    private CascadingValidationSupport.Analysis cascadingValidation = CascadingValidationSupport.Analysis.empty();

    /**
     * Creates a new generator with default options and template mappings.
     */
    public HelidonDeclarativeCodegen() {
        super();
        jsonStringEnums = new JsonStringEnumSupport(this::toEnumVarName, this::toModelName);

        outputFolder = "generated-code/helidon-declarative";
        openapiNormalizer.put("SIMPLIFY_ONEOF_ANYOF", "false");
        // Setting the fields directly configures where templates are resolved from
        templateDir = "helidon-declarative";
        embeddedTemplateDir = "helidon-declarative";

        apiPackage = "io.helidon.example.api";
        modelPackage = "io.helidon.example.model";
        invokerPackage = "io.helidon.example";

        // Default model name mapping: "Error" clashes with java.lang.Error
        modelNameMapping.put("Error", "ApiError");

        // Clear doc/test templates inherited from AbstractJavaCodegen — not generated
        modelDocTemplateFiles.clear();
        apiDocTemplateFiles.clear();
        apiTestTemplateFiles.clear();
        modelTestTemplateFiles.clear();

        // Templates for per-API-tag files
        apiTemplateFiles.clear();  // clear any defaults first
        apiTemplateFiles.put("api.mustache", "Endpoint.java");
        apiTemplateFiles.put("api-interface.mustache", "Api.java");

        // Template for per-model files
        modelTemplateFiles.put("model.mustache", ".java");
        // Unit test template for generated API classes
        apiTestTemplateFiles.put("api-test.mustache", ".java");

        // Supporting files (processed as Mustache templates)
        supportingFiles.add(new SupportingFile("pom.xml.mustache", "", "pom.xml"));
        supportingFiles.add(new SupportingFile("build.gradle.mustache", "", "build.gradle"));
        supportingFiles.add(new SupportingFile("settings.gradle.mustache", "", "settings.gradle"));
        supportingFiles.add(new SupportingFile("application.yaml.mustache",
                "src/main/resources", "application.yaml"));
        supportingFiles.add(new SupportingFile("application-test.yaml.mustache",
                "src/test/resources", "application-test.yaml"));
        supportingFiles.add(new SupportingFile("logging.properties.mustache",
                "src/main/resources", "logging.properties"));

        // Generator options
        addOption(OPT_HELIDON_VERSION,
                "Helidon version written into the generated pom.xml",
                helidonVersion);
        addOption(OPT_JAVA_VERSION,
                "Java version used as the generated Maven source/target and Gradle toolchain version",
                javaVersion);
        addOption(OPT_GENERATE_CLIENT,
                "Generate @RestClient.Endpoint interface per tag",
                String.valueOf(generateClient));
        addOption(OPT_GENERATE_ERROR_HANDLER,
                "Generate Exception + ErrorHandler classes per tag",
                String.valueOf(generateErrorHandler));
        addOption(OPT_SERVER_OPENAPI,
                "Copy spec to META-INF/openapi.yaml and add helidon-openapi dependency",
                String.valueOf(serverOpenApi));
        addOption(OPT_SERVER_BASE_PATH,
                "Overrides the specification server path for generated routes and OpenAPI; use / for no prefix",
                serverBasePath);
        addOption(OPT_CORS_ENABLED,
                "Add @Cors.Defaults to every endpoint class (enables CORS via application.yaml configuration)",
                String.valueOf(corsEnabled));
        addOption(OPT_FT_ENABLED,
                "Add @Ft.Retry to every generated REST client interface (enables automatic retries)",
                String.valueOf(ftEnabled));
        addOption(OPT_TRACING_ENABLED,
                "Add @Tracing.Traced to every endpoint class (creates spans for all endpoint methods)",
                String.valueOf(tracingEnabled));
        addOption(OPT_METRICS_ENABLED,
                "Add @Metrics.Timed to every endpoint method (records invocation timing)",
                String.valueOf(metricsEnabled));
        addOption(OPT_AVOID_OPTIONAL_LIST_PARAMS,
                "Use bare List<T> instead of Optional<List<T>> for optional query list parameters",
                String.valueOf(avoidOptionalListParams));
        addOption(OPT_ENUM_CASE_INSENSITIVE,
                "Compare string enum wire values using locale-stable case normalization", "false");
        addOption(OPT_MODEL_REGISTRY_SERVICES,
                "Generate model-only enum mappers and one top-level type per model source file", "false");
        addOption(OPT_DISCRIMINATOR_REPRESENTATION,
                "Represent discriminators as metadata or a derived read-only property",
                "schema-driven");
    }

    /**
     * Preserves schema regex semantics until a Java annotation literal is emitted.
     *
     * OpenAPI Generator also invokes this hook for schemas without a pattern;
     * its inherited null-in/null-out contract is preserved.
     *
     * @param pattern regular expression from the schema, or {@code null} when absent
     * @return unescaped regular expression, or {@code null} when absent
     */
    @Override
    public String toRegularExpression(String pattern) {
        return pattern;
    }

    // Metadata
    @Override
    public String getName() {
        return "helidon-declarative";
    }

    @Override
    public CodegenType getTag() {
        return CodegenType.SERVER;
    }

    @Override
    public String getHelp() {
        return "Generates a Helidon SE 4.x declarative server using @RestServer.Endpoint annotations.";
    }

    @Override
    public void processOpts() {
        super.processOpts();
        jsonStringEnums.configure(additionalProperties);
        modelServices.configure(additionalProperties, modelTemplateFiles);

        if (additionalProperties.containsKey(OPT_HELIDON_VERSION)) {
            helidonVersion = additionalProperties.get(OPT_HELIDON_VERSION).toString();
        }
        helidonVersion = HelidonVersionResolver.resolve(helidonVersion);
        if (additionalProperties.containsKey(OPT_JAVA_VERSION)) {
            javaVersion = normalizeJavaVersion(additionalProperties.get(OPT_JAVA_VERSION));
        }
        if (additionalProperties.containsKey(OPT_GENERATE_CLIENT)) {
            generateClient = Boolean.parseBoolean(
                    additionalProperties.get(OPT_GENERATE_CLIENT).toString());
        }
        if (additionalProperties.containsKey(OPT_GENERATE_ERROR_HANDLER)) {
            generateErrorHandler = Boolean.parseBoolean(
                    additionalProperties.get(OPT_GENERATE_ERROR_HANDLER).toString());
        }
        if (additionalProperties.containsKey(OPT_SERVER_OPENAPI)) {
            serverOpenApi = Boolean.parseBoolean(
                    additionalProperties.get(OPT_SERVER_OPENAPI).toString());
        } else if (additionalProperties.containsKey(OPT_LEGACY_SERVE_OPENAPI)) {
            serverOpenApi = Boolean.parseBoolean(
                    additionalProperties.get(OPT_LEGACY_SERVE_OPENAPI).toString());
        }
        if (additionalProperties.containsKey(OPT_SERVER_BASE_PATH)) {
            serverBasePath = additionalProperties.get(OPT_SERVER_BASE_PATH).toString();
        } else if (additionalProperties.containsKey(OPT_LEGACY_SERVE_BASE_PATH)) {
            serverBasePath = additionalProperties.get(OPT_LEGACY_SERVE_BASE_PATH).toString();
        }
        if (additionalProperties.containsKey(OPT_CORS_ENABLED)) {
            corsEnabled = Boolean.parseBoolean(
                    additionalProperties.get(OPT_CORS_ENABLED).toString());
        }
        if (additionalProperties.containsKey(OPT_FT_ENABLED)) {
            ftEnabled = Boolean.parseBoolean(
                    additionalProperties.get(OPT_FT_ENABLED).toString());
        }
        if (additionalProperties.containsKey(OPT_TRACING_ENABLED)) {
            tracingEnabled = Boolean.parseBoolean(
                    additionalProperties.get(OPT_TRACING_ENABLED).toString());
        }
        if (additionalProperties.containsKey(OPT_METRICS_ENABLED)) {
            metricsEnabled = Boolean.parseBoolean(
                    additionalProperties.get(OPT_METRICS_ENABLED).toString());
        }
        if (additionalProperties.containsKey(OPT_AVOID_OPTIONAL_LIST_PARAMS)) {
            avoidOptionalListParams = Boolean.parseBoolean(
                    additionalProperties.get(OPT_AVOID_OPTIONAL_LIST_PARAMS).toString());
        }
        if (additionalProperties.containsKey(OPT_DISCRIMINATOR_REPRESENTATION)) {
            discriminatorRepresentation = parseDiscriminatorRepresentation(
                    additionalProperties.get(OPT_DISCRIMINATOR_REPRESENTATION),
                    "generator option '" + OPT_DISCRIMINATOR_REPRESENTATION + "'");
        }

        // Expose options to all templates via additionalProperties
        additionalProperties.put("helidonVersion", helidonVersion);
        additionalProperties.put("javaVersion", javaVersion);
        additionalProperties.put("generateClient", generateClient);
        additionalProperties.put("generateErrorHandler", generateErrorHandler);
        additionalProperties.put("serverOpenApi", serverOpenApi);
        additionalProperties.put("serverBasePath", serverBasePath);
        additionalProperties.put("corsEnabled", corsEnabled);
        additionalProperties.put("ftEnabled", ftEnabled);
        additionalProperties.put("tracingEnabled", tracingEnabled);
        additionalProperties.put("metricsEnabled", metricsEnabled);
        additionalProperties.put("avoidOptionalListParams", avoidOptionalListParams);
        if (discriminatorRepresentation != null) {
            additionalProperties.put(OPT_DISCRIMINATOR_REPRESENTATION,
                                     discriminatorRepresentation.optionValue);
        }

        // Conditionally add per-tag template files
        if (generateClient) {
            apiTemplateFiles.put("restClient.mustache", "Client.java");
        }
        if (generateErrorHandler) {
            apiTemplateFiles.put("apiException.mustache", "Exception.java");
            apiTemplateFiles.put("errorHandler.mustache", "ErrorHandler.java");
        }

        if (serverOpenApi) {
            supportingFiles.add(new SupportingFile(
                    "openapi.yaml.mustache", "src/main/resources/META-INF", "openapi.yaml"));
        }

        // Main.java location depends on the (possibly user-supplied) invokerPackage
        String mainFolder = "src/main/java/" + invokerPackage.replace('.', '/');
        supportingFiles.add(new SupportingFile("Main.java.mustache", mainFolder, "Main.java"));
    }

    private static String normalizeJavaVersion(Object value) {
        String text = String.valueOf(value).trim();
        if (!text.matches("[1-9][0-9]*")) {
            throw new IllegalArgumentException("javaVersion must be a positive integer, but was '" + text + "'");
        }
        return text;
    }

    // Naming: use plain camelCase (no "Api" suffix) so classname = "Pets", not "PetsApi"
    @Override
    public String toApiName(String name) {
        if (name == null || name.isEmpty()) {
            return "Default";
        }
        return camelize(sanitizeName(name));
    }

    /**
     * Custom filename per template so the output naming matches the plan.
     * <ul>
     *   <li>api.mustache          → {Tag}Endpoint.java</li>
     *   <li>api-interface.mustache → {Tag}Api.java</li>
     *   <li>restClient.mustache   → {Tag}Client.java</li>
     *   <li>apiException.mustache → {Tag}Exception.java</li>
     *   <li>errorHandler.mustache → {Tag}ErrorHandler.java</li>
     * </ul>
     */
    @Override
    public String apiFilename(String templateName, String tag) {
        String base = camelize(sanitizeName(tag));
        String folder = apiFileFolder();
        return switch (templateName) {
            case "api.mustache"           -> folder + File.separator + base + "Endpoint.java";
            case "api-interface.mustache" -> folder + File.separator + base + "Api.java";
            case "restClient.mustache"    -> folder + File.separator + base + "Client.java";
            case "apiException.mustache"  -> folder + File.separator + base + "Exception.java";
            case "errorHandler.mustache"  -> folder + File.separator + base + "ErrorHandler.java";
            default                       -> super.apiFilename(templateName, tag);
        };
    }

    @Override
    public String apiTestFilename(String templateName, String tag) {
        String base = camelize(sanitizeName(tag));
        String folder = apiTestFileFolder();
        return switch (templateName) {
            case "api-test.mustache" -> folder + File.separator + base + "EndpointTest.java";
            default -> super.apiTestFilename(templateName, tag);
        };
    }

    /**
     * Prepares schema metadata and the default endpoint prefix from the first top-level server unless configured.
     * Publication reflects configured server variable values and explicit path overrides.
     *
     * @param openAPI specification to generate
     */
    @Override
    public void preprocessOpenAPI(OpenAPI openAPI) {
        jsonStringEnums.preprocess(openAPI);
        captureRawDiscriminatorMappings(openAPI);
        allOfValidationSnapshot = AllOfValidationSupport.snapshot(openAPI, inputSpec);
        super.preprocessOpenAPI(openAPI);
        globalSecurityRequirements = openAPI.getSecurity() == null
                ? List.of()
                : new ArrayList<>(openAPI.getSecurity());

        String path = serverBasePath.isEmpty()
                ? ServerBasePathSupport.path(openAPI.getServers(), serverVariableOverrides())
                : ServerBasePathSupport.normalize(serverBasePath);
        additionalProperties.put(OPT_SERVER_BASE_PATH, path);

        // Serialize the spec so the openapi.yaml.mustache template can write it to
        // src/main/resources/META-INF/openapi.yaml (picked up by helidon-openapi at runtime)
        if (serverOpenApi) {
            try {
                OpenAPI published = serverBasePath.isEmpty() && serverVariableOverrides().isEmpty()
                        ? openAPI
                        : ServerBasePathSupport.publishedDocument(openAPI, serverBasePath.isEmpty() ? "" : path,
                                                                  serverVariableOverrides());
                String yamlContent = Yaml.pretty().writeValueAsString(published);
                additionalProperties.put("x-openapi-spec-yaml", yamlContent);
            } catch (Exception ignored) {
                // Serialization failed — spec file will be skipped
            }
        }
    }

    private void captureRawDiscriminatorMappings(io.swagger.v3.oas.models.OpenAPI openAPI) {
        if (openAPI.getComponents() == null || openAPI.getComponents().getSchemas() == null) {
            rawDiscriminatorMappingsBySchema = Map.of();
            return;
        }
        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        openAPI.getComponents().getSchemas().forEach((name, schema) -> {
            if (schema.getDiscriminator() != null && schema.getDiscriminator().getMapping() != null) {
                schema.getDiscriminator().getMapping().forEach((alias, targetRef) -> {
                    if (name.equals(schemaNameFromRef(targetRef))) {
                        throw unsupportedSelfMapping(name,
                                                     schema.getDiscriminator().getPropertyName(),
                                                     alias,
                                                     targetRef);
                    }
                });
                result.put(name, Collections.unmodifiableMap(new LinkedHashMap<>(schema.getDiscriminator().getMapping())));
            }
        });
        rawDiscriminatorMappingsBySchema = Map.copyOf(result);
    }

    private IllegalStateException unsupportedSelfMapping(String schemaName,
                                                         String propertyName,
                                                         String alias,
                                                         String targetRef) {
        return new IllegalStateException("Unsupported discriminator self-mapping for schema '" + schemaName
                + "' at #/components/schemas/" + schemaName + " in input specification '"
                + sanitizeDiagnosticReference(inputSpec)
                + "': discriminator property '" + propertyName + "', alias '" + alias + "', target '"
                + sanitizeDiagnosticReference(targetRef)
                + "'. The current Helidon JSON polymorphic runtime cannot safely route a base alias to the abstract "
                + "owning model. Define a concrete subtype for this alias, or remove the self-mapping when the base "
                + "is intended to be abstract.");
    }

    private String schemaNameFromRef(String schemaRef) {
        if (schemaRef == null || schemaRef.isBlank()) {
            return null;
        }
        int slash = schemaRef.lastIndexOf('/');
        return slash >= 0 ? schemaRef.substring(slash + 1) : schemaRef;
    }

    // Per-model: strip swagger 1.x annotation imports (not on Helidon SE classpath)
    @Override
    @SuppressWarnings("rawtypes")
    public CodegenModel fromModel(String name, Schema schema) {
        CodegenModel model = super.fromModel(name, schema);
        // AbstractJavaCodegen adds "ApiModel" / "ApiModelProperty" shorthand names to
        // codegenModel.imports when annotationLibrary == SWAGGER2.  These resolve via
        // importMapping to io.swagger.annotations.* which is not on the Helidon classpath.
        model.imports.remove("ApiModel");
        model.imports.remove("ApiModelProperty");
        model.imports.remove("Schema");   // also remove OpenAPI 3 schema annotation shorthand
        model.imports.remove("JsonInclude");
        model.imports.remove("JsonProperty");
        model.imports.remove("JsonNullable");   // openApiNullable wrapper — not used in our template
        boolean hasDeclaredProperties = hasDeclaredProperties(schema);
        model.vendorExtensions.put("x-has-declared-properties", hasDeclaredProperties);
        model.vendorExtensions.put("x-schema-nullable", Boolean.TRUE.equals(schema.getNullable()));
        Object discriminatorValue = extensionValue(schema, "x-discriminator-value");
        if (discriminatorValue == null && schema.getAllOf() != null) {
            for (Object memberObject : schema.getAllOf()) {
                if (memberObject instanceof Schema<?> member) {
                    discriminatorValue = extensionValue(member, "x-discriminator-value");
                    if (discriminatorValue != null) {
                        break;
                    }
                }
            }
        }
        if (discriminatorValue != null && !discriminatorValue.toString().isBlank()) {
            model.vendorExtensions.put("x-declared-discriminator-value", discriminatorValue.toString());
        }
        String legacyDiscriminatorValue = DiscriminatorSupport.inlineShorthand(schema);
        if (legacyDiscriminatorValue != null) {
            model.vendorExtensions.put("x-inline-discriminator-shorthand", legacyDiscriminatorValue);
        }
        Object representation = extensionValue(schema, EXT_DISCRIMINATOR_REPRESENTATION);
        if (representation != null) {
            DiscriminatorRepresentation parsed = parseDiscriminatorRepresentation(representation,
                    "schema extension '" + EXT_DISCRIMINATOR_REPRESENTATION
                            + "' on schema '" + name + "'");
            if (parsed == null) {
                throw new IllegalArgumentException("schema extension '" + EXT_DISCRIMINATOR_REPRESENTATION
                        + "' on schema '" + name + "' must be 'metadata' or 'readOnlyProperty'");
            }
            model.vendorExtensions.put("x-discriminator-representation",
                                       parsed.optionValue);
        }
        jsonStringEnums.markHttpParameterEnum(name, model);
        return model;
    }

    /**
     * Enriches the operation contract and resolves its route with operation, path-item, then root server precedence.
     * An explicit server base path replaces the prefix at every scope.
     *
     * @param path specification operation path
     * @param httpMethod HTTP method
     * @param operation specification operation
     * @param servers path-item servers, or {@code null} when inherited
     * @return enriched operation with its effective route
     */
    @Override
    public CodegenOperation fromOperation(String path,
                                          String httpMethod,
                                          Operation operation,
                                          List<Server> servers) {
        CodegenOperation op = super.fromOperation(path, httpMethod, operation, servers);
        jsonStringEnums.restoreInlineRequestEntityEnum(path, httpMethod, op);

        String prefix = additionalProperties.getOrDefault(OPT_SERVER_BASE_PATH, "/").toString();
        if (serverBasePath.isEmpty()) {
            prefix = ServerBasePathSupport.operationPrefix(operation, servers, serverVariableOverrides(), prefix);
        }
        op.vendorExtensions.put("x-helidon-operation-path",
                                "/".equals(prefix) ? op.path : prefix + ("/".equals(op.path) ? "" : op.path));

        // HTTP method annotation string (e.g. "@Http.GET")
        op.vendorExtensions.put("x-http-annotation", "@Http." + httpMethod.toUpperCase());
        if (op.operationId != null && !op.operationId.isEmpty()) {
            op.vendorExtensions.put("x-operation-id-capitalized",
                    Character.toUpperCase(op.operationId.charAt(0)) + op.operationId.substring(1));
        } else {
            op.vendorExtensions.put("x-operation-id-capitalized", "Operation");
        }

        // Determine the @Http.Consumes media type constant for this operation
        if (op.hasConsumes && op.consumes != null && !op.consumes.isEmpty()) {
            String mediaType = op.consumes.get(0).get("mediaType");
            if ("multipart/form-data".equals(mediaType)) {
                op.vendorExtensions.put("x-consumes-value", "MediaTypes.MULTIPART_FORM_DATA_VALUE");
                op.vendorExtensions.put("x-is-multipart", Boolean.TRUE);
            } else if ("application/x-www-form-urlencoded".equals(mediaType)) {
                op.vendorExtensions.put("x-consumes-value", "MediaTypes.APPLICATION_FORM_URLENCODED_VALUE");
                op.vendorExtensions.put("x-is-form-urlencoded", Boolean.TRUE);
            } else {
                op.vendorExtensions.put("x-consumes-value", toMediaTypeExpression(mediaType));
            }
        } else {
            op.vendorExtensions.put("x-consumes-value", "MediaTypes.APPLICATION_JSON_VALUE");
        }
        if (op.hasProduces && op.produces != null && !op.produces.isEmpty()) {
            op.vendorExtensions.put("x-produces-value",
                    toMediaTypeExpression(op.produces.get(0).get("mediaType")));
        }

        // Collapse form params into a single typed body parameter (Helidon has no @Http.FormParam)
        if (op.formParams != null && !op.formParams.isEmpty()) {
            boolean isMultipart = op.vendorExtensions.containsKey("x-is-multipart");
            String formParamNames = op.formParams.stream()
                    .map(p -> p.paramName)
                    .collect(Collectors.joining(", "));
            op.vendorExtensions.put("x-form-param-names", formParamNames);

            CodegenParameter synthetic = new CodegenParameter();
            synthetic.paramName = "formBody";
            synthetic.dataType = isMultipart ? "ReadableEntity" : "Parameters";
            synthetic.isBodyParam = true;
            synthetic.required = true;

            List<CodegenParameter> nonFormParams = new ArrayList<>(
                    op.allParams.stream().filter(p -> !p.isFormParam).collect(Collectors.toList()));
            nonFormParams.add(synthetic);
            op.allParams = nonFormParams;
            op.bodyParam = synthetic;
            op.formParams.clear();
        }

        // Mark optional query and header parameters so the templates can wrap them in Optional<>.
        // When configured, optional query list params remain plain List<T>.
        for (CodegenParameter param : op.allParams) {
            if ((param.isQueryParam || param.isHeaderParam) && !param.required) {
                boolean avoidOptionalListParam = param.isQueryParam && avoidOptionalListParams && param.isArray;
                if (!avoidOptionalListParam) {
                    param.vendorExtensions.put("x-optional", Boolean.TRUE);
                    param.vendorExtensions.put("x-bare-type", param.dataType);
                    param.dataType = "Optional<" + param.dataType + ">";
                }
            }
        }

        // Success status override (e.g. 201 for createPets)
        if (operation.getResponses() != null) {
            operation.getResponses().forEach((code, response) -> {
                if ("default".equals(code)) return;
                try {
                    int statusCode = Integer.parseInt(code);
                    if (statusCode > 200 && statusCode < 300) {
                        op.vendorExtensions.put("x-status-code", statusCode);
                    }
                    // Response headers on 2xx → @RestServer.Header (static) or @RestServer.ComputedHeader (dynamic)
                    if (statusCode >= 200 && statusCode < 300
                            && response.getHeaders() != null
                            && !response.getHeaders().isEmpty()) {
                        List<Map<String, String>> staticHeaders = new ArrayList<>();
                        List<Map<String, String>> computedHeaders = new ArrayList<>();
                        response.getHeaders().forEach((headerName, header) -> {
                            Object defaultVal = header.getSchema() != null
                                    ? header.getSchema().getDefault() : null;
                            if (defaultVal != null) {
                                Map<String, String> h = new HashMap<>();
                                h.put("name", headerName);
                                h.put("value", defaultVal.toString());
                                staticHeaders.add(h);
                            } else {
                                String fnName = headerNameToFunctionName(headerName);
                                Map<String, String> h = new HashMap<>();
                                h.put("name", headerName);
                                h.put("functionName", fnName);
                                h.put("className", Character.toUpperCase(fnName.charAt(0)) + fnName.substring(1));
                                computedHeaders.add(h);
                            }
                        });
                        if (!staticHeaders.isEmpty()) {
                            op.vendorExtensions.put("x-has-static-headers", Boolean.TRUE);
                            op.vendorExtensions.put("x-static-headers", staticHeaders);
                        }
                        if (!computedHeaders.isEmpty()) {
                            op.vendorExtensions.put("x-has-computed-headers", Boolean.TRUE);
                            op.vendorExtensions.put("x-computed-headers", computedHeaders);
                        }
                        if (!staticHeaders.isEmpty() || !computedHeaders.isEmpty()) {
                            op.vendorExtensions.put("x-has-response-headers", Boolean.TRUE);
                        }
                    }
                } catch (NumberFormatException ignored) {
                    // Non-numeric code — skip
                }
            });
        }

        // Security roles (scopes) from operation-level security requirements
        List<SecurityRequirement> effectiveSecurity = operation.getSecurity() != null
                ? operation.getSecurity()
                : globalSecurityRequirements;
        if (effectiveSecurity != null && !effectiveSecurity.isEmpty()) {
            List<String> roles = new ArrayList<>();
            effectiveSecurity.forEach(req ->
                    req.forEach((scheme, scopes) -> roles.addAll(scopes)));
            if (!roles.isEmpty()) {
                op.vendorExtensions.put("x-security-roles", roles);
                op.vendorExtensions.put("x-has-security-roles", Boolean.TRUE);
                // Pre-format as Java annotation value: single → "role", multiple → {"r1", "r2"}
                String rolesValue = roles.size() == 1
                        ? "\"" + roles.get(0) + "\""
                        : "{" + roles.stream()
                                .map(r -> "\"" + r + "\"")
                                .collect(Collectors.joining(", ")) + "}";
                op.vendorExtensions.put("x-roles-annotation-value", rolesValue);
            }
        }

        return op;
    }

    /**
     * Splits effective operation routes into a shared class path and method suffix, applying each server prefix once.
     *
     * @param objs operations grouped by tag
     * @param allModels generated models
     * @return enriched operations and template properties
     */
    @Override
    public OperationsMap postProcessOperationsWithModels(OperationsMap objs,
                                                         List<ModelMap> allModels) {
        OperationsMap result = super.postProcessOperationsWithModels(objs, allModels);
        OperationMap ops = result.getOperations();
        List<CodegenOperation> opList = ops.getOperation();
        if (opList == null || opList.isEmpty()) {
            return result;
        }

        // Compute the common path prefix for the @Http.Path class annotation.
        // NOTE: "basePath" is already used by additionalProperties (full server URL) and
        // would be overridden when DefaultGenerator merges additionalProperties into the
        // template context. Use a Helidon-specific key instead.
        String commonPath = ServerBasePathSupport.commonPath(opList);
        result.put("helidonBasePath", StringEscapeUtils.escapeJava(commonPath));

        // Per-operation: method-level sub-path and other enrichments
        boolean anyComputedHeaders = false;
        boolean anyOptionalQuery = false;
        boolean anySecurityRoles = false;
        boolean anyParamValidation = false;
        boolean anyRequestValidation = false;
        boolean anyFormOperations = false;
        boolean anyMultipartOperations = false;
        String errorModel = null;
        Map<String, Map<String, Object>> operationEnums = new LinkedHashMap<>();

        for (CodegenOperation op : opList) {
            // Sub-path (part after commonPath)
            String fullPath = ServerBasePathSupport.endpointPath(op);
            String subPath = fullPath.equals(commonPath) ? "" : fullPath;
            if (!"/".equals(commonPath) && fullPath.startsWith(commonPath)) {
                subPath = fullPath.substring(commonPath.length());
            }
            if (!subPath.isEmpty()) {
                op.vendorExtensions.put("x-method-path", StringEscapeUtils.escapeJava(subPath));
                op.vendorExtensions.put("x-has-method-path", Boolean.TRUE);
            }

            // Ensure returnType is never null (use "void" for no-body responses)
            if (op.returnType == null || op.returnType.isEmpty()) {
                op.returnType = "void";
            }
            op.vendorExtensions.put("x-return-type", op.returnType);
            op.vendorExtensions.put("x-is-void", "void".equals(op.returnType));

            // Accumulate flags
            if (op.vendorExtensions.containsKey("x-has-computed-headers")) {
                anyComputedHeaders = true;
            }
            if (op.allParams.stream().anyMatch(p -> p.vendorExtensions.containsKey("x-optional"))) {
                anyOptionalQuery = true;
            }
            // Parameter-level validation annotations
            for (CodegenParameter param : op.allParams) {
                jsonStringEnums.prepareInlineRequestEntityEnum(op, param);
                jsonStringEnums.promoteInlineOperationEnum(operationEnums,
                                                           ops.getClassname(),
                                                           op,
                                                           param,
                                                           value -> camelize(sanitizeName(value)));
                List<Map<String, Object>> paramValidations = buildParamValidationAnnotations(param);
                if (!paramValidations.isEmpty()) {
                    param.vendorExtensions.put("x-validation-annotations", paramValidations);
                    anyParamValidation = true;
                }
                if (param.isBodyParam && CascadingValidationSupport.apply(param, cascadingValidation, modelPackage)) {
                    anyParamValidation = true;
                    anyRequestValidation = true;
                }
            }
            if (op.vendorExtensions.containsKey("x-is-form-urlencoded")) anyFormOperations = true;
            if (op.vendorExtensions.containsKey("x-is-multipart")) anyMultipartOperations = true;

            if (op.vendorExtensions.containsKey("x-has-security-roles")) {
                anySecurityRoles = true;
            }

            // Find error model from non-2xx responses
            if (errorModel == null) {
                for (CodegenResponse resp : op.responses) {
                    if ((resp.is4xx || resp.is5xx || resp.isDefault) && resp.dataType != null) {
                        errorModel = resp.dataType;
                        break;
                    }
                }
            }
        }

        CascadingValidationSupport.addRequestEntityImports(result, opList, cascadingValidation, modelPackage);

        result.put("hasComputedHeaders", anyComputedHeaders);
        result.put("hasOptionalQueryParams", anyOptionalQuery);
        result.put("hasSecurityRoles", anySecurityRoles);
        result.put("hasParamValidation", anyParamValidation);
        result.put("hasFormOperations", anyFormOperations);
        result.put("hasMultipartOperations", anyMultipartOperations);
        jsonStringEnums.applyOperationEnums(result, operationEnums);
        if (anyParamValidation) {
            // Needed by pom.xml.mustache when only parameters (not models) use @Validation.*
            additionalProperties.put("hasValidation", Boolean.TRUE);
        }
        if (anyRequestValidation) {
            additionalProperties.put("hasRequestValidation", Boolean.TRUE);
        }

        // Also expose classname in operations context for templates that need it
        String tagBaseName = opList.get(0).baseName != null && !opList.get(0).baseName.isBlank()
                ? opList.get(0).baseName
                : (result.getOperations().get("baseName") != null
                        ? result.getOperations().get("baseName").toString()
                        : "Default");
        String classname = toApiName(tagBaseName);
        result.put("classname", classname);
        result.put("classnameLowercase", classname.toLowerCase());

        // Collect unique computed header function stubs (deduped by functionName).
        // We derive this from x-computed-headers directly to avoid relying on boolean flags.
        Map<String, Map<String, String>> byFnName = new LinkedHashMap<>();
        for (CodegenOperation op : opList) {
            @SuppressWarnings("unchecked")
            List<Map<String, String>> hdrs =
                    (List<Map<String, String>>) op.vendorExtensions.get("x-computed-headers");
            if (hdrs != null) {
                for (Map<String, String> h : hdrs) {
                    byFnName.putIfAbsent(h.get("functionName"), h);
                }
            }
        }
        if (!byFnName.isEmpty()) {
            anyComputedHeaders = true;
            List<Map<String, String>> headerFunctions = new ArrayList<>(byFnName.values());
            result.put("allComputedHeaders", headerFunctions);
            // Generate one file per computed header function implementation.
            generateComputedHeaderFunctionFiles(classname, headerFunctions);
        }
        result.put("errorModel", errorModel != null ? errorModel : "Object");
        if (anySecurityRoles) {
            // Visible to supporting-file templates (pom.xml, application.yaml) which only
            // see additionalProperties, not the per-tag OperationsMap.
            additionalProperties.put("hasSecurity", Boolean.TRUE);
        }

        return result;
    }

    private void generateComputedHeaderFunctionFiles(String apiClassName, List<Map<String, String>> headerFunctions) {
        String apiFolder = outputFolder + File.separator + sourceFolder + File.separator + apiPackage.replace('.', '/');
        for (Map<String, String> header : headerFunctions) {
            String classSuffix = header.get("className");
            String functionName = header.get("functionName");
            String headerName = header.get("name");
            if (classSuffix == null || functionName == null || headerName == null) {
                continue;
            }

            String className = apiClassName + classSuffix;
            Path file = Path.of(apiFolder, className + ".java");
            String content = String.format(
                    "package %s;%n%n"
                            + "import java.util.Optional;%n%n"
                            + "import io.helidon.http.Header;%n"
                            + "import io.helidon.http.HeaderName;%n"
                            + "import io.helidon.http.Http;%n"
                            + "import io.helidon.service.registry.Service;%n%n"
                            + "/**%n"
                            + " * Computes the {@code %s} response header.%n"
                            + " */%n"
                            + "@Service.Singleton%n"
                            + "@Service.Named(\"%s\")%n"
                            + "public class %s implements Http.HeaderFunction {%n%n"
                            + "    @Override%n"
                            + "    public Optional<Header> apply(HeaderName headerName) {%n"
                            + "        // TODO: compute the %s response header value, or return Optional.empty() to omit it%n"
                            + "        return Optional.empty();%n"
                            + "    }%n"
                            + "}%n",
                    apiPackage, headerName, functionName, className, headerName);

            try {
                Path parent = file.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(file, content, StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new RuntimeException("Failed to generate computed header function class: " + file, e);
            }
        }
    }

    // Per-model post-processing: mark required properties and validation constraints
    @Override
    public Map<String, ModelsMap> postProcessAllModels(Map<String, ModelsMap> objs) {
        Map<String, ModelsMap> result = super.postProcessAllModels(objs);
        Map<String, CodegenModel> modelsByClassname = new LinkedHashMap<>();
        List<CodegenModel> models = new ArrayList<>();

        for (ModelsMap modelsMap : result.values()) {
            for (ModelMap modelContainer : modelsMap.getModels()) {
                CodegenModel model = modelContainer.getModel();
                modelsByClassname.put(model.classname, model);
                models.add(model);
            }
        }

        Map<String, LinkedHashSet<String>> unionInterfacesByMember = new LinkedHashMap<>();
        EnumDiscriminatorSupport enumDiscriminators = new EnumDiscriminatorSupport(modelsByClassname, this::toEnumVarName);
        List<Runnable> discriminatorAccessors = new ArrayList<>();
        normalizeComposedModels(models, modelsByClassname, unionInterfacesByMember, enumDiscriminators,
                                discriminatorAccessors);
        applyUnionInterfaces(models, unionInterfacesByMember);
        applyAllOfDiscriminatorHierarchy(models, modelsByClassname, enumDiscriminators, discriminatorAccessors);
        enumDiscriminators.checkValid();
        discriminatorAccessors.forEach(Runnable::run);
        Set<String> topLevelStringEnums = jsonStringEnums.prepareModels(models);
        allOfValidationPropertiesBySchema = AllOfValidationSupport.validationProperties(
                allOfValidationSnapshot, this::toModelName, (name, schema) -> fromProperty(name, schema, false),
                property -> !buildValidationAnnotations(property).isEmpty());

        cascadingValidation = CascadingValidationSupport.analyze(
                models,
                modelsByClassname.keySet(),
                (model, property) -> AllOfValidationSupport.validationSources(
                                allOfValidationPropertiesBySchema, model, property).stream()
                        .anyMatch(source -> !buildValidationAnnotations(source).isEmpty()),
                (model, property) -> AllOfValidationSupport.validationSources(
                                allOfValidationPropertiesBySchema, model, property).stream()
                        .anyMatch(source -> source.required));
        boolean anyValidation = false;
        for (Map.Entry<String, ModelsMap> entry : result.entrySet()) {
            ModelsMap modelsMap = entry.getValue();
            for (ModelMap modelContainer : modelsMap.getModels()) {
                var model = modelContainer.getModel();
                modelContainer.put("runtimePolymorphicValidation",
                                   cascadingValidation.runtimePolymorphicTypes().contains(model.classname));
                if (topLevelStringEnums.contains(model.classname)) {
                    continue;
                }
                if (Boolean.TRUE.equals(model.vendorExtensions.get("x-is-union-interface"))) {
                    continue;
                }

                boolean modelHasValidation = cascadingValidation.participatingModels().contains(model.classname);
                if (cascadingValidation.runtimePolymorphicTypes().contains(model.classname)) {
                    CascadingValidationSupport.configureRuntimeValidationNames(model);
                }
                List<CodegenProperty> renderVars = cascadingValidation.propertiesByModel().get(model.classname);

                for (CodegenProperty prop : renderVars) {
                    prop.vendorExtensions.put("x-json-name-literal", JavaStringLiterals.toJavaStringLiteral(prop.baseName));
                    // Build @Validation.* annotations from OpenAPI constraints
                    List<CodegenProperty> validationSources = new ArrayList<>(allOfValidationPropertiesBySchema
                                                                                      .getOrDefault(model.classname,
                                                                                                    Map.of())
                                                                                      .getOrDefault(prop.baseName,
                                                                                                    List.of()));
                    List<CodegenProperty> inheritedSources = CascadingValidationSupport.validationSources(model,
                                                                                                          prop,
                                                                                                          cascadingValidation);
                    validationSources.addAll(inheritedSources);
                    CodegenProperty validationProperty = AllOfValidationSupport.merge(model, validationSources);
                    CascadingValidationSupport.validateRequiredOverride(model, validationProperty,
                            inheritedSources.subList(0, inheritedSources.size() - 1), cascadingValidation);
                    prop.required = validationProperty.required;
                    prop.isNullable = validationProperty.isNullable;
                    if (prop.required) {
                        prop.vendorExtensions.put("x-json-required", Boolean.TRUE);
                    }
                    List<Map<String, Object>> validationAnnotations = buildValidationAnnotations(validationProperty);
                    if (!validationAnnotations.isEmpty()) {
                        prop.vendorExtensions.put("x-validation-annotations", validationAnnotations);
                    }

                    CascadingValidationSupport.apply(prop,
                                                      cascadingValidation.modelNames(),
                                                      cascadingValidation.participatingModels(),
                                                      modelPackage);
                    // Format default value as a Java literal for field initializer
                    String javaDefault = ModelDefaultSupport.formatDefaultValue(prop);
                    if (javaDefault != null) {
                        prop.vendorExtensions.put("x-default-value", javaDefault);
                    }
                }

                CascadingValidationSupport.applyInherited(model, cascadingValidation, modelPackage, inheritedProperty -> {
                    CodegenProperty validationProperty = AllOfValidationSupport.merge(model,
                            AllOfValidationSupport.validationSources(allOfValidationPropertiesBySchema,
                                                                     model, inheritedProperty));
                    CascadingValidationSupport.validateRequiredOverride(model, validationProperty,
                                                                         List.of(inheritedProperty), cascadingValidation);
                    return buildValidationAnnotations(validationProperty);
                });

                if (cascadingValidation.runtimePolymorphicTypes().contains(model.classname)) {
                    List<CodegenProperty> validationProperties = new ArrayList<>(renderVars);
                    validationProperties.addAll(cascadingValidation.inheritedPropertiesByModel()
                                                        .getOrDefault(model.classname, List.of()));
                    model.vendorExtensions.put("x-runtime-validation-properties", validationProperties);
                }

                if (modelHasValidation) {
                    model.vendorExtensions.put("x-has-validations", Boolean.TRUE);
                    CascadingValidationSupport.addValidationImport(modelsMap);
                    anyValidation = true;
                }
            }
        }
        if (anyValidation) {
            additionalProperties.put("hasValidation", Boolean.TRUE);
        }
        modelServices.prepare(result, openAPI, this::toModelName);
        return result;
    }

    @Override
    public String modelFilename(String templateName, String modelName) {
        return "modelRegistryServices.mustache".equals(templateName)
                ? Path.of(modelFileFolder(), modelServices.serviceName(modelName) + ".java").toString()
                : super.modelFilename(templateName, modelName);
    }

    @Override
    public String modelFilename(String templateName, String modelName, String outputFolder) {
        return "modelRegistryServices.mustache".equals(templateName)
                ? Path.of(outputFolder, modelServices.serviceName(modelName) + ".java").toString()
                : super.modelFilename(templateName, modelName, outputFolder);
    }

    private void normalizeComposedModels(List<CodegenModel> models,
                                         Map<String, CodegenModel> modelsByClassname,
                                         Map<String, LinkedHashSet<String>> unionInterfacesByMember,
                                         EnumDiscriminatorSupport enumDiscriminators,
                                         List<Runnable> discriminatorAccessors) {
        for (CodegenModel model : models) {
            model.vendorExtensions.put("x-render-vars", model.vars);
        }
        for (CodegenModel model : models) {
            if (model.oneOf.isEmpty() && model.anyOf.isEmpty() && !model.allOf.isEmpty()) {
                normalizeAllOfModel(model, modelsByClassname);
            }
        }
        for (CodegenModel model : models) {
            if ((!model.oneOf.isEmpty() || !model.anyOf.isEmpty()) && shouldRenderAsUnionInterface(model)) {
                normalizeUnionModel(model, modelsByClassname, unionInterfacesByMember, enumDiscriminators,
                                    discriminatorAccessors);
            }
        }
    }

    private boolean shouldRenderAsUnionInterface(CodegenModel model) {
        Object hasDeclaredProperties = model.vendorExtensions.get("x-has-declared-properties");
        return !Boolean.TRUE.equals(hasDeclaredProperties);
    }

    private void normalizeUnionModel(CodegenModel model,
                                     Map<String, CodegenModel> modelsByClassname,
                                     Map<String, LinkedHashSet<String>> unionInterfacesByMember,
                                     EnumDiscriminatorSupport enumDiscriminators,
                                     List<Runnable> discriminatorAccessors) {
        String kind = !model.oneOf.isEmpty() ? "oneOf" : "anyOf";
        List<String> members = new ArrayList<>(!model.oneOf.isEmpty() ? model.oneOf : model.anyOf);
        CodegenComposedSchemas composedSchemas = model.getComposedSchemas();
        if (members.isEmpty() && composedSchemas != null) {
            List<CodegenProperty> composedMembers = "oneOf".equals(kind)
                    ? composedSchemas.getOneOf()
                    : composedSchemas.getAnyOf();
            if (composedMembers != null) {
                members = composedMembers.stream()
                        .map(CodegenProperty::getDataType)
                        .filter(type -> type != null && !type.isBlank())
                        .collect(Collectors.toCollection(ArrayList::new));
            }
        }

        model.vendorExtensions.put("x-is-union-interface", Boolean.TRUE);
        model.vendorExtensions.put("x-composition-kind", kind);
        assertSupportedUnionMembers(model, kind, members, modelsByClassname);
        List<Map<String, Object>> unionMembers = buildUnionMembers(model, members, modelsByClassname);
        model.vendorExtensions.put("x-union-members", unionMembers);
        String discriminatorKey = model.discriminator != null ? model.discriminator.getPropertyBaseName() : null;
        if ((discriminatorKey == null || discriminatorKey.isBlank()) && model.discriminator != null) {
            discriminatorKey = model.discriminator.getPropertyName();
        }
        if (discriminatorKey != null && !discriminatorKey.isBlank()) {
            model.vendorExtensions.put("x-union-discriminator-key", discriminatorKey);
            model.vendorExtensions.put("x-union-discriminator-key-literal",
                                       JavaStringLiterals.toJavaStringLiteral(discriminatorKey));
            model.vendorExtensions.put("x-has-union-discriminator", Boolean.TRUE);
            applyUnionDiscriminatorRepresentation(model, members, modelsByClassname, discriminatorKey, unionMembers,
                                                  enumDiscriminators, discriminatorAccessors);
        }
        // The converter buffers the complete object, so discriminator lookup is property-order independent.
        model.vendorExtensions.put("x-use-union-converter", Boolean.TRUE);
        model.vendorExtensions.put("x-render-vars", List.of());
        model.vendorExtensions.put("x-union-requires-exactly-one", "oneOf".equals(kind));
        model.vendorExtensions.put("x-union-requires-unique-best-match", "anyOf".equals(kind));
        model.vendorExtensions.put("x-union-nullable",
                                   Boolean.TRUE.equals(model.vendorExtensions.get("x-schema-nullable")));

        for (String member : members) {
            unionInterfacesByMember.computeIfAbsent(member, ignored -> new LinkedHashSet<>())
                    .add(model.classname);
        }
    }

    private void assertSupportedUnionMembers(CodegenModel unionModel,
                                             String kind,
                                             List<String> members,
                                             Map<String, CodegenModel> modelsByClassname) {
        for (String member : members) {
            CodegenModel memberModel = modelsByClassname.get(member);
            if (isSupportedUnionObjectMember(memberModel)) {
                continue;
            }

            throw new IllegalStateException("Unsupported " + kind + " member '" + member
                    + "' for composed schema '" + unionModel.classname + "'. "
                    + "Helidon declarative composed schema converters currently support only referenced object "
                    + "model members.");
        }
    }

    private boolean isSupportedUnionObjectMember(CodegenModel model) {
        return model != null
                && !model.isAlias
                && !model.isPrimitiveType
                && !model.isArray
                && !model.isMap
                && !model.isEnum
                && !model.isFreeFormObject
                && model.oneOf.isEmpty()
                && model.anyOf.isEmpty();
    }

    private void normalizeAllOfModel(CodegenModel model, Map<String, CodegenModel> modelsByClassname) {
        CodegenComposedSchemas composedSchemas = model.getComposedSchemas();
        if (composedSchemas == null || composedSchemas.getAllOf() == null || composedSchemas.getAllOf().isEmpty()) {
            model.vendorExtensions.put("x-render-vars", model.vars);
            return;
        }

        List<CodegenProperty> allOfSchemas = composedSchemas.getAllOf();
        List<CodegenProperty> referencedModels = allOfSchemas.stream()
                .filter(member -> member.getRef() != null && member.getDataType() != null)
                .toList();

        model.vendorExtensions.put("x-composition-kind", "allOf");

        if (referencedModels.size() == 1) {
            CodegenProperty parentMember = referencedModels.get(0);
            String parentType = parentMember.getDataType();
            model.vendorExtensions.put("x-extends-model", parentType);

            Set<String> localPropertyNames = localAllOfPropertyNames(allOfSchemas, parentMember, modelsByClassname);
            List<CodegenProperty> localProperties = selectPropertiesByName(model.vars, localPropertyNames);
            if (localProperties.isEmpty()) {
                CodegenModel parentModel = modelsByClassname.get(parentType);
                localProperties = excludeInheritedProperties(model.vars, parentModel);
            }
            model.vendorExtensions.put("x-render-vars", localProperties);
        } else {
            model.vendorExtensions.put("x-render-vars", model.vars);
        }
    }

    private void applyUnionInterfaces(List<CodegenModel> models,
                                      Map<String, LinkedHashSet<String>> unionInterfacesByMember) {
        for (CodegenModel model : models) {
            LinkedHashSet<String> implementedInterfaces = unionInterfacesByMember.get(model.classname);
            if (implementedInterfaces == null || implementedInterfaces.isEmpty()) {
                continue;
            }

            model.vendorExtensions.put("x-has-implements-models", Boolean.TRUE);
            model.vendorExtensions.put("x-implements-models", toNamedList(new ArrayList<>(implementedInterfaces)));
        }
    }

    private void applyAllOfDiscriminatorHierarchy(List<CodegenModel> models,
                                                  Map<String, CodegenModel> modelsByClassname,
                                                  EnumDiscriminatorSupport enumDiscriminators,
                                                  List<Runnable> discriminatorAccessors) {
        Map<String, List<String>> subtypeNamesByParent = new LinkedHashMap<>();

        for (CodegenModel model : models) {
            String parentType = (String) model.vendorExtensions.get("x-extends-model");
            if (parentType == null || parentType.isBlank()) {
                continue;
            }

            if (!modelsByClassname.containsKey(parentType)) {
                continue;
            }
            subtypeNamesByParent.computeIfAbsent(parentType, ignored -> new ArrayList<>()).add(model.classname);
        }

        Map<String, Map<String, String>> aliasesByParent = new LinkedHashMap<>();
        DiscriminatorSupport.Hierarchy hierarchy = new DiscriminatorSupport.Hierarchy(subtypeNamesByParent,
                                                                                       modelsByClassname,
                                                                                       this::discriminatorKey);
        List<String> parentTypes = new ArrayList<>(subtypeNamesByParent.keySet());
        parentTypes.sort((left, right) -> Integer.compare(hierarchy.depth(left), hierarchy.depth(right)));
        parentTypes.forEach(parentType -> {
            CodegenModel parentModel = modelsByClassname.get(parentType);
            if (parentModel != null && parentModel.discriminator != null) {
                List<String> concreteSubtypeNames = hierarchy.concreteSubtypeNames(parentType);
                Map<String, String> descendantAliases = hierarchy.descendantAliases(parentType,
                                                                                      concreteSubtypeNames,
                                                                                      aliasesByParent);
                aliasesByParent.put(parentType,
                                    validateAndResolveAliases(parentModel,
                                                              concreteSubtypeNames,
                                                              descendantAliases,
                                                              hierarchy,
                                                              modelsByClassname));
            }
        });

        subtypeNamesByParent.forEach((parentType, subtypeNames) -> {
            CodegenModel parentModel = modelsByClassname.get(parentType);
            if (parentModel == null || parentModel.discriminator == null || subtypeNames.isEmpty()) {
                return;
            }

            String discriminatorKey = discriminatorKey(parentModel);
            if (discriminatorKey == null || discriminatorKey.isBlank()) {
                return;
            }

            List<String> concreteSubtypeNames = hierarchy.concreteSubtypeNames(parentType);
            Map<String, String> aliasesBySubtype = aliasesByParent.getOrDefault(parentType, Map.of());
            Map<String, String> subtypeByAlias = new LinkedHashMap<>();
            aliasesBySubtype.forEach((subtype, alias) -> {
                String previousSubtype = subtypeByAlias.putIfAbsent(alias, subtype);
                if (previousSubtype != null && !previousSubtype.equals(subtype)) {
                    throw discriminatorMappingFailure(parentModel,
                                                      "concrete descendants '" + previousSubtype + "' and '"
                                                              + subtype + "' share canonical alias '" + alias + "'");
                }
            });
            List<Map<String, Object>> sortedSubtypes = concreteSubtypeNames.stream()
                    .map(name -> polymorphicSubtype(name, aliasesBySubtype.get(name)))
                    .sorted((left, right) -> left.get("alias").toString().compareTo(right.get("alias").toString()))
                    .collect(Collectors.toCollection(ArrayList::new));
            for (int i = 0; i < sortedSubtypes.size(); i++) {
                sortedSubtypes.get(i).put("last", i == sortedSubtypes.size() - 1);
            }

            parentModel.vendorExtensions.put("x-has-polymorphic-subtypes", Boolean.TRUE);
            parentModel.vendorExtensions.put("x-polymorphic-key", discriminatorKey);
            parentModel.vendorExtensions.put("x-polymorphic-key-literal",
                                             JavaStringLiterals.toJavaStringLiteral(discriminatorKey));
            parentModel.vendorExtensions.put("x-polymorphic-subtypes", sortedSubtypes);
            parentModel.vendorExtensions.put("x-abstract-polymorphic-base", Boolean.TRUE);
            if (aliasesBySubtype.values().stream().anyMatch(DiscriminatorSupport::requiresCustomConverter)) {
                parentModel.vendorExtensions.put("x-use-polymorphic-converter", Boolean.TRUE);
            }

            CodegenProperty discriminatorProperty = DiscriminatorSupport.property(parentModel, discriminatorKey);
            removeRenderedDiscriminatorProperty(parentModel, discriminatorKey);
            for (String subtypeName : hierarchy.descendantNames(parentType)) {
                removeRenderedDiscriminatorProperty(modelsByClassname.get(subtypeName), discriminatorKey);
            }
            DiscriminatorSupport.Property declaration = discriminatorProperty == null
                    ? null : new DiscriminatorSupport.Property(parentModel, discriminatorProperty);
            for (String subtypeName : concreteSubtypeNames) {
                enumDiscriminators.validate(parentModel, discriminatorKey, declaration,
                                            aliasesBySubtype.get(subtypeName), subtypeName);
            }
            DiscriminatorRepresentation representation = discriminatorRepresentation(parentModel,
                                                                                        discriminatorProperty != null);
            if (representation == DiscriminatorRepresentation.READ_ONLY_PROPERTY) {
                discriminatorAccessors.add(() -> {
                    Map<String, Object> abstractAccessor = discriminatorAccessor(discriminatorKey,
                                                                                  discriminatorProperty,
                                                                                  null);
                    DiscriminatorSupport.addAccessor(parentModel, "x-abstract-discriminator-accessors", abstractAccessor);
                    if (discriminatorProperty != null && discriminatorProperty.isEnum) {
                        parentModel.vendorExtensions.put("x-discriminator-enum-properties",
                                                         List.of(discriminatorProperty));
                    }
                    for (String subtypeName : concreteSubtypeNames) {
                        CodegenModel subtype = modelsByClassname.get(subtypeName);
                        String alias = aliasesBySubtype.get(subtypeName);
                        String valueExpression = enumDiscriminators.valueExpression(declaration, alias);
                        DiscriminatorSupport.addAccessor(subtype,
                                                         "x-concrete-discriminator-accessors",
                                                         discriminatorAccessor(discriminatorKey,
                                                                               discriminatorProperty,
                                                                               valueExpression));
                    }
                });
            }
        });
    }

    private Map<String, Object> polymorphicSubtype(String name, String alias) {
        String fieldBase = toVarName(name);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("alias", alias);
        result.put("aliasLiteral", JavaStringLiterals.toJavaStringLiteral(alias));
        result.put("deserializerField", fieldBase + "Deserializer");
        result.put("name", name);
        result.put("serializerField", fieldBase + "Serializer");
        return result;
    }

    private void applyUnionDiscriminatorRepresentation(CodegenModel unionModel,
                                                        List<String> members,
                                                        Map<String, CodegenModel> modelsByClassname,
                                                        String discriminatorKey,
                                                        List<Map<String, Object>> unionMembers,
                                                        EnumDiscriminatorSupport enumDiscriminators,
                                                        List<Runnable> discriminatorAccessors) {
        List<DiscriminatorSupport.Property> discriminatorProperties = members.stream()
                .map(modelsByClassname::get)
                .map(model -> DiscriminatorSupport.inheritedProperty(model,
                                                                      discriminatorKey,
                                                                      modelsByClassname,
                                                                      DiscriminatorSupport::renderVars,
                                                                      DiscriminatorSupport::property))
                .filter(java.util.Objects::nonNull)
                .toList();
        DiscriminatorSupport.Property discriminatorProperty = DiscriminatorSupport.commonProperty(
                discriminatorKey,
                discriminatorProperties,
                reason -> discriminatorMappingFailure(unionModel, reason));
        boolean declared = discriminatorProperty != null;
        for (String member : members) {
            removeRenderedDiscriminatorProperty(modelsByClassname.get(member), discriminatorKey);
        }

        for (Map<String, Object> unionMember : unionMembers) {
            enumDiscriminators.validate(unionModel, discriminatorKey, discriminatorProperty,
                                        unionMember.get("alias").toString(), unionMember.get("name").toString());
        }
        if (discriminatorRepresentation(unionModel, declared) != DiscriminatorRepresentation.READ_ONLY_PROPERTY) {
            return;
        }

        discriminatorAccessors.add(() -> {
            Map<String, Object> abstractAccessor = unionDiscriminatorAccessor(discriminatorKey,
                                                                              discriminatorProperty,
                                                                              null);
            DiscriminatorSupport.addAccessor(unionModel, "x-abstract-discriminator-accessors", abstractAccessor);
            for (Map<String, Object> unionMember : unionMembers) {
                CodegenModel member = modelsByClassname.get(unionMember.get("name").toString());
                String valueExpression = enumDiscriminators.valueExpression(discriminatorProperty,
                                                                           unionMember.get("alias").toString());
                DiscriminatorSupport.addAccessor(member,
                                                 "x-concrete-discriminator-accessors",
                                                 unionDiscriminatorAccessor(discriminatorKey,
                                                                             discriminatorProperty,
                                                                             valueExpression));
            }
        });
    }

    private Map<String, Object> unionDiscriminatorAccessor(String discriminatorKey,
                                                           DiscriminatorSupport.Property discriminatorProperty,
                                                           String valueExpression) {
        if (discriminatorProperty == null) {
            return discriminatorAccessor(discriminatorKey, null, valueExpression);
        }
        Map<String, Object> result = discriminatorAccessor(discriminatorKey,
                                                            discriminatorProperty.property(),
                                                            valueExpression);
        result.put("type", DiscriminatorSupport.qualifiedType(discriminatorProperty));
        return result;
    }

    private Map<String, String> validateAndResolveAliases(CodegenModel owner,
                                                          List<String> subtypeNames,
                                                          Map<String, CodegenModel> modelsByClassname) {
        return validateAndResolveAliases(owner, subtypeNames, Map.of(), null, modelsByClassname);
    }

    private Map<String, String> validateAndResolveAliases(CodegenModel owner,
                                                          List<String> concreteSubtypeNames,
                                                          Map<String, String> descendantAliases,
                                                          DiscriminatorSupport.Hierarchy hierarchy,
                                                          Map<String, CodegenModel> modelsByClassname) {
        Map<String, List<String>> explicitAliasesBySubtype = new LinkedHashMap<>();
        Map<String, String> mapping = rawDiscriminatorMappingsBySchema.get(owner.schemaName);
        if (mapping == null) {
            mapping = owner.discriminator.getMapping();
        }
        if (mapping != null) {
            for (Map.Entry<String, String> entry : mapping.entrySet()) {
                String alias = entry.getKey();
                String targetRef = entry.getValue();
                String target = modelNameFromSchemaRef(targetRef);
                if (owner.classname.equals(target)) {
                    throw unsupportedSelfMapping(owner, alias, targetRef);
                }
                List<String> resolvedTargets = concreteSubtypeNames.contains(target)
                        ? List.of(target)
                        : hierarchy == null ? List.of() : hierarchy.mappingTargets(target, concreteSubtypeNames);
                if (resolvedTargets.size() != 1) {
                    throw discriminatorMappingFailure(owner,
                                                      "alias '" + alias + "' targets '"
                                                              + sanitizeDiagnosticReference(targetRef)
                                                              + "', which does not resolve to exactly one concrete subtype");
                }
                explicitAliasesBySubtype.computeIfAbsent(resolvedTargets.getFirst(), ignored -> new ArrayList<>())
                        .add(alias);
            }
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (String subtypeName : concreteSubtypeNames) {
            List<String> aliases = explicitAliasesBySubtype.getOrDefault(subtypeName, List.of());
            if (aliases.size() > 1) {
                throw discriminatorMappingFailure(owner,
                                                  "concrete subtype '" + subtypeName + "' has multiple explicit aliases "
                                                          + aliases + "; one canonical serialized alias is required");
            }
            if (aliases.size() == 1) {
                result.put(subtypeName, aliases.get(0));
                continue;
            }
            CodegenModel subtype = modelsByClassname.get(subtypeName);
            Object declaredValue = subtype.vendorExtensions.get("x-declared-discriminator-value");
            if (declaredValue == null) {
                Object shorthand = subtype.vendorExtensions.get("x-inline-discriminator-shorthand");
                if (DiscriminatorSupport.isDeclaredEnumValue(
                        DiscriminatorSupport.property(owner, discriminatorKey(owner)),
                        shorthand,
                        DiscriminatorSupport::enumValues)) {
                    declaredValue = shorthand;
                }
            }
            String implicitAlias = declaredValue == null || declaredValue.toString().isBlank()
                    ? descendantAliases.getOrDefault(subtypeName,
                            subtype.schemaName == null || subtype.schemaName.isBlank() ? subtypeName : subtype.schemaName)
                    : declaredValue.toString();
            result.put(subtypeName, implicitAlias);
        }
        return result;
    }

    private IllegalStateException unsupportedSelfMapping(CodegenModel owner, String alias, String targetRef) {
        return new IllegalStateException("Unsupported discriminator self-mapping for schema '" + owner.schemaName
                + "' at " + schemaLocation(owner) + " in input specification '"
                + sanitizeDiagnosticReference(inputSpec) + "': discriminator property '"
                + discriminatorKey(owner) + "', alias '" + alias + "', target '"
                + sanitizeDiagnosticReference(targetRef) + "'. "
                + "The current Helidon JSON polymorphic runtime cannot safely route a base alias to the abstract "
                + "owning model. Define a concrete subtype for this alias, or remove the self-mapping when the base "
                + "is intended to be abstract.");
    }

    private IllegalStateException discriminatorMappingFailure(CodegenModel owner, String reason) {
        return new IllegalStateException("Invalid discriminator mapping for schema '" + owner.schemaName + "' at "
                + schemaLocation(owner) + " in input specification '" + sanitizeDiagnosticReference(inputSpec)
                + "', discriminator property '"
                + discriminatorKey(owner) + "': " + reason + ".");
    }

    static String sanitizeDiagnosticReference(String value) {
        return DiscriminatorSupport.sanitizeDiagnosticReference(value);
    }

    private String schemaLocation(CodegenModel model) {
        return "#/components/schemas/" + (model.schemaName == null ? model.classname : model.schemaName);
    }

    private String discriminatorKey(CodegenModel model) {
        if (model == null || model.discriminator == null) {
            return null;
        }
        String result = model.discriminator.getPropertyBaseName();
        return result == null || result.isBlank() ? model.discriminator.getPropertyName() : result;
    }

    private DiscriminatorRepresentation discriminatorRepresentation(CodegenModel owner, boolean declared) {
        Object schemaOverride = owner.vendorExtensions.get("x-discriminator-representation");
        if (schemaOverride != null) {
            return parseDiscriminatorRepresentation(schemaOverride,
                    "schema extension '" + EXT_DISCRIMINATOR_REPRESENTATION + "' on schema '" + owner.schemaName + "'");
        }
        if (discriminatorRepresentation != null) {
            return discriminatorRepresentation;
        }
        return declared ? DiscriminatorRepresentation.READ_ONLY_PROPERTY : DiscriminatorRepresentation.METADATA;
    }

    private DiscriminatorRepresentation parseDiscriminatorRepresentation(Object value, String source) {
        String normalized = String.valueOf(value).trim();
        if ("schema-driven".equals(normalized)) {
            return null;
        }
        for (DiscriminatorRepresentation candidate : DiscriminatorRepresentation.values()) {
            if (candidate.optionValue.equals(normalized)) {
                return candidate;
            }
        }
        throw new IllegalArgumentException(source + " must be 'metadata' or 'readOnlyProperty', but was '"
                + normalized + "'");
    }

    private void removeRenderedDiscriminatorProperty(CodegenModel model, String discriminatorKey) {
        if (model == null) {
            return;
        }
        List<CodegenProperty> filtered = DiscriminatorSupport.renderVars(model).stream()
                .filter(property -> !DiscriminatorSupport.isProperty(property, discriminatorKey))
                .toList();
        model.vendorExtensions.put("x-render-vars", filtered);
    }

    private Map<String, Object> discriminatorAccessor(String discriminatorKey,
                                                      CodegenProperty property,
                                                      String valueExpression) {
        Map<String, Object> result = new LinkedHashMap<>();
        String name = property == null ? toVarName(discriminatorKey) : property.name;
        result.put("name", name);
        result.put("fieldName", name);
        result.put("nameLiteral", JavaStringLiterals.toJavaStringLiteral(discriminatorKey));
        result.put("type", property == null ? "String" : property.datatypeWithEnum);
        if (valueExpression != null) {
            result.put("valueExpression", valueExpression);
        }
        return result;
    }


    private Set<String> localAllOfPropertyNames(List<CodegenProperty> allOfSchemas,
                                                CodegenProperty parentMember,
                                                Map<String, CodegenModel> modelsByClassname) {
        Set<String> names = new LinkedHashSet<>();
        for (CodegenProperty member : allOfSchemas) {
            if (member == parentMember) {
                continue;
            }

            if (member.vars != null && !member.vars.isEmpty()) {
                member.vars.stream()
                        .map(CodegenProperty::getName)
                        .forEach(names::add);
                continue;
            }

            CodegenModel referencedModel = modelsByClassname.get(member.getDataType());
            if (referencedModel != null && referencedModel.vars != null) {
                referencedModel.vars.stream()
                        .map(CodegenProperty::getName)
                        .forEach(names::add);
            }
        }
        return names;
    }

    private List<CodegenProperty> selectPropertiesByName(List<CodegenProperty> properties, Collection<String> names) {
        if (names == null || names.isEmpty()) {
            return List.of();
        }

        Set<String> wanted = new HashSet<>(names);
        return properties.stream()
                .filter(prop -> wanted.contains(prop.name))
                .toList();
    }

    private List<CodegenProperty> excludeInheritedProperties(List<CodegenProperty> properties, CodegenModel parentModel) {
        if (parentModel == null || parentModel.vars == null || parentModel.vars.isEmpty()) {
            return properties;
        }

        Set<String> inheritedNames = parentModel.vars.stream()
                .map(CodegenProperty::getName)
                .collect(Collectors.toCollection(HashSet::new));

        return properties.stream()
                .filter(prop -> !inheritedNames.contains(prop.name))
                .toList();
    }

    private List<Map<String, Object>> toNamedList(List<String> names) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) {
            result.add(Map.of(
                    "name", names.get(i),
                    "last", i == names.size() - 1));
        }
        return result;
    }

    private List<Map<String, Object>> buildUnionMembers(CodegenModel unionModel,
                                                        List<String> members,
                                                        Map<String, CodegenModel> modelsByClassname) {
        Map<String, String> aliasesByModel = unionAliasesByModel(unionModel, members, modelsByClassname);
        List<Map<String, Object>> result = new ArrayList<>();
        for (int i = 0; i < members.size(); i++) {
            String member = members.get(i);
            CodegenModel memberModel = modelsByClassname.get(member);
            List<String> requiredProperties = propertyNames(memberModel != null ? memberModel.requiredVars : List.of());
            List<String> allProperties = propertyNames(memberModel != null ? memberModel.allVars : List.of());
            String alias = aliasesByModel.getOrDefault(member, member);
            String fieldBase = toVarName(member);

            result.add(Map.of(
                    "name", member,
                    "alias", alias,
                    "aliasLiteral", JavaStringLiterals.toJavaStringLiteral(alias),
                    "serializerField", fieldBase + "Serializer",
                    "deserializerField", fieldBase + "Deserializer",
                    "requiredPropertiesLiteral", toStringArrayLiteral(requiredProperties),
                    "propertyNamesLiteral", toStringArrayLiteral(allProperties),
                    "constraintsLiteral", UnionBranchConstraints.toConstraintListLiteral(memberModel),
                    "last", i == members.size() - 1));
        }
        return result;
    }

    private Map<String, String> unionAliasesByModel(CodegenModel unionModel,
                                                    List<String> members,
                                                    Map<String, CodegenModel> modelsByClassname) {
        Map<String, String> aliasesByModel = new LinkedHashMap<>();
        if (unionModel.discriminator != null) {
            aliasesByModel.putAll(validateAndResolveAliases(unionModel, members, modelsByClassname));
        }

        for (String member : members) {
            aliasesByModel.putIfAbsent(member, member);
        }
        return aliasesByModel;
    }

    private String modelNameFromSchemaRef(String schemaRef) {
        if (schemaRef == null || schemaRef.isBlank()) {
            return null;
        }
        int slash = schemaRef.lastIndexOf('/');
        String schemaName = slash >= 0 ? schemaRef.substring(slash + 1) : schemaRef;
        return toModelName(schemaName);
    }

    private List<String> propertyNames(List<CodegenProperty> properties) {
        if (properties == null) {
            return List.of();
        }

        LinkedHashSet<String> names = new LinkedHashSet<>();
        for (CodegenProperty property : properties) {
            if (property != null && property.name != null && !property.name.isBlank()) {
                names.add(property.name);
            }
        }
        return new ArrayList<>(names);
    }

    private String toStringArrayLiteral(List<String> values) {
        if (values == null || values.isEmpty()) {
            return "new String[0]";
        }

        return "new String[] {"
                + values.stream()
                        .map(JavaStringLiterals::toJavaStringLiteral)
                        .collect(Collectors.joining(", "))
                + "}";
    }

    private Object extensionValue(Schema<?> schema, String name) {
        if (schema == null || schema.getExtensions() == null) {
            return null;
        }
        return schema.getExtensions().get(name);
    }

    private boolean hasDeclaredProperties(Schema<?> schema) {
        if (schema == null) {
            return false;
        }

        if (schema.getProperties() != null && !schema.getProperties().isEmpty()) {
            return true;
        }

        if (schema.getAllOf() == null || schema.getAllOf().isEmpty()) {
            return false;
        }

        for (Schema<?> member : schema.getAllOf()) {
            if (member != null && member.get$ref() == null && hasDeclaredProperties(member)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Converts a response header name to a camelCase {@code @RestServer.ComputedHeader} function name.
     * e.g. {@code "x-next"} → {@code "xNextHeaderFn"}, {@code "Cache-Control"} → {@code "cacheControlHeaderFn"}.
     */
    private String headerNameToFunctionName(String headerName) {
        String[] parts = headerName.split("-");
        StringBuilder sb = new StringBuilder(parts[0].toLowerCase());
        for (int i = 1; i < parts.length; i++) {
            if (!parts[i].isEmpty()) {
                sb.append(Character.toUpperCase(parts[i].charAt(0)));
                if (parts[i].length() > 1) sb.append(parts[i].substring(1).toLowerCase());
            }
        }
        sb.append("HeaderFn");
        return sb.toString();
    }

    /**
     * Converts an OpenAPI media type string into a Java expression suitable for {@code @Http.Consumes}
     * or {@code @Http.Produces}. Known Helidon constants are used when available; otherwise a string
     * literal is emitted.
     */
    private String toMediaTypeExpression(String mediaType) {
        if (mediaType == null || mediaType.isBlank()) {
            return "MediaTypes.APPLICATION_JSON_VALUE";
        }
        return switch (mediaType) {
            case "application/json" -> "MediaTypes.APPLICATION_JSON_VALUE";
            case "application/x-www-form-urlencoded" -> "MediaTypes.APPLICATION_FORM_URLENCODED_VALUE";
            case "multipart/form-data" -> "MediaTypes.MULTIPART_FORM_DATA_VALUE";
            case "text/plain" -> "MediaTypes.TEXT_PLAIN_VALUE";
            case "application/octet-stream" -> "MediaTypes.APPLICATION_OCTET_STREAM_VALUE";
            case "text/event-stream" -> "MediaTypes.TEXT_EVENT_STREAM_VALUE";
            default -> "\"" + mediaType.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        };
    }

    /**
     * Maps OpenAPI schema constraints on a property to Helidon {@code @Validation.*} annotations.
     */
    private List<Map<String, Object>> buildValidationAnnotations(CodegenProperty prop) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (prop.required && !prop.isNullable) {
            result.add(Map.of("annotation", "@Validation.NotNull"));
        }

        if (prop.isString && !prop.vendorExtensions.containsKey("x-enum-wire-constraints-validated")) {
            // minLength / maxLength → @Validation.String.Length
            if (prop.minLength != null || prop.maxLength != null) {
                List<String> attrs = new ArrayList<>();
                if (prop.minLength != null) attrs.add("min = " + prop.minLength);
                if (prop.maxLength != null) attrs.add("value = " + prop.maxLength);
                result.add(Map.of("annotation",
                        "@Validation.String.Length(" + String.join(", ", attrs) + ")"));
            }
            // pattern → @Validation.String.Pattern
            if (prop.pattern != null && !prop.pattern.isEmpty()) {
                String literal = JavaStringLiterals.toJavaStringLiteral(prop.pattern);
                result.add(Map.of("annotation", "@Validation.String.Pattern(" + literal + ")"));
            }
        } else if (prop.isInteger) {
            addIntegerBounds(result, prop.minimum, prop.exclusiveMinimum, prop.maximum, prop.exclusiveMaximum);
            Integer multipleOf = toIntMultipleOfValue(prop.multipleOf);
            if (multipleOf != null) {
                result.add(Map.of("annotation", "@Validation.Integer.MultipleOf(" + multipleOf + ")"));
            }
        } else if (prop.isLong) {
            addLongBounds(result, prop.minimum, prop.exclusiveMinimum, prop.maximum, prop.exclusiveMaximum);
            Long multipleOf = toLongMultipleOfValue(prop.multipleOf);
            if (multipleOf != null) {
                result.add(Map.of("annotation", "@Validation.Long.MultipleOf(" + multipleOf + "L)"));
            }
        } else if (prop.isNumber || prop.isFloat || prop.isDouble) {
            // minimum / maximum → @Validation.Number.Min / Max (string-valued)
            if (prop.minimum != null) {
                result.add(Map.of("annotation", "@Validation.Number.Min(\"" + prop.minimum + "\")"));
            }
            if (prop.maximum != null) {
                result.add(Map.of("annotation", "@Validation.Number.Max(\"" + prop.maximum + "\")"));
            }
            String multipleOf = toNumberMultipleOfValue(prop.multipleOf);
            if (multipleOf != null) {
                result.add(Map.of("annotation", "@Validation.Number.MultipleOf(\"" + multipleOf + "\")"));
            }
        }

        // minItems / maxItems → @Validation.Collection.Size (independent of element type)
        if (prop.isArray && (prop.minItems != null || prop.maxItems != null)) {
            List<String> attrs = new ArrayList<>();
            if (prop.minItems != null) attrs.add("min = " + prop.minItems);
            if (prop.maxItems != null) attrs.add("value = " + prop.maxItems);
            result.add(Map.of("annotation",
                    "@Validation.Collection.Size(" + String.join(", ", attrs) + ")"));
        }

        return result;
    }

    @Override
    public String toDefaultValue(CodegenProperty property, Schema schema) {
        Schema resolvedSchema = ModelUtils.getReferencedSchema(openAPI, schema);
        String stringDefault = ModelDefaultSupport.scalarStringDefault(property, resolvedSchema);
        return stringDefault != null ? stringDefault : super.toDefaultValue(property, schema);
    }

    /**
     * Maps OpenAPI schema constraints on a parameter to Helidon {@code @Validation.*} annotations.
     * Mirrors {@link #buildValidationAnnotations(CodegenProperty)} but operates on {@link CodegenParameter}.
     */
    private List<Map<String, Object>> buildParamValidationAnnotations(CodegenParameter param) {
        List<Map<String, Object>> result = new ArrayList<>();

        if (param.isString && !param.vendorExtensions.containsKey("x-enum-wire-constraints-validated")) {
            if (param.minLength != null || param.maxLength != null) {
                List<String> attrs = new ArrayList<>();
                if (param.minLength != null) attrs.add("min = " + param.minLength);
                if (param.maxLength != null) attrs.add("value = " + param.maxLength);
                result.add(Map.of("annotation",
                        "@Validation.String.Length(" + String.join(", ", attrs) + ")"));
            }
            if (param.pattern != null && !param.pattern.isEmpty()) {
                String literal = JavaStringLiterals.toJavaStringLiteral(param.pattern);
                result.add(Map.of("annotation", "@Validation.String.Pattern(" + literal + ")"));
            }
        } else if (param.isInteger) {
            addIntegerBounds(result, param.minimum, param.exclusiveMinimum, param.maximum, param.exclusiveMaximum);
            Integer multipleOf = toIntMultipleOfValue(param.multipleOf);
            if (multipleOf != null) {
                result.add(Map.of("annotation", "@Validation.Integer.MultipleOf(" + multipleOf + ")"));
            }
        } else if (param.isLong) {
            addLongBounds(result, param.minimum, param.exclusiveMinimum, param.maximum, param.exclusiveMaximum);
            Long multipleOf = toLongMultipleOfValue(param.multipleOf);
            if (multipleOf != null) {
                result.add(Map.of("annotation", "@Validation.Long.MultipleOf(" + multipleOf + "L)"));
            }
        } else if (param.isNumber || param.isFloat || param.isDouble) {
            if (param.minimum != null) {
                result.add(Map.of("annotation", "@Validation.Number.Min(\"" + param.minimum + "\")"));
            }
            if (param.maximum != null) {
                result.add(Map.of("annotation", "@Validation.Number.Max(\"" + param.maximum + "\")"));
            }
            String multipleOf = toNumberMultipleOfValue(param.multipleOf);
            if (multipleOf != null) {
                result.add(Map.of("annotation", "@Validation.Number.MultipleOf(\"" + multipleOf + "\")"));
            }
        }

        if (param.isArray && (param.minItems != null || param.maxItems != null)) {
            List<String> attrs = new ArrayList<>();
            if (param.minItems != null) attrs.add("min = " + param.minItems);
            if (param.maxItems != null) attrs.add("value = " + param.maxItems);
            result.add(Map.of("annotation",
                    "@Validation.Collection.Size(" + String.join(", ", attrs) + ")"));
        }

        return result;
    }

    private void addIntegerBounds(List<Map<String, Object>> result,
                                  String minimum,
                                  boolean exclusiveMinimum,
                                  String maximum,
                                  boolean exclusiveMaximum) {
        Integer minBound = toIntMinimumBound(minimum, exclusiveMinimum);
        if (minBound != null) {
            result.add(Map.of("annotation", "@Validation.Integer.Min(" + minBound + ")"));
        }

        Integer maxBound = toIntMaximumBound(maximum, exclusiveMaximum);
        if (maxBound != null) {
            result.add(Map.of("annotation", "@Validation.Integer.Max(" + maxBound + ")"));
        }
    }

    private void addLongBounds(List<Map<String, Object>> result,
                               String minimum,
                               boolean exclusiveMinimum,
                               String maximum,
                               boolean exclusiveMaximum) {
        Long minBound = toLongMinimumBound(minimum, exclusiveMinimum);
        if (minBound != null) {
            result.add(Map.of("annotation", "@Validation.Long.Min(" + minBound + "L)"));
        }

        Long maxBound = toLongMaximumBound(maximum, exclusiveMaximum);
        if (maxBound != null) {
            result.add(Map.of("annotation", "@Validation.Long.Max(" + maxBound + "L)"));
        }
    }

    private Integer toIntMinimumBound(String value, boolean exclusive) {
        Long bound = parseIntegralMinimumBound(value, exclusive);
        if (bound == null || bound < Integer.MIN_VALUE || bound > Integer.MAX_VALUE) {
            return null;
        }
        return bound.intValue();
    }

    private Integer toIntMaximumBound(String value, boolean exclusive) {
        Long bound = parseIntegralMaximumBound(value, exclusive);
        if (bound == null || bound < Integer.MIN_VALUE || bound > Integer.MAX_VALUE) {
            return null;
        }
        return bound.intValue();
    }

    private Long toLongMinimumBound(String value, boolean exclusive) {
        return parseIntegralMinimumBound(value, exclusive);
    }

    private Long toLongMaximumBound(String value, boolean exclusive) {
        return parseIntegralMaximumBound(value, exclusive);
    }

    private Integer toIntMultipleOfValue(Number value) {
        Long multipleOf = parseIntegralMultipleOf(value);
        if (multipleOf == null || multipleOf < Integer.MIN_VALUE || multipleOf > Integer.MAX_VALUE) {
            return null;
        }
        return multipleOf.intValue();
    }

    private Long toLongMultipleOfValue(Number value) {
        return parseIntegralMultipleOf(value);
    }

    private String toNumberMultipleOfValue(Number value) {
        if (value == null) {
            return null;
        }
        try {
            return new BigDecimal(value.toString()).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private Long parseIntegralMinimumBound(String value, boolean exclusive) {
        if (value == null) {
            return null;
        }
        try {
            BigDecimal numeric = new BigDecimal(value);
            BigDecimal rounded = exclusive
                    ? numeric.setScale(0, RoundingMode.FLOOR).add(BigDecimal.ONE)
                    : numeric.setScale(0, RoundingMode.CEILING);
            return rounded.longValueExact();
        } catch (ArithmeticException | NumberFormatException ignored) {
            return null;
        }
    }

    private Long parseIntegralMaximumBound(String value, boolean exclusive) {
        if (value == null) {
            return null;
        }
        try {
            BigDecimal numeric = new BigDecimal(value);
            BigDecimal rounded = exclusive
                    ? numeric.setScale(0, RoundingMode.CEILING).subtract(BigDecimal.ONE)
                    : numeric.setScale(0, RoundingMode.FLOOR);
            return rounded.longValueExact();
        } catch (ArithmeticException | NumberFormatException ignored) {
            return null;
        }
    }

    private Long parseIntegralMultipleOf(Number value) {
        if (value == null) {
            return null;
        }
        try {
            return new BigDecimal(value.toString()).longValueExact();
        } catch (ArithmeticException | NumberFormatException ignored) {
            return null;
        }
    }

    private enum DiscriminatorRepresentation {
        METADATA("metadata"),
        READ_ONLY_PROPERTY("readOnlyProperty");

        private final String optionValue;

        DiscriminatorRepresentation(String optionValue) {
            this.optionValue = optionValue;
        }
    }
}
