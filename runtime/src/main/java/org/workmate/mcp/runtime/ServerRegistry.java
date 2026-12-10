package org.workmate.mcp.runtime;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;

/** Reloads configuration for new work; each server has an independent serial lane. */
public final class ServerRegistry implements AutoCloseable {
    public record Snapshot(Map<String, ServerConfig.Server> servers, BridgeSettings settings,
                           BridgeContext context, ResolvedConfiguration configuration) { }
    public static class Fault extends RuntimeException {
        public final String code;
        public Fault(String code) { super(code); this.code = code; }
    }
    private static final class Slot {
        final ReentrantLock gate = new ReentrantLock();
        volatile McpConnection connection;
        ServerConfig.Server configuration;
        int discoverySeconds, resultBytes;
        Map<String, JsonNode> catalog;
        long catalogRevision;
        long deadline;
    }
    private final Path workspace;
    private volatile Path explicitPath;
    private final ConfigurationResolver resolver;
    private final ProjectProvider projects;
    private final ConcurrentHashMap<Key, Slot> slots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<BridgeContext, Map<String, ServerConfig.Server>> latest = new ConcurrentHashMap<>();
    private record Key(BridgeContext context, String id) { }
    private volatile boolean closed;

    public ServerRegistry(Path workspace, Path explicitPath) {
        this(workspace, explicitPath, Path.of(System.getProperty("user.home")), List::of);
    }
    public ServerRegistry(Path workspace, Path explicitPath, Path userHome, ProjectProvider projects) {
        this.workspace = workspace; this.explicitPath = explicitPath;
        this.resolver = new ConfigurationResolver(userHome); this.projects = projects;
    }
    public void diagnostics(ConfigurationResolver.Diagnostics sink) { resolver.diagnostics(sink); }

    public void setConfigPath(Path path) { explicitPath = path; }

