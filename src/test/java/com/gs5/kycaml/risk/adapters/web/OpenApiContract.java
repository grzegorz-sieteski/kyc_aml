package com.gs5.kycaml.risk.adapters.web;

import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.dialect.Dialects;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.net.http.HttpHeaders;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code openapi/customer-risk-scoring.yaml}, loaded for the contract test (design addendum 2026-11-28, C):
 * navigated as a tree, and executed as OpenAPI 3.1 / JSON Schema 2020-12 by networknt's validator, with
 * {@code format} asserted. Everything is read from the file: nothing about the answers is written here, so
 * the contract is what decides. The module directory is the working directory of both Surefire and
 * Failsafe.
 */
final class OpenApiContract {

    /** The registry reads YAML by the suffix of the IRI. */
    private static final String IRI = "https://contracts.test/customer-risk-scoring.yaml";
    private static final Path FILE = Path.of("openapi", "customer-risk-scoring.yaml");
    private static final List<String> METHODS = List.of("get", "post", "put", "patch", "delete");

    /** Numbers are read as decimals, so that {@code 51.00} and {@code 51.0} stay different. */
    private static final JsonMapper DECIMALS = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    /** One operation of the contract: where it is, and how it is called. */
    record Operation(String id, String method, String template, JsonNode node) {

        String urlPath(String rawCustomerNumber) {
            return template.replace("{customerNumber}", rawCustomerNumber);
        }
    }

    private final JsonNode document;
    private final SchemaRegistry registry;
    private final Map<String, Schema> schemas = new ConcurrentHashMap<>();

    private OpenApiContract(JsonNode document, SchemaRegistry registry) {
        this.document = document;
        this.registry = registry;
    }

    static OpenApiContract load() {
        try {
            var text = Files.readString(FILE);
            var document = YAMLMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build()
                    .readTree(text);
            var registry = SchemaRegistry.withDefaultDialect(Dialects.getOpenApi31(), builder -> builder
                    .schemas(Map.of(IRI, text))
                    .schemaRegistryConfig(SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build()));
            return new OpenApiContract(document, registry);
        } catch (IOException unreadable) {
            throw new IllegalStateException("cannot read " + FILE.toAbsolutePath(), unreadable);
        }
    }

    // ------------------------------------------------------------------ navigating

    JsonNode document() {
        return document;
    }

    List<Operation> operations() {
        var found = new ArrayList<Operation>();
        for (var path : document.path("paths").properties()) {
            for (var method : METHODS) {
                var node = path.getValue().path(method);
                if (node.isObject()) {
                    found.add(new Operation(node.path("operationId").asString(""), method.toUpperCase(Locale.ROOT),
                            path.getKey(), node));
                }
            }
        }
        return found;
    }

    Operation operation(String operationId) {
        return operations().stream().filter(operation -> operation.id().equals(operationId)).findFirst()
                .orElseThrow(() -> new AssertionError("the contract has no operation " + operationId));
    }

    /** The response the operation lists for a status, resolved if it is a reference. */
    JsonNode response(Operation operation, String status) {
        return resolve(operation.node().path("responses").path(status));
    }

    Set<String> statuses(Operation operation) {
        var statuses = new TreeSet<String>();
        operation.node().path("responses").propertyNames().forEach(statuses::add);
        return statuses;
    }

    private JsonNode resolve(JsonNode node) {
        var reference = node.path("$ref");
        return reference.isString() ? resolve(document.at(reference.stringValue().substring(1))) : node;
    }

    /** The reference a schema node is, as a fragment ({@code #/components/schemas/X}), or null. */
    private static String referenceOf(JsonNode schema) {
        var reference = schema.path("$ref");
        return reference.isString() ? reference.stringValue() : null;
    }

    /** The fragment of the schema a response declares for a media type; an inline schema fails by name. */
    String responseSchemaPointer(Operation operation, String status, String mediaType) {
        var schema = response(operation, status).path("content").path(mediaType).path("schema");
        var reference = referenceOf(schema);
        if (reference == null || !reference.startsWith("#/components/schemas/")) {
            throw new AssertionError(operation.id() + " " + status + " " + mediaType
                    + ": the response schema must be a $ref to #/components/schemas/<Name>, found " + schema);
        }
        return reference;
    }

    /** The fragment of the schema of the operation's JSON request body, or null when it takes none. */
    String requestSchemaPointer(Operation operation) {
        var schema = operation.node().path("requestBody").path("content").path("application/json").path("schema");
        return referenceOf(schema);
    }

    // ------------------------------------------------------------------ validating

    /** The library's messages for an instance against a schema fragment; empty when it is valid. */
    List<String> validate(String pointer, JsonNode instance) {
        var schema = schemas.computeIfAbsent(pointer, key -> registry.getSchema(SchemaLocation.of(IRI + key)));
        return schema.validate(instance).stream()
                .map(error -> error.getInstanceLocation() + ": " + error.getMessage()).toList();
    }

