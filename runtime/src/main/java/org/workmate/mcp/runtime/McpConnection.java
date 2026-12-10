package org.workmate.mcp.runtime;

import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.json.schema.jackson3.DefaultJsonSchemaValidator;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A persistent, serialized SDK connection. No automatic replay of tools/call. */
public final class McpConnection implements AutoCloseable {
    public static final List<String> VERSIONS = List.of("2025-06-18", "2025-11-25");
    private static final JsonMapper JSON = JsonMapper.shared().rebuild()
        .enable(tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private static final io.modelcontextprotocol.json.McpJsonMapper SDK_JSON =
        new io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper(JSON);
    private final ServerConfig.Server server;
    private final McpAsyncClient client;
    private final Capture transport;
    private final OwnedStdioTransport stdio;
    private final Duration discoveryTimeout;
    private final ArrayDeque<String> stderr = new ArrayDeque<>();
    private String protocol;
    private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();

    public McpConnection(ServerConfig.Server server) {
        this(server, Duration.ofSeconds(5), 10 * 1024 * 1024);
    }
    public McpConnection(ServerConfig.Server server, Duration discoveryTimeout, int maximumResponse) {
        this.server = server;
        this.discoveryTimeout = discoveryTimeout;
        McpClientTransport underlying;
        if (server.type().equals("http")) {
            HttpRequest.Builder request = HttpRequest.newBuilder();
            server.headers().forEach(request::header);
            var uri = server.url();
            String endpoint = uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
            if (uri.getRawQuery() != null) endpoint += "?" + uri.getRawQuery();
            underlying = HttpClientStreamableHttpTransport.builder(uri.getScheme() + "://" + uri.getRawAuthority())
                .endpoint(endpoint).requestBuilder(request)
                .jsonMapper(SDK_JSON)
                .clientBuilder(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER))
                .connectTimeout(discoveryTimeout).resumableStreams(false).openConnectionOnStartup(false)
                .supportedProtocolVersions(VERSIONS).maxResponseSize(maximumResponse).build();
        } else {
            underlying = new OwnedStdioTransport(server, SDK_JSON, maximumResponse, line -> {
                synchronized (stderr) {
                    if (stderr.size() == 100) stderr.removeFirst();
                    String safe = redact(line);
                    stderr.addLast(safe.length() > 8192 ? safe.substring(0, 8192) : safe);
                }
            });
        }
        stdio = underlying instanceof OwnedStdioTransport owned ? owned : null;
        transport = new Capture(underlying);
        client = McpClient.async(transport).initializationTimeout(discoveryTimeout)
            .jsonSchemaValidator(new DefaultJsonSchemaValidator(JSON))
            .requestTimeout(Duration.ofDays(1))
            .capabilities(McpSchema.ClientCapabilities.builder().build())
            .clientInfo(McpSchema.Implementation.builder("workmate-mcp-bridge", "1.0.0").build())
            .enableCallToolSchemaCaching(false).build();
    }

