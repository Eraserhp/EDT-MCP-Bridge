package org.workmate.mcp.runtime;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class CanonicalRequest {
    private static final JsonMapper JSON = new JsonMapper();
    static String fingerprint(String server, String tool, JsonNode arguments) {
        var root = JSON.createObjectNode().put("server_id", server).put("tool_name", tool);
        root.set("arguments", arguments);
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical(root).getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
    static String fingerprint(BridgeContext context, String server, String tool, JsonNode arguments) {
        String legacy = fingerprint(server, tool, arguments);
        try {
            String roots = JSON.writeValueAsString(context.view()) + ":" + legacy;
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(roots.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
    private static String canonical(JsonNode value) {
        if (value.isObject()) {
            return "{" + value.propertyNames().stream().sorted().map(key -> JSON.writeValueAsString(key) + ":" + canonical(value.get(key)))
                .collect(java.util.stream.Collectors.joining(",")) + "}";
        }
        if (value.isArray()) {
            var values = new java.util.ArrayList<String>();
            value.forEach(child -> values.add(canonical(child)));
            return "[" + String.join(",", values) + "]";
        }
        if (value.isNumber()) return new BigDecimal(value.asString()).stripTrailingZeros().toString();
        return value.toString();
    }
}