    /**
     * Everything the contract says an exchange must satisfy that this one does not (design addendum C, the
     * five checks). Empty when the answer is described.
     */
    List<String> check(Operation operation, int status, HttpHeaders headers, String body) {
        var where = operation.id() + " " + status;
        var key = String.valueOf(status);
        var response = response(operation, key);
        if (response.isMissingNode()) {
            return List.of(where + ": the status is not one the operation lists (" + statuses(operation) + ")");
        }
        var problems = new ArrayList<String>();

        // 3. the headers the response declares required
        for (var declared : response.path("headers").properties()) {
            var reference = referenceOf(declared.getValue());
            if (reference == null || !reference.startsWith("#/components/headers/")) {
                throw new AssertionError(where + ": the header " + declared.getKey()
                        + " must be a $ref to #/components/headers/<Name>, found " + declared.getValue());
            }
            var header = resolve(declared.getValue());
            if (!header.path("required").asBoolean(false)) {
                continue;
            }
            var values = headers.allValues(declared.getKey());
            if (values.isEmpty()) {
                problems.add(where + ": the required header " + declared.getKey() + " is missing");
                continue;
            }
            for (var value : values) {
                var errors = validate(reference + "/schema", DECIMALS.valueToTree(value));
                if (!errors.isEmpty()) {
                    problems.add(where + ": header " + declared.getKey() + " = '" + value + "' " + errors);
                }
            }
        }

        // 2. the media type
        var mediaType = headers.firstValue("Content-Type").map(value -> value.split(";")[0].trim().toLowerCase(Locale.ROOT))
                .orElse("");
        var content = response.path("content");
        if (!content.has(mediaType)) {
            problems.add(where + ": the media type '" + mediaType + "' is not one the response lists ("
                    + keys(content) + ")");
            return problems;
        }

        // 4. the body against the response schema
        JsonNode parsed;
        try {
            parsed = DECIMALS.readTree(body);
        } catch (RuntimeException unreadable) {
            problems.add(where + ": the body is not JSON: " + unreadable.getMessage());
            return problems;
        }
        var errors = validate(responseSchemaPointer(operation, key, mediaType), parsed);
        errors.forEach(error -> problems.add(where + ": body " + error));

        // 5. integers are integer tokens, every other number a decimal with exactly two places
        numbers(parsed, "$", problems, where);
        return problems;
    }

    private void numbers(JsonNode node, String path, List<String> problems, String where) {
        if (node.isObject()) {
            node.properties().forEach(member -> numbers(member.getValue(), path + "." + member.getKey(), problems, where));
        } else if (node.isArray()) {
            for (var i = 0; i < node.size(); i++) {
                numbers(node.get(i), path + "[" + i + "]", problems, where);
            }
        } else if (node.isNumber()) {
            var member = path.substring(path.lastIndexOf('.') + 1);
            if (integerMembers().contains(member)) {
                if (!node.isIntegralNumber()) {
                    problems.add(where + ": " + path + " = " + node + " is typed integer in the contract but is not an integer token");
                }
            } else if (!node.isBigDecimal() || node.decimalValue().scale() != 2) {
                problems.add(where + ": " + path + " = " + node + " is not a decimal with exactly two fraction digits");
            }
        }
    }

    /** The names of the members the contract types {@code integer}: read from the schemas, not listed here. */
    Set<String> integerMembers() {
        var names = new TreeSet<String>();
        for (var schema : document.path("components").path("schemas").properties()) {
            for (var property : schema.getValue().path("properties").properties()) {
                if (resolve(property.getValue()).path("type").asString("").equals("integer")) {
                    names.add(property.getKey());
                }
            }
        }
        return names;
    }

    // ------------------------------------------------------------------ what the contract lists

    /** The {@code type} values the problem schema of a response allows, through every $ref, allOf and oneOf. */
    Set<String> problemTypes(Operation operation, String status) {
        var types = new LinkedHashSet<String>();
        var content = response(operation, status).path("content").path("application/problem+json");
        collectTypes(content.path("schema"), types);
        return types;
    }

    private void collectTypes(JsonNode schema, Set<String> types) {
        var node = resolve(schema);
        var type = node.path("properties").path("type");
        if (type.has("const")) {
            types.add(type.path("const").asString());
        }
        type.path("enum").forEach(value -> types.add(value.asString()));
        for (var combiner : List.of("allOf", "oneOf", "anyOf")) {
            node.path(combiner).forEach(branch -> collectTypes(branch, types));
        }
    }

    /**
     * Every answer the contract lists, as {@code operationId status} for a success and
     * {@code operationId status type} for a problem.
     */
    Set<String> answers() {
        var listed = new TreeSet<String>();
        for (var operation : operations()) {
            for (var status : statuses(operation)) {
                var types = problemTypes(operation, status);
                if (types.isEmpty()) {
                    listed.add(operation.id() + " " + status);
                }
                types.forEach(type -> listed.add(operation.id() + " " + status + " " + type));
            }
        }
        return listed;
    }

    /** Every example the contract gives for a response: its place and its value. */
    Map<String, JsonNode> responseExamples(Operation operation) {
        var examples = new LinkedHashMap<String, JsonNode>();
        for (var response : operation.node().path("responses").properties()) {
            for (var media : resolve(response.getValue()).path("content").properties()) {
                var place = operation.id() + " " + response.getKey() + " " + media.getKey();
                if (media.getValue().has("example")) {
                    examples.put(place + " example", media.getValue().path("example"));
                }
                for (var example : media.getValue().path("examples").properties()) {
                    examples.put(place + " examples." + example.getKey(), example.getValue().path("value"));
                }
            }
        }
        return examples;
    }

    /** Every example the contract gives for the JSON request body of an operation. */
    Map<String, JsonNode> requestExamples(Operation operation) {
        var examples = new LinkedHashMap<String, JsonNode>();
        var media = operation.node().path("requestBody").path("content").path("application/json");
        for (var example : media.path("examples").properties()) {
            examples.put(operation.id() + " request examples." + example.getKey(), example.getValue().path("value"));
        }
        return examples;
    }

    private static List<String> keys(JsonNode object) {
        var keys = new ArrayList<String>();
        object.propertyNames().forEach(keys::add);
        return keys;
    }
}
