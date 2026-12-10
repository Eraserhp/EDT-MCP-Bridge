package org.workmate.mcp.runtime;

import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class FixtureProtocol {
    static final JsonMapper JSON = JsonMapper.shared().rebuild()
        .enable(tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    static Map<String, Object> reply(JsonNode request, String version, List<String> argv) {
        Object result = switch (request.path("method").stringValue()) {
            case "initialize" -> Map.of("protocolVersion", version, "capabilities", Map.of("tools", Map.of()),
                "serverInfo", Map.of("name", "fixture", "version", "1.0"));
            case "tools/list" -> Map.of("tools", List.of(Map.of("name", "echo", "description", "Echo arguments",
                "inputSchema", Map.of("type", "object", "properties", Map.of(), "additionalProperties", true))));
            case "tools/call" -> Map.of("content", List.of(Map.of("type", "text", "text", "echo")),
                "structuredContent", request.path("params").path("arguments"), "isError", false,
                "vendor_extension", Map.of("pid", ProcessHandle.current().pid(), "argv", argv,
                    "cwd", java.nio.file.Path.of("").toAbsolutePath().toString()));
            case "ping" -> Map.of();
            default -> Map.of();
        };
        return Map.of("jsonrpc", "2.0", "id", request.get("id"), "result", result);
    }
}