    public BridgeContext context(JsonNode requested) {
        if (requested == null) return new BridgeContext(workspace, null);
        if (!requested.isObject() || !requested.path("workspace").isString()
                || !requested.path("workspace").stringValue().equals(workspace.toString()))
            throw new Fault("bridge_identity_mismatch");
        for (String field : requested.propertyNames())
            if (!java.util.Set.of("workspace", "project_directory").contains(field)) throw new Fault("invalid_context");
        if (!requested.has("project_directory") || requested.get("project_directory").isNull())
            return new BridgeContext(workspace, null);
        if (!requested.get("project_directory").isString()) throw new Fault("invalid_context");
        return BridgeContext.resolve(workspace, projects.projects(), Path.of(requested.get("project_directory").stringValue()), true);
    }
    public Snapshot snapshot() { return snapshot(new BridgeContext(workspace, null)); }
    public Snapshot snapshot(BridgeContext context) {
        if (closed) throw new Fault("bridge_stopped");
        if (!context.workspace().equals(workspace)) throw new Fault("bridge_identity_mismatch");
        if (context.project() != null && !projects.projects().contains(context.project()))
            throw new Fault("project_context_unavailable");
        var config = resolver.resolve(context, explicitPath, System.getenv());
        latest.put(context, config.servers());
        slots.forEach((key, slot) -> {
            if (key.context().equals(context) && slot.gate.tryLock()) {
                try { retire(key, slot); } finally { slot.gate.unlock(); }
            }
        });
        return new Snapshot(config.servers(), config.settings(), context, config);
    }
    public void projectsChanged() {
        var available = projects.projects();
        latest.keySet().forEach(context -> {
            if (context.project() != null && !available.contains(context.project()))
                latest.put(context, Map.of());
        });
        slots.forEach((key, slot) -> {
            if (slot.gate.tryLock()) {
                try { retire(key, slot); } finally { slot.gate.unlock(); }
            }
        });
    }
    public Map<String, Object> configuration(BridgeContext context) {
        var result = new LinkedHashMap<String, Object>(context.view());
        result.put("mode", "layered");
        try {
            var config = snapshot(context).configuration();
            var sources = new LinkedHashMap<String,Object>();
            config.sources().forEach((id, source) -> sources.put(id, Map.of(
                "scope", source.scope(), "path", source.path().toString(), "overridden", source.overridden())));
            result.put("sources", sources);
            result.put("configuration_ready", true); result.put("paths", config.paths());
        } catch (ConfigurationResolver.Invalid ex) {
            result.put("configuration_ready", false); result.put("paths", ex.paths);
            result.put("configuration_error", ex.code);
        } catch (Fault ex) {
            result.put("configuration_ready", false); result.put("configuration_error", ex.code);
        }
        return result;
    }
    private static Key key(Snapshot snapshot, String id) { return new Key(snapshot.context(), id); }
    public List<Map<String, Object>> servers() { return servers(new BridgeContext(workspace, null)); }
    public List<Map<String, Object>> servers(BridgeContext context) {
        Snapshot snapshot = snapshot(context);
        var result = new ArrayList<Map<String, Object>>();
        snapshot.servers().forEach((id, server) -> {
            Slot slot = slots.get(key(snapshot, id));
            var source = snapshot.configuration().sources().get(id);
            var row = new LinkedHashMap<String,Object>();
            row.put("server_id", id);
            row.put("transport", server.type());
            row.put("state", slot != null && slot.connection != null ? "connected" : "disconnected");
            row.put("source_scope", source.scope());
            row.put("source_path", source.path().toString());
            row.put("overridden", source.overridden());
            if (!source.description().isBlank()) row.put("description", source.description());
            result.add(row);
        });
        return result;
    }
    public Map<String, Object> inspect(String id) { return inspect(new BridgeContext(workspace, null), id); }
    public Map<String, Object> inspect(BridgeContext context, String id) {
        Snapshot snapshot = snapshot(context);
        return with(snapshot, id, connection -> Map.of("server_id", id, "transport", snapshot.servers().get(id).type(),
            "protocol_version", connection.initialize(remaining(slots.get(key(snapshot, id)))), "server", connection.inspect(), "stderr", connection.diagnostics()));
    }
    public Map<String, Object> tools(String id, boolean refresh) { return tools(new BridgeContext(workspace, null), id, refresh); }
    public Map<String, Object> tools(BridgeContext context, String id, boolean refresh) {
        Snapshot snapshot = snapshot(context);
        return with(snapshot, id, connection -> {
            Slot slot = slots.get(key(snapshot, id));
            if (refresh) slot.catalog = null;
            Map<String, JsonNode> catalog = catalog(slot, connection);
            var permitted = new ArrayList<JsonNode>();
            catalog.forEach((name, tool) -> { if (snapshot.settings().permits(id, name)) permitted.add(tool.deepCopy()); });
            return Map.of("server_id", id, "tools", permitted, "complete", true);
        });
    }
    public Map<String, Object> describe(String id, String name) { return describe(new BridgeContext(workspace, null), id, name); }
    public Map<String, Object> describe(BridgeContext context, String id, String name) {
        Snapshot snapshot = snapshot(context);
        return Map.of("server_id", id, "tool", tool(snapshot, id, name));
    }
    public JsonNode tool(Snapshot snapshot, String id, String name) {
        if (!snapshot.settings().permits(id, name)) throw new Fault("tool_not_allowed");
        return with(snapshot, id, connection -> {
            JsonNode tool = catalog(slots.get(key(snapshot, id)), connection).get(name);
            if (tool == null) throw new Fault("tool_not_found");
            return tool.deepCopy();
        });
    }
    public JsonNode call(Snapshot snapshot, String id, String name, Map<String, Object> arguments) {
        return invoke(snapshot, id, name, arguments, ignored -> { }, Duration.ofSeconds(snapshot.settings().toolSeconds()));
    }
    public JsonNode invoke(Snapshot snapshot, String id, String name, Map<String, Object> arguments,
                           java.util.function.Consumer<McpConnection> beforeSend, Duration listenDeadline) {
        if (!snapshot.settings().permits(id, name)) throw new Fault("tool_not_allowed");
        return with(snapshot, id, snapshot.settings().toolSeconds(), connection -> {
            Slot slot = slots.get(key(snapshot, id));
            long queuedDeadline = slot.deadline;
            JsonNode tool;
            try {
                slot.deadline = Math.min(queuedDeadline, System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(snapshot.settings().discoverySeconds()));
                tool = catalog(slot, connection).get(name);
            } finally { slot.deadline = queuedDeadline; }
            if (tool == null) throw new Fault("tool_not_found");
            ArgumentsValidator.validate(tool.get("inputSchema"), new tools.jackson.databind.json.JsonMapper().valueToTree(arguments));
            connection.clearCallResult();
            beforeSend.accept(connection);
            return connection.call(name, arguments, listenDeadline);
        });
    }
    public static Map<String,JsonNode> settingsCatalog(ServerConfig.Server server, BridgeSettings settings) {
        Slot slot = new Slot();
        slot.resultBytes = settings.resultBytes();
        Duration timeout = Duration.ofSeconds(settings.discoverySeconds());
        slot.deadline = System.nanoTime()+timeout.toNanos();
        try (var connection = new McpConnection(server,timeout,slot.resultBytes)) {
            connection.initialize(remaining(slot));
            return catalog(slot,connection);
        }
    }