    public synchronized String initialize() {
        return initialize(discoveryTimeout);
    }
    public synchronized String initialize(Duration maximum) {
        if (closed.get()) throw new IllegalStateException("connection_closed");
        if (protocol == null) {
            McpSchema.InitializeResult result;
            try { result = await(client.initialize(), maximum.compareTo(discoveryTimeout) < 0 ? maximum : discoveryTimeout); }
            catch (RuntimeException ex) {
                var raw = transport.responses.get("initialize");
                if (raw != null && raw.result() != null) {
                    String selected = JSON.valueToTree(raw.result()).path("protocolVersion").stringValue("");
                    if (!selected.isEmpty() && !VERSIONS.contains(selected)) throw new IllegalStateException("unsupported_protocol_version");
                }
                Throwable transportFailure = transport.failure.get();
                if (transportFailure != null) throw new IllegalStateException("mcp_connection_failed", transportFailure);
                throw ex;
            }
            if (result == null || !VERSIONS.contains(result.protocolVersion())) {
                close(); throw new IllegalStateException("unsupported_protocol_version");
            }
            protocol = result.protocolVersion();
        }
        return protocol;
    }
    public synchronized JsonNode listTools(String cursor) {
        return listTools(cursor, discoveryTimeout);
    }
    public synchronized JsonNode listTools(String cursor, Duration maximum) {
        long end = System.nanoTime() + maximum.toNanos();
        initialize(maximum); transport.responses.remove("tools/list");
        long remaining = end - System.nanoTime();
        if (remaining <= 0) throw new IllegalStateException("discovery_timeout");
        await(client.listTools(cursor), Duration.ofNanos(remaining));
        return rawResponse("tools/list");
    }
    public synchronized JsonNode call(String name, Map<String, Object> arguments, Duration deadline) {
        initialize(); transport.responses.remove("tools/call"); transport.unsupportedCapability = false;
        try { await(client.callTool(McpSchema.CallToolRequest.builder(name).arguments(arguments).build()), deadline); }
        catch (RuntimeException ex) {
            if (transport.unsupportedCapability) throw new IllegalStateException("unsupported_client_capability");
            throw ex;
        }
        if (transport.unsupportedCapability) throw new IllegalStateException("unsupported_client_capability");
        return rawResponse("tools/call");
    }
    private <T> T await(Mono<T> response, Duration maximum) {
        return (stdio == null ? response : Mono.firstWithSignal(response, stdio.failure().flatMap(Mono::error))).block(maximum);
    }
    private JsonNode rawResponse(String method) {
        var response = transport.responses.get(method);
        if (response == null) throw new IllegalStateException("missing_protocol_response");
        return JSON.valueToTree(response.result());
    }
    public List<String> diagnostics() { synchronized (stderr) { return List.copyOf(stderr); } }
    public JsonNode inspect() { return redactNode(JSON.valueToTree(client.getCurrentInitializationResult())); }
    public long catalogRevision() { return transport.revision.get(); }
    public JsonNode callResult() {
        var response = transport.responses.get("tools/call");
        return response != null && response.result() != null ? JSON.valueToTree(response.result()) : null;
    }
    void clearCallResult() { transport.responses.remove("tools/call"); transport.unsupportedCapability = false; }
    public JsonNode safeCallError() {
        var response = transport.responses.get("tools/call");
        if (response == null || response.error() == null) return null;
        return redactNode(JSON.valueToTree(response));
    }
    private JsonNode redactNode(JsonNode value) {
        if (value.isString()) return JSON.valueToTree(redact(value.stringValue()));
        if (value.isArray()) { var array = JSON.createArrayNode(); value.forEach(child -> array.add(redactNode(child))); return array; }
        if (value.isObject()) { var object = JSON.createObjectNode(); for (String key : value.propertyNames()) object.set(redact(key), redactNode(value.get(key))); return object; }
        return value.deepCopy();
    }
    public void cancelCurrent(String reason) {
        Object request = transport.currentCall.get();
        if (request == null) return;
        try {
            transport.delegate.sendMessage(new McpSchema.JSONRPCNotification("2.0", "notifications/cancelled", Map.of("requestId", request, "reason", reason)))
                .block(Duration.ofSeconds(5));
        } catch (RuntimeException ignored) { /* Sending a notification is not proof of cancellation. */ }
    }
    private String redact(String line) {
        var secrets = new java.util.ArrayList<>(server.secrets());
        secrets.sort(java.util.Comparator.comparingInt(String::length).reversed());
        for (String secret : secrets) if (!secret.isEmpty()) {
            line = line.replace(secret, "[REDACTED]");
            if (secret.startsWith("Bearer ")) line = line.replace(secret.substring(7), "[REDACTED]");
        }
        return line;
    }
    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try { client.closeGracefully().block(Duration.ofSeconds(5)); }
        catch (RuntimeException ex) { transport.delegate.close(); }
    }

    /** Keep the original JSON-RPC result before SDK DTO conversion drops extension fields. */
    private static final class Capture implements McpClientTransport {
        private final McpClientTransport delegate;
        private final java.util.concurrent.ConcurrentHashMap<Object, String> requests = new java.util.concurrent.ConcurrentHashMap<>();
        private final java.util.concurrent.ConcurrentHashMap<String, McpSchema.JSONRPCResponse> responses = new java.util.concurrent.ConcurrentHashMap<>();
        private final java.util.concurrent.atomic.AtomicLong revision = new java.util.concurrent.atomic.AtomicLong();
        private volatile boolean unsupportedCapability;
        private final java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
        private final java.util.concurrent.atomic.AtomicReference<Object> currentCall = new java.util.concurrent.atomic.AtomicReference<>();
        Capture(McpClientTransport delegate) { this.delegate = delegate; }
        @Override public Mono<Void> connect(Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler) {
            return delegate.connect(message -> message.flatMap(value -> {
                if (value instanceof McpSchema.JSONRPCNotification notification
                        && notification.method().equals("notifications/tools/list_changed")) {
                    revision.incrementAndGet(); return Mono.empty();
                }
                if (value instanceof McpSchema.JSONRPCRequest request && List.of("elicitation/create", "sampling/createMessage", "roots/list").contains(request.method())) {
                    unsupportedCapability = true;
                    return delegate.sendMessage(McpSchema.JSONRPCResponse.error(request.id(),
                        new McpSchema.JSONRPCResponse.JSONRPCError(-32601, "unsupported_client_capability", Map.of("capability", request.method()))))
                        .then(Mono.empty());
                }
                if (value instanceof McpSchema.JSONRPCResponse rpc) {
                    String method = requests.remove(rpc.id());
                    if (method != null) responses.put(method, rpc);
                    if ("tools/call".equals(method)) currentCall.updateAndGet(current -> java.util.Objects.equals(current, rpc.id()) ? null : current);
                }
                return handler.apply(Mono.just(value));
            }));
        }
        @Override public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
            if (message instanceof McpSchema.JSONRPCRequest request) {
                requests.put(request.id(), request.method());
                if (request.method().equals("tools/call")) currentCall.set(request.id());
            }
            return delegate.sendMessage(message);
        }
        @Override public Mono<Void> closeGracefully() { return delegate.closeGracefully(); }
        @Override public <T> T unmarshalFrom(Object value, TypeRef<T> type) { return delegate.unmarshalFrom(value, type); }
        @Override public void setExceptionHandler(Consumer<Throwable> handler) { delegate.setExceptionHandler(error -> { failure.compareAndSet(null, error); handler.accept(error); }); }
        @Override public List<String> protocolVersions() { return VERSIONS; }
    }
}
