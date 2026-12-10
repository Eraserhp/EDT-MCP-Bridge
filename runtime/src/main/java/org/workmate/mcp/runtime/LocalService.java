package org.workmate.mcp.runtime;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** One authenticated loopback API per workspace state directory. */
public final class LocalService implements AutoCloseable {
    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final Path descriptor;
    private final Path workspace;
    private final Path userHome;
    private final ProjectProvider projects;
    private Path index;
    private volatile String discoveryError;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private final HttpServer server;
    private final ExecutorService workers;
    private final String instance = UUID.randomUUID().toString();
    private final String token;
    private final String authority;
    private final ServerRegistry registry;
    private final OperationRunner operations;
    private boolean closed;

    public void diagnostics(ConfigurationResolver.Diagnostics sink) { registry.diagnostics(sink); }

    public void setConfigPath(Path path) { registry.setConfigPath(path); }

    public LocalService(Path workspace, Path state) throws IOException {
        this(workspace, state, null);
    }
    public LocalService(Path workspace, Path state, Path selectedConfig) throws IOException {
        this(workspace, state, selectedConfig, OperationScheduler.forTests());
    }
    public LocalService(Path workspace, Path state, Path selectedConfig, OperationScheduler scheduler) throws IOException {
        this(workspace, state, selectedConfig, scheduler, Path.of(System.getProperty("user.home")), java.util.List::of);
    }
    public LocalService(Path workspace, Path state, Path selectedConfig, OperationScheduler scheduler,
                        Path userHome, ProjectProvider projects) throws IOException {
        this.workspace = workspace.toRealPath();
        this.userHome = userHome; this.projects = projects;
        registry = new ServerRegistry(this.workspace, selectedConfig, userHome, projects);
        Files.createDirectories(state);
        PrivateFiles.restrict(state);
        descriptor = state.resolve("connection.json");
        FileChannel channel = FileChannel.open(state.resolve("service.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock acquired = null;
        HttpServer api = null;
        ExecutorService executor = null;
        OperationJournal journal = null;
        OperationRunner runner = null;
        try {
            try { acquired = channel.tryLock(); }
            catch (java.nio.channels.OverlappingFileLockException ex) { throw new IOException("Workspace bridge already owns state"); }
            if (acquired == null) throw new IOException("Workspace bridge already owns state");
            PrivateFiles.restrict(state.resolve("service.lock"));
            journal = new OperationJournal(state.resolve("operations"));
            runner = new OperationRunner(registry, journal, scheduler);
            operations = runner;
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            api = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
            authority = "127.0.0.1:" + api.getAddress().getPort();
            executor = Executors.newFixedThreadPool(4, runnable -> {
                Thread thread = new Thread(runnable, "workmate-mcp-api");
                thread.setDaemon(true); return thread;
            });
            api.setExecutor(executor);
            api.createContext("/v1/rpc", this::request);
            api.start();
            PrivateFiles.publish(descriptor, JSON.writeValueAsBytes(Map.of(
                "api_version", 1, "endpoint", "http://" + authority + "/v1/rpc",
                "instance_id", instance, "workspace", this.workspace.toString(), "token", token)));
            publishIndex();
        } catch (IOException | RuntimeException ex) {
            if (api != null) api.stop(0);
            if (executor != null) executor.shutdownNow();
            if (runner != null) runner.close(); else if (journal != null) journal.close();
            scheduler.close(); registry.close();
            if (acquired != null) acquired.release();
            channel.close();
            throw ex;
        }
        lockChannel = channel; lock = acquired; server = api; workers = executor;
    }

    public synchronized void publishIndex() {
        if (closed) return;
        registry.projectsChanged();
        try {
            Path directory = userHome.resolve(".workmate/mcp-bridge/instances");
            Files.createDirectories(directory); PrivateFiles.restrict(directory);
            Path destination = directory.resolve(instance + ".json");
            PrivateFiles.publish(destination, JSON.writeValueAsBytes(Map.of("api_version", 1,
                "workspace", workspace.toString(), "instance_id", instance, "descriptor_path", descriptor.toString(),
                "projects", projects.projects().stream().map(Path::toString).toList())));
            index = destination; discoveryError = null;
        } catch (IOException | RuntimeException ex) { discoveryError = "instance_index_unavailable"; }
    }
    private Map<String, Object> health(BridgeContext context) {
        var result = new java.util.LinkedHashMap<String, Object>(registry.configuration(context));
        result.put("ready", true); result.put("instance_id", instance);
        result.put("projects", projects.projects().stream().map(Path::toString).toList());
        if (discoveryError != null) result.put("discovery_error", discoveryError);
        return result;
    }

    private void request(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!exchange.getRequestURI().getPath().equals("/v1/rpc")
                    || exchange.getRequestURI().getRawQuery() != null) {
                failure(exchange, 404, "invalid_endpoint"); return;
            }
            if (!authority.equals(exchange.getRequestHeaders().getFirst("Host"))
                    || exchange.getRequestHeaders().get("Host").size() != 1
                    || exchange.getRequestHeaders().containsKey("Origin")) {
                failure(exchange, 403, "invalid_host_or_origin"); return;
            }
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (auth == null || exchange.getRequestHeaders().get("Authorization").size() != 1
                    || !MessageDigest.isEqual(("Bearer " + token).getBytes(StandardCharsets.UTF_8), auth.getBytes(StandardCharsets.UTF_8))) {
                failure(exchange, 401, "invalid_token"); return;
            }
            if (!exchange.getRequestMethod().equals("POST")) {
                failure(exchange, 405, "invalid_method"); return;
            }
            byte[] bytes = exchange.getRequestBody().readNBytes(1048577);
            if (bytes.length > 1048576) { failure(exchange, 413, "request_too_large"); return; }
            JsonNode request;
            try { request = JSON.readTree(bytes); }
            catch (RuntimeException ex) { failure(exchange, 400, "invalid_json"); return; }
            if (request == null || !request.isObject() || !request.path("api_version").isIntegralNumber()
                    || request.path("api_version").intValue() != 1 || !request.path("action").isString()
                    || !request.path("payload").isObject()) {
                failure(exchange, 400, "invalid_request"); return;
            }
            try {
                JsonNode payload = request.path("payload");
                BridgeContext context = registry.context(request.get("context"));
                Object data = switch (request.path("action").stringValue()) {
                    case "health" -> health(context);
                    case "configuration.inspect" -> registry.configuration(context);
                    case "servers.list" -> registry.servers(context);
                    case "servers.inspect" -> registry.inspect(context, required(payload, "server_id"));
                    case "tools.list" -> {
                        if (payload.has("refresh") && !payload.get("refresh").isBoolean()) throw new ServerRegistry.Fault("invalid_request");
                        yield registry.tools(context, required(payload, "server_id"), payload.path("refresh").booleanValue(false));
                    }
                    case "tools.describe" -> registry.describe(context, required(payload, "server_id"), required(payload, "tool_name"));
                    case "tools.start" -> operations.start(required(payload, "operation_id"), required(payload, "server_id"),
                        required(payload, "tool_name"), arguments(payload), context);
                    case "operations.get" -> operations.get(required(payload, "operation_id"));
                    case "operations.cancel" -> operations.cancel(required(payload, "operation_id"));
                    default -> throw new ServerRegistry.Fault("unsupported_action");
                };
                send(exchange, 200, Map.of("api_version", 1, "ok", true, "data", data));
            } catch (ServerRegistry.Fault ex) { failure(exchange, 400, ex.code); }
            catch (IOException ex) { failure(exchange, 500, "operation_journal_error"); }
            catch (RuntimeException ex) {
                String code = ex.getMessage() != null && ListCodes.contains(ex.getMessage()) ? ex.getMessage() : "mcp_connection_failed";
                failure(exchange, 502, code);
            }
        }
    }
    private static final java.util.Set<String> ListCodes = java.util.Set.of("unsupported_protocol_version", "unsupported_client_capability");
    private static String required(JsonNode payload, String key) {
        JsonNode value = payload.get(key);
        if (value == null || !value.isString() || value.stringValue().isBlank()) throw new ServerRegistry.Fault("invalid_request");
        return value.stringValue();
    }
    private static JsonNode arguments(JsonNode payload) {
        if (payload.has("arguments") == payload.has("arguments_json")) throw new ServerRegistry.Fault("invalid_arguments");
        JsonNode arguments = payload.get("arguments");
        if (arguments == null) {
            if (!payload.get("arguments_json").isString()) throw new ServerRegistry.Fault("invalid_arguments");
            try { arguments = JSON.readTree(payload.get("arguments_json").stringValue()); }
            catch (RuntimeException ex) { throw new ServerRegistry.Fault("invalid_arguments"); }
        }
        if (arguments == null || !arguments.isObject()) throw new ServerRegistry.Fault("invalid_arguments");
        return arguments;
    }
    private void failure(HttpExchange exchange, int status, String code) throws IOException {
        send(exchange, status, Map.of("api_version", 1, "ok", false, "error", Map.of(
            "category", "local_api", "code", code, "message", code)));
    }
    private void send(HttpExchange exchange, int status, Map<String, Object> value) throws IOException {
        var envelope = new java.util.LinkedHashMap<String, Object>();
        envelope.put("data", null); envelope.put("error", null); envelope.putAll(value);
        byte[] body = JSON.writeValueAsBytes(envelope);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }
    @Override public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        server.stop(0);
        workers.shutdownNow();
        try { try { operations.close(); } finally { registry.close(); } }
        finally {
            try { if (index != null) Files.deleteIfExists(index); Files.deleteIfExists(descriptor); }
            finally { try { lock.release(); } finally { lockChannel.close(); } }
        }
    }
}