    private static Map<String, JsonNode> catalog(Slot slot, McpConnection connection) {
        if (slot.catalog != null && slot.catalogRevision == connection.catalogRevision()) return slot.catalog;
        long revision = connection.catalogRevision();
        Map<String, JsonNode> tools = new LinkedHashMap<>();
        var cursors = new java.util.HashSet<String>();
        String cursor = null;
        long bytes = 0;
        for (int page = 0; page < 1000; page++) {
            JsonNode result = connection.listTools(cursor, remaining(slot));
            bytes += result.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (bytes > slot.resultBytes) throw new Fault("catalog_size_limit");
            if (!result.path("tools").isArray()) throw new Fault("invalid_tool_catalog");
            for (JsonNode tool : result.path("tools")) {
                String name = tool.path("name").stringValue("");
                if (name.isBlank() || tools.put(name, tool.deepCopy()) != null) throw new Fault("invalid_tool_catalog");
            }
            JsonNode next = result.get("nextCursor");
            if (next == null || next.isNull() || next.stringValue("").isEmpty()) {
                slot.catalog = java.util.Collections.unmodifiableMap(tools);
                slot.catalogRevision = revision;
                return slot.catalog;
            }
            if (!next.isString() || !cursors.add(next.stringValue())) throw new Fault("invalid_pagination_cursor");
            cursor = next.stringValue();
        }
        throw new Fault("catalog_page_limit");
    }
    private <T> T with(Snapshot snapshot, String id, Function<McpConnection, T> action) {
        return with(snapshot, id, snapshot.settings().discoverySeconds(), action);
    }
    private <T> T with(Snapshot snapshot, String id, int waitSeconds, Function<McpConnection, T> action) {
        ServerConfig.Server config = snapshot.servers().get(id);
        if (config == null) throw new Fault("server_not_found");
        Slot slot = slots.computeIfAbsent(key(snapshot, id), ignored -> new Slot());
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(waitSeconds);
        try {
            if (!slot.gate.tryLock(waitSeconds, java.util.concurrent.TimeUnit.SECONDS)) throw new Fault("server_busy");
        } catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new Fault("operation_interrupted"); }
        try {
            slot.deadline = deadline;
            if (closed) throw new Fault("bridge_stopped");
            if (!config.equals(slot.configuration) || slot.connection == null
                    || slot.discoverySeconds != snapshot.settings().discoverySeconds() || slot.resultBytes != snapshot.settings().resultBytes()) {
                if (slot.connection != null) slot.connection.close();
                slot.catalog = null;
                slot.configuration = config;
                slot.discoverySeconds = snapshot.settings().discoverySeconds(); slot.resultBytes = snapshot.settings().resultBytes();
                slot.connection = new McpConnection(config, Duration.ofSeconds(slot.discoverySeconds), slot.resultBytes);
                if (closed) { slot.connection.close(); slot.connection = null; throw new Fault("bridge_stopped"); }
            }
            try { return action.apply(slot.connection); }
            catch (RuntimeException ex) {
                if (!(ex instanceof Fault)) { slot.connection.close(); slot.connection = null; slot.catalog = null; }
                throw ex;
            }
        } finally {
            try { retire(key(snapshot, id), slot); } finally { slot.gate.unlock(); }
        }
    }
    private void retire(Key key, Slot slot) {
        var current = latest.get(key.context());
        if (current != null && !java.util.Objects.equals(current.get(key.id()), slot.configuration)
                && slot.connection != null) {
            slot.connection.close(); slot.connection = null; slot.catalog = null;
        }
    }
    private static Duration remaining(Slot slot) {
        long nanos = slot.deadline - System.nanoTime();
        if (nanos <= 0) throw new Fault("discovery_timeout");
        return Duration.ofNanos(nanos);
    }
    @Override public void close() {
        closed = true;
        RuntimeException failure = null;
        for (Slot slot : slots.values()) {
            var connection = slot.connection;
            if (connection != null) try { connection.close(); }
            catch (RuntimeException ex) { if (failure == null) failure = new Fault("bridge_shutdown_failed"); }
        }
        if (failure != null) throw failure;
    }
}
