package org.workmate.mcp.runtime;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class ArgumentsValidatorTest {
    private final JsonMapper json = new JsonMapper();
    @Test void nestedValuesLocalReferencesDefaultsAndTypes() {
        var schema = json.readTree("""
            {"$schema":"https://json-schema.org/draft/2020-12/schema","type":"object",
             "$defs":{"item":{"type":"object","required":["n"],"properties":{"n":{"type":"integer"}}}},
             "required":["items"],"properties":{"items":{"type":"array","items":{"$ref":"#/$defs/item"}},
             "defaulted":{"type":"integer","default":9}},"additionalProperties":false}
            """);
        var valid = json.readTree("{\"items\":[{\"n\":3}]}");
        var before = valid.deepCopy();
        ArgumentsValidator.validate(schema, valid);
        assertEquals(before, valid);
        for (String invalid : new String[]{"{}", "{\"items\":[{\"n\":\"3\"}]}", "{\"items\":[{}]}", "[]"}) {
            var error = assertThrows(ArgumentsValidator.Invalid.class, () -> ArgumentsValidator.validate(schema, json.readTree(invalid)));
            assertEquals("invalid_arguments", error.code);
            assertFalse(error.locations.isEmpty());
        }
    }
    @Test void rejectsRemoteReferencesMalformedSchemasAndUnknownDialect() {
        for (String schema : new String[]{
            "{\"$ref\":\"http://127.0.0.1:9/schema\"}", "{\"$ref\":\"file:///C:/secret.json\"}",
            "{\"$schema\":\"https://example.invalid/schema\"}", "{\"type\":7}",
            "{\"properties\":{\"n\":{\"$dynamicRef\":\"http://127.0.0.1:9/schema\"}}}"}) {
            var error = assertThrows(ArgumentsValidator.Invalid.class, () -> ArgumentsValidator.validate(json.readTree(schema), json.readTree("{}")));
            assertEquals("unsupported_schema", error.code);
        }
        // Annotation data is not an executable schema.
        ArgumentsValidator.validate(json.readTree("{\"type\":\"object\",\"examples\":[{\"$ref\":\"https://example.invalid/data\"}]}"), json.readTree("{}"));
    }
    @Test void externalSchemaLoaderIsNeverContacted() throws Exception {
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/schema", exchange -> { requests.incrementAndGet(); exchange.sendResponseHeaders(200, -1); exchange.close(); });
        server.start();
        try {
            var schema = json.valueToTree(java.util.Map.of("$ref", "http://127.0.0.1:" + server.getAddress().getPort() + "/schema"));
            assertEquals("unsupported_schema", assertThrows(ArgumentsValidator.Invalid.class,
                () -> ArgumentsValidator.validate(schema, json.readTree("{}"))).code);
            assertEquals(0, requests.get());
        } finally { server.stop(0); }
    }
}
