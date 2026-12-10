package org.workmate.mcp.runtime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public record BridgeSettings(int discoverySeconds, int toolSeconds, int inlineBytes, int resultBytes,
                             long retentionSeconds, Map<String, List<String>> allowedTools,
                             Map<String, Map<String,List<String>>> toolPresets, ServerLists serverLists) {
    public BridgeSettings(int discovery, int tool, int inline, int result, long retention,
                          Map<String,List<String>> allowed, Map<String,Map<String,List<String>>> presets) {
        this(discovery,tool,inline,result,retention,allowed,presets,null);
    }

    public BridgeSettings(int discovery, int tool, int inline, int result, long retention,
                          Map<String,List<String>> allowed) {
        this(discovery,tool,inline,result,retention,allowed,Map.of());
    }
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    public static BridgeSettings read(Path file) throws java.io.IOException {
        return parse(Files.readAllBytes(file));
    }
    public static BridgeSettings parse(byte[] bytes) {
        JsonNode value;
        try { value = JSON.readTree(bytes); }
        catch (RuntimeException ex) { throw new ServerConfig.InvalidConfig("$", "invalid bridge settings JSON"); }
        if (value == null || !value.isObject()) throw new ServerConfig.InvalidConfig("$", "expected settings object");
        var fields = Set.of("discovery_timeout_seconds", "tool_timeout_seconds", "inline_limit_bytes", "result_limit_bytes", "retention_seconds", "allowed_tools", "tool_presets", "server_lists");
        for (String field : value.propertyNames()) if (!fields.contains(field)) throw new ServerConfig.InvalidConfig(field, "unsupported setting");
        int discovery = (int) number(value, "discovery_timeout_seconds", 5, 1, 10);
        int tool = (int) number(value, "tool_timeout_seconds", 300, 1, 86400);
        int inline = (int) number(value, "inline_limit_bytes", 32768, 1024, 1048576);
        int maximum = (int) number(value, "result_limit_bytes", 10485760, 1024, 268435456);
        long retention = number(value, "retention_seconds", 604800, 1, 31536000);
        if (inline > maximum) throw new ServerConfig.InvalidConfig("inline_limit_bytes", "inline limit exceeds result limit");
        var presets=new LinkedHashMap<String,Map<String,List<String>>>();
        if (value.has("tool_presets")) {
            JsonNode named=value.get("tool_presets");
            if (!named.isObject()) throw new ServerConfig.InvalidConfig("tool_presets","expected object");
            for (String name:named.propertyNames()) {
                if (name.isBlank()) throw new ServerConfig.InvalidConfig("tool_presets","empty preset name");
                presets.put(name,rules(named.get(name)));
            }
        }
        ServerLists lists = null;
        if (value.has("server_lists")) {
            try {
                lists = ServerLists.read(value.get("server_lists"), JSON);
            } catch (RuntimeException ex) {
                throw new ServerConfig.InvalidConfig("server_lists", "invalid server lists");
            }
        }
        return new BridgeSettings(discovery,tool,inline,maximum,retention,
            rules(value.get("allowed_tools")),java.util.Collections.unmodifiableMap(presets),lists);
    }

    private static Map<String,List<String>> rules(JsonNode map) {
        Map<String,List<String>> allowed=new LinkedHashMap<>();
        if (map!=null) {
            if (!map.isObject()) throw new ServerConfig.InvalidConfig("allowed_tools", "expected object");
            for (String server : map.propertyNames()) {
                JsonNode names = map.get(server);
                if (!names.isArray()) throw new ServerConfig.InvalidConfig("allowed_tools." + server, "expected array");
                var list = new java.util.ArrayList<String>();
                for (JsonNode name : names) {
                    if (!name.isString() || name.stringValue().isBlank() || list.contains(name.stringValue())) {
                        throw new ServerConfig.InvalidConfig("allowed_tools." + server, "expected unique tool names");
                    }
                    list.add(name.stringValue());
                }
                allowed.put(server, List.copyOf(list));
            }
        }
        return java.util.Collections.unmodifiableMap(allowed);
    }
    public boolean permits(String server, String tool) {
        return !allowedTools.containsKey(server) || allowedTools.get(server).contains(tool);
    }
    private static long number(JsonNode object, String field, long fallback, long minimum, long maximum) {
        if (!object.has(field)) return fallback;
        JsonNode value = object.get(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < minimum || value.longValue() > maximum) {
            throw new ServerConfig.InvalidConfig(field, "number outside supported range");
        }
        return value.longValue();
    }
}
