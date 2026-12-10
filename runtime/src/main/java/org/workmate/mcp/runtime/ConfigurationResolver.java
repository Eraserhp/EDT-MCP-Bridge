package org.workmate.mcp.runtime;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Resolves lists in ascending priority and replaces complete server definitions by ID. */
public final class ConfigurationResolver {
    private final Path userHome;
    public ConfigurationResolver(Path userHome) { this.userHome = userHome; }
    @FunctionalInterface
    public interface Diagnostics { void report(String scope, Path path, String reason); }

    private volatile Diagnostics diagnostics=(scope,path,reason)->{};
    public void diagnostics(Diagnostics sink) { diagnostics=sink; }
    public static final class Invalid extends ServerRegistry.Fault {
        public final List<Map<String, Object>> paths;
        public Invalid(List<Map<String, Object>> paths) { super("invalid_configuration"); this.paths = List.copyOf(paths); }
    }
    private record Input(String scope, Path path) { }
    private record Definition(JsonNode value, Input input, boolean overridden) { }
    private static boolean present(Path path) throws IOException {
        try { Files.readAttributes(path, BasicFileAttributes.class); return true; }
        catch (NoSuchFileException ex) { return false; }
    }
    /** Add one source, in ascending priority order, replacing complete definitions by ID. */
    public static <T> void overlay(Map<String,T> winners, Map<String,JsonNode> rows,
            java.util.function.BiFunction<JsonNode,Boolean,T> entry) {
        rows.forEach((id,value) -> winners.put(id,entry.apply(value,winners.containsKey(id))));
    }

    public static Path serverList(Path root) {
        return root.resolve(".workmate/mcp.json");
    }

    public ResolvedConfiguration resolve(BridgeContext context, Path explicit, Map<String, String> environment) {
        var paths = new ArrayList<Map<String, Object>>();
        var inputs = new ArrayList<Input>();
        Path current = context.workspace().resolve(".workmate/mcp-bridge.json");
        String scope = "workspace";
        try {
            ConfigurationFiles.prepareSettings(context.workspace());
            var settings = BridgeSettings.read(current);
            var lists = settings.serverLists() == null ? ServerLists.legacy(explicit == null ? "" : explicit.toString()) : settings.serverLists();
            for (var source : lists.sources(context, userHome)) {
                scope = source.scope();
                current = source.path();
                boolean exists = present(current);
                paths.add(Map.of("scope", scope, "path", current.toString(), "status", exists ? "selected" : "missing"));
                if (exists) {
                    for (var it = inputs.iterator(); it.hasNext();) {
                        if (Files.isSameFile(it.next().path(), current)) it.remove();
                    }
                    inputs.add(new Input(scope, current));
                } else if (source.required()) {
                    diagnostics.report(scope,current,"missing");
                    throw new Invalid(paths);
                }
            }
            var definitions = new LinkedHashMap<String, Definition>();
            for (Input input : inputs) {
                scope = input.scope(); current = input.path();
                overlay(definitions,ServerConfig.definitions(Files.readAllBytes(current)),
                    (value,overridden)->new Definition(value,input,overridden));
            }
            var servers = new LinkedHashMap<String, ServerConfig.Server>();
            var sources = new LinkedHashMap<String, ResolvedConfiguration.Source>();
            var json = new JsonMapper();
            for (var entry : definitions.entrySet()) {
                Definition definition = entry.getValue();
                scope = definition.input().scope(); current = definition.input().path();
                var wrapper = json.createObjectNode();
                wrapper.set("mcpServers", json.createObjectNode().set(entry.getKey(), definition.value()));
                servers.putAll(ServerConfig.parse(json.writeValueAsBytes(wrapper), current,
                    context.workspace(), context.project(), environment));
                sources.put(entry.getKey(), new ResolvedConfiguration.Source(scope, current, definition.overridden(),
                    definition.value().path("description").stringValue("")));
            }
            scope = "workspace"; current = context.workspace().resolve(".workmate/mcp-bridge.json");
            diagnostics.report(scope,current,null);
            for (var entry:paths) diagnostics.report((String)entry.get("scope"),Path.of((String)entry.get("path")),null);
            return new ResolvedConfiguration(context, "layered",
                Collections.unmodifiableMap(servers), Collections.unmodifiableMap(sources),
                List.copyOf(paths), settings);
        } catch (Invalid ex) { throw ex; }
        catch (IOException | ServerConfig.InvalidConfig ex) {
            var detail = new LinkedHashMap<String,Object>();
            detail.put("scope", scope); detail.put("path", current.toString()); detail.put("status", "error");
            detail.put("code", ex instanceof AccessDeniedException ? "access_denied"
                : ex instanceof NoSuchFileException ? "missing" : ex instanceof IOException ? "io_error" : "invalid_configuration");
            if (ex instanceof ServerConfig.InvalidConfig) detail.put("field", "$");
            // Never expose parser text or user-controlled property names.
            diagnostics.report(scope,current,ex instanceof ServerConfig.InvalidConfig invalid ? invalid.reasonCode : (String)detail.get("code"));
            paths.add(detail); throw new Invalid(paths);
        }
    }
}
