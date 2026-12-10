package org.workmate.mcp.runtime;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Strict, read-only mcp.json decoding. Values undergo exactly one JSON decode. */
public final class ServerConfig {
    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([^}]+)}");
    private static final Set<String> HTTP = Set.of("enabled", "type", "description", "url", "headers");
    private static final Set<String> STDIO = Set.of("enabled", "type", "description", "command", "args", "cwd", "env");

    public record Server(String id, String type, String command, List<String> args,
                         Path cwd, Map<String, String> env, URI url,
                         Map<String, String> headers, Set<String> secrets) {
        public Server(String id, String type, String command, List<String> args, Path cwd,
                      Map<String, String> env, URI url, Map<String, String> headers) {
            this(id, type, command, args, cwd, env, url, headers, Set.of());
        }
        public Server {
            var values = new java.util.HashSet<>(secrets);
            values.addAll(env.values()); values.addAll(headers.values()); values.remove("");
            secrets = Set.copyOf(values);
        }
        // Do not let record-generated toString disclose headers or environment.
        @Override public String toString() { return "Server[" + id + ", " + type + "]"; }
    }

    public static final class InvalidConfig extends IllegalArgumentException {
        public final String field;
        public final String reasonCode;
        public InvalidConfig(String field, String reason) {
            super("Invalid MCP configuration at " + field + ": " + reason);
            this.field = field;
            this.reasonCode = reason.contains("JSON") ? "invalid_json" : "invalid_configuration";
        }
    }

    private ServerConfig() { }

    public static Map<String, Server> read(Path file, Path workspace, Map<String, String> environment)
            throws java.io.IOException {
        return parse(java.nio.file.Files.readAllBytes(file), file, workspace, environment);
    }

    public static Map<String, Server> parse(byte[] bytes, Path file, Path workspace,
                                           Map<String, String> environment) {
        return parse(bytes, file, workspace, null, environment);
    }

    public static Map<String, Server> parse(byte[] bytes, Path file, Path workspace, Path project,
                                           Map<String, String> environment) {
        Map<String, Server> result = new LinkedHashMap<>();
        for (var entry : definitions(bytes).entrySet()) {
            String id = entry.getKey();
            String field = "servers." + id;
            JsonNode value = entry.getValue();
            if (!enabled(value)) continue;
            var referencedSecrets = new java.util.HashSet<String>();
            for (String key : value.propertyNames()) {
                if (!key.equals("description")) collectReferences(value.get(key), environment, referencedSecrets);
            }
            String type;
            if (value.has("type")) type = text(value.get("type"), field + ".type");
            else if (value.has("command") != value.has("url")) type = value.has("command") ? "stdio" : "http";
            else throw new InvalidConfig(field, "ambiguous transport");
            if (type.equals("http")) {
                only(value, HTTP, field);
                String address = resolve(text(value.get("url"), field + ".url"), field + ".url", workspace, project, environment);
                URI uri;
                try { uri = URI.create(address); }
                catch (IllegalArgumentException ex) { throw new InvalidConfig(field + ".url", "invalid URI"); }
                if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                        || uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null) {
                    throw new InvalidConfig(field + ".url", "expected HTTP(S) URL without userinfo or fragment");
                }
                Map<String, String> headers = strings(value.get("headers"), field + ".headers", workspace, project, environment);
                for (var header : headers.entrySet()) {
                    if (!header.getKey().matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
                            || header.getValue().contains("\r") || header.getValue().contains("\n")) {
                        throw new InvalidConfig(field + ".headers", "invalid header");
                    }
                }
                result.put(id, new Server(id, type, null, List.of(), null, Map.of(), uri, headers, referencedSecrets));
            } else if (type.equals("stdio")) {
                only(value, STDIO, field);
                String command = resolve(text(value.get("command"), field + ".command"), field + ".command", workspace, project, environment);
                if (command.isBlank()) throw new InvalidConfig(field + ".command", "empty command");
                List<String> args = new ArrayList<>();
                if (value.has("args")) {
                    JsonNode a = value.get("args");
                    if (!a.isArray()) throw new InvalidConfig(field + ".args", "expected array");
                    for (int i = 0; i < a.size(); i++) args.add(resolve(text(a.get(i), field + ".args[" + i + "]"), field + ".args", workspace, project, environment));
                }
                Path parent = file.toAbsolutePath().getParent();
                Path cwd = parent;
                if (value.has("cwd")) {
                    String literal = resolve(text(value.get("cwd"), field + ".cwd"), field + ".cwd", workspace, project, environment);
                    try { cwd = Path.of(literal); }
                    catch (java.nio.file.InvalidPathException ex) { throw new InvalidConfig(field + ".cwd", "invalid path"); }
                    if (!cwd.isAbsolute()) cwd = parent.resolve(cwd);
                }
                result.put(id, new Server(id, type, command, List.copyOf(args), cwd,
                    strings(value.get("env"), field + ".env", workspace, project, environment), null, Map.of(), referencedSecrets));
            } else throw new InvalidConfig(field + ".type", "unsupported transport");
        }
        return java.util.Collections.unmodifiableMap(result);
    }

    public static boolean enabled(JsonNode definition) {
        return !definition.has("enabled") || definition.get("enabled").booleanValue();
    }

    public static Map<String, JsonNode> definitions(byte[] bytes) {
        return definitions(document(bytes));
    }

    static JsonNode document(byte[] bytes) {
        JsonNode root;
        try { root = JSON.readTree(bytes); }
        catch (RuntimeException ex) { throw new InvalidConfig("$", "malformed JSON or duplicate property"); }
        return root;
    }

    static Map<String, JsonNode> definitions(JsonNode root) {
        object(root, "$");
        boolean primary = root.has("mcpServers"), vscode = root.has("servers");
        if (primary == vscode) throw new InvalidConfig("$", "expected exactly one server map");
        String dialect = primary ? "mcpServers" : "servers";
        only(root, Set.of(dialect), "$");
        JsonNode servers = root.get(dialect); object(servers, dialect);
        var result = new LinkedHashMap<String, JsonNode>();
        for (String id : servers.propertyNames()) {
            String field = dialect + "." + id;
            if (id.isBlank()) throw new InvalidConfig(field, "empty server identifier");
            JsonNode value = servers.get(id); object(value, field);
            if (value.has("description")) text(value.get("description"), field + ".description");
            if (value.has("enabled") && !value.get("enabled").isBoolean())
                throw new InvalidConfig(field + ".enabled", "expected boolean");
            String type = value.has("type") ? text(value.get("type"), field + ".type")
                : value.has("command") != value.has("url") ? (value.has("command") ? "stdio" : "http") : "";
            if (type.equals("http")) {
                only(value, HTTP, field); text(value.get("url"), field + ".url");
            } else if (type.equals("stdio")) {
                only(value, STDIO, field);
                if (text(value.get("command"), field + ".command").isBlank()) throw new InvalidConfig(field, "empty command");
                if (value.has("args")) {
                    if (!value.get("args").isArray()) throw new InvalidConfig(field + ".args", "expected array");
                    for (JsonNode arg : value.get("args")) text(arg, field + ".args");
                }
                if (value.has("cwd")) text(value.get("cwd"), field + ".cwd");
            } else throw new InvalidConfig(field + ".type", "unsupported or ambiguous transport");
            for (String name : List.of("env", "headers")) if (value.has(name)) {
                object(value.get(name), field + "." + name);
                for (String key : value.get(name).propertyNames()) text(value.get(name).get(key), field + "." + name);
            }
            result.put(id, value.deepCopy());
        }
        return java.util.Collections.unmodifiableMap(result);
    }

    private static String resolve(String value, String field, Path workspace, Path project, Map<String, String> env) {
        Matcher matcher = VARIABLE.matcher(value);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String expression = matcher.group(1);
            String replacement;
            if (expression.equals("workspaceFolder")) replacement = workspace.toString();
            else if (expression.equals("projectFolder")) {
                if (project == null) throw new ServerRegistry.Fault("project_context_required");
                replacement = project.toString();
            }
            else if (expression.startsWith("env:") && expression.length() > 4) {
                replacement = env.get(expression.substring(4));
                if (replacement == null) throw new InvalidConfig(field, "missing environment variable " + expression.substring(4));
            } else throw new InvalidConfig(field, "unsupported variable expression");
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        // Deliberately no second expansion of replacement text.
        return out.toString();
    }
    private static void collectReferences(JsonNode value, Map<String, String> env, Set<String> secrets) {
        if (value.isString()) {
            Matcher matcher = VARIABLE.matcher(value.stringValue());
            while (matcher.find()) if (matcher.group(1).startsWith("env:")) {
                String secret = env.get(matcher.group(1).substring(4)); if (secret != null && !secret.isEmpty()) secrets.add(secret);
            }
        } else if (value.isObject()) for (String key : value.propertyNames()) collectReferences(value.get(key), env, secrets);
        else if (value.isArray()) value.forEach(child -> collectReferences(child, env, secrets));
    }

    private static Map<String, String> strings(JsonNode value, String field, Path workspace, Path project, Map<String, String> env) {
        if (value == null) return Map.of();
        object(value, field);
        Map<String, String> result = new LinkedHashMap<>();
        for (String key : value.propertyNames()) result.put(key, resolve(text(value.get(key), field + "." + key), field + "." + key, workspace, project, env));
        return java.util.Collections.unmodifiableMap(result);
    }
    private static void object(JsonNode value, String field) {
        if (value == null || !value.isObject()) throw new InvalidConfig(field, "expected object");
    }
    private static String text(JsonNode value, String field) {
        if (value == null || !value.isString()) throw new InvalidConfig(field, "expected string");
        String result = value.stringValue();
        if (result.indexOf(0) >= 0) throw new InvalidConfig(field, "NUL is forbidden");
        return result;
    }
    private static void only(JsonNode value, Set<String> allowed, String field) {
        for (String key : value.propertyNames()) if (!allowed.contains(key)) throw new InvalidConfig(field + "." + key, "unsupported property");
    }
}
