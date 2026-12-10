package org.workmate.mcp.runtime;

import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Editable definitions before environment and path substitution. */
public final class ServerDocument {
    private static final JsonMapper JSON = new JsonMapper();
    private final String dialect;
    private final Map<String, JsonNode> rows;

    private ServerDocument(String dialect, Map<String, JsonNode> rows) {
        this.dialect = dialect;
        this.rows = new LinkedHashMap<>(rows);
    }

    public static ServerDocument empty() {
        return new ServerDocument("mcpServers", Map.of());
    }

    public static ServerDocument read(byte[] bytes) {
        JsonNode root = ServerConfig.document(bytes);
        var rows = ServerConfig.definitions(root);
        return new ServerDocument(root.has("servers") ? "servers" : "mcpServers", rows);
    }

    public Map<String, JsonNode> rows() { return rows; }

    public static void saveChanges(Map<SettingsFile,ServerDocument> changes) throws java.io.IOException {
        // Stage every addition/replacement before removing rows from any source.
        // Each successful publication advances that file's snapshot for a safe retry.
        for (var entry : changes.entrySet()) {
            entry.getKey().verify();
            entry.getValue().serialize();
        }
        for (var entry : changes.entrySet()) {
            var file = entry.getKey();
            var staged = file.servers();
            var before = new LinkedHashMap<>(staged.rows);
            staged.rows.putAll(entry.getValue().rows);
            if (!staged.rows.equals(before) || file.bytes()==null) file.saveServers(staged);
        }
        for (var entry : changes.entrySet()) {
            if (!entry.getKey().servers().rows.equals(entry.getValue().rows))
                entry.getKey().saveServers(entry.getValue());
        }
    }

    public byte[] serialize() {
        var root = JSON.valueToTree(Map.of(dialect, rows));
        ServerConfig.definitions(root);
        return JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(root);
    }
}
