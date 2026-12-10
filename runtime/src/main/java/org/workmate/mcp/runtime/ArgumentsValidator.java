package org.workmate.mcp.runtime;

import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import tools.jackson.databind.JsonNode;

/** JSON Schema 2020-12, local references, immutable input and no default injection. */
public final class ArgumentsValidator {
    public static final class Invalid extends RuntimeException {
        public final String code;
        public final java.util.List<java.util.Map<String, String>> locations;
        Invalid(String code, java.util.List<java.util.Map<String, String>> locations) {
            super(code); this.code = code; this.locations = locations;
        }
    }
    private static final String DIALECT = "https://json-schema.org/draft/2020-12/schema";
    private static final SchemaRegistry TRUSTED = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
    private static final com.networknt.schema.Schema META = TRUSTED.getSchema(com.networknt.schema.SchemaLocation.of(DIALECT));
    private static final SchemaRegistry REGISTRY = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12,
        builder -> builder.resourceLoaders(loaders -> loaders.values(java.util.List::clear))
            .schemaRegistryConfig(com.networknt.schema.SchemaRegistryConfig.builder().typeLoose(false).build()));
    private ArgumentsValidator() { }

    public static void validate(JsonNode schema, JsonNode arguments) {
        if (arguments == null || !arguments.isObject()) throw new Invalid("invalid_arguments", java.util.List.of(java.util.Map.of("path", "", "keyword", "type")));
        try {
            if (schema == null || !(schema.isObject() || schema.isBoolean())) throw new Invalid("unsupported_schema", java.util.List.of());
            inspect(schema, 0);
            if (!META.validate(schema).isEmpty()) throw new Invalid("unsupported_schema", java.util.List.of());
            var compiled = REGISTRY.getSchema(com.networknt.schema.SchemaLocation.of("urn:workmate:tool-schema"), schema);
            var errors = compiled.validate(arguments);
            if (!errors.isEmpty()) throw new Invalid("invalid_arguments", errors.stream().limit(100)
                .map(error -> java.util.Map.of("path", error.getInstanceLocation().toString(), "keyword", error.getKeyword())).toList());
        } catch (Invalid ex) { throw ex; }
        catch (RuntimeException ex) { throw new Invalid("unsupported_schema", java.util.List.of()); }
    }
    private static void inspect(JsonNode schema, int depth) {
        if (depth > 256) throw new Invalid("unsupported_schema", java.util.List.of());
        if (schema.isObject()) {
            for (String name : schema.propertyNames()) {
                JsonNode value = schema.get(name);
                if ((name.equals("$ref") || name.equals("$dynamicRef")) && (!value.isString() || !value.stringValue().startsWith("#"))) {
                    throw new Invalid("unsupported_schema", java.util.List.of());
                }
                if (name.equals("$schema") && (!value.isString() || !value.stringValue().equals(DIALECT))) throw new Invalid("unsupported_schema", java.util.List.of());
                if (name.equals("$vocabulary") && value.isObject()) {
                    for (String vocabulary : value.propertyNames()) if (value.get(vocabulary).booleanValue(false)
                            && !java.util.Set.of("core", "applicator", "unevaluated", "validation", "meta-data", "format-annotation", "content")
                                .stream().anyMatch(s -> vocabulary.equals("https://json-schema.org/draft/2020-12/vocab/" + s))) {
                        throw new Invalid("unsupported_schema", java.util.List.of());
                    }
                }
                if (java.util.Set.of("allOf", "anyOf", "oneOf", "prefixItems").contains(name) && value.isArray()) {
                    for (JsonNode child : value) inspect(child, depth + 1);
                } else if (java.util.Set.of("properties", "patternProperties", "$defs", "definitions", "dependentSchemas").contains(name) && value.isObject()) {
                    for (String child : value.propertyNames()) inspect(value.get(child), depth + 1);
                } else if (java.util.Set.of("additionalProperties", "unevaluatedProperties", "items", "contains", "not", "if", "then", "else", "propertyNames", "unevaluatedItems", "contentSchema").contains(name)) {
                    inspect(value, depth + 1);
                }
            }
        } else if (schema.isArray()) for (JsonNode child : schema) inspect(child, depth + 1);
    }
}
