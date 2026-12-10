package org.workmate.mcp.runtime;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Admission is durable and fast. Only scheduled work may dispatch to MCP. */
public final class OperationRunner implements AutoCloseable {
    private static final JsonMapper JSON = JsonMapper.shared().rebuild()
        .enable(tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private final ServerRegistry registry;
    private final OperationJournal journal;
    private final OperationScheduler scheduler;
    private final ConcurrentHashMap<String, McpConnection> active = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public OperationRunner(ServerRegistry registry, OperationJournal journal, OperationScheduler scheduler) {
        this.registry = registry; this.journal = journal; this.scheduler = scheduler;
        scheduleCleanup();
    }
    public JsonNode start(String suppliedId, String server, String tool, JsonNode arguments) throws IOException {
        return start(suppliedId, server, tool, arguments, registry.context(null));
    }
    public JsonNode start(String suppliedId, String server, String tool, JsonNode arguments, BridgeContext context) throws IOException {
        if (closed) throw new ServerRegistry.Fault("bridge_stopped");
        String id = OperationJournal.id(suppliedId);
        if (arguments == null || !arguments.isObject()) throw new ServerRegistry.Fault("invalid_arguments");
        JsonNode copied = arguments.deepCopy();
        String legacy = CanonicalRequest.fingerprint(server, tool, copied);
        String fingerprint = CanonicalRequest.fingerprint(context, server, tool, copied);
        if (journal.existing(id, fingerprint, legacy, context)) return journal.get(id);
        var snapshot = registry.snapshot(context);
        if (!snapshot.servers().containsKey(server)) throw new ServerRegistry.Fault("server_not_found");
        if (!snapshot.settings().permits(server, tool)) throw new ServerRegistry.Fault("tool_not_allowed");
        var accepted = journal.accept(id, server, tool, fingerprint, snapshot.settings(), context);
        if (accepted.created()) {
            try { scheduler.schedule("operation-" + id, () -> execute(id, server, tool, copied, snapshot), 0); }
            catch (RuntimeException ex) { journal.failBeforeDispatch(id, "local_api", "scheduling_failed", Map.of()); }
        }
        return journal.get(id);
    }
    public JsonNode get(String id) throws IOException { return journal.get(id); }
    public JsonNode cancel(String supplied) throws IOException {
        String id = OperationJournal.id(supplied);
        JsonNode result = journal.cancel(id);
        if (result.path("state").stringValue().equals("unknown")) {
            McpConnection connection = active.get(id);
            if (connection != null) connection.cancelCurrent("user_requested");
        }
        return journal.get(id);
    }
    private void execute(String id, String server, String tool, JsonNode arguments, ServerRegistry.Snapshot snapshot) {
        if (closed) return;
        try {
            @SuppressWarnings("unchecked") Map<String, Object> values = JSON.convertValue(arguments, Map.class);
            JsonNode result = registry.invoke(snapshot, server, tool, values, connection -> {
                active.put(id, connection);
                try {
                    if (closed || !journal.dispatch(id)) throw new ServerRegistry.Fault("operation_cancelled");
                    scheduler.schedule("deadline-" + id, () -> timeout(id), snapshot.settings().toolSeconds() * 1000L);
                } catch (IOException ex) { throw new ServerRegistry.Fault("operation_journal_write_failed"); }
            }, Duration.ofDays(1));
            boolean failed = result.path("isError").booleanValue(false);
            journal.complete(id, result, failed ? "failed" : "completed", failed ? OperationJournal.error("tool", "tool_error", Map.of()) : null);
        } catch (Exception ex) {
            if (closed) return;
            try {
                JsonNode metadata = journal.metadata(id);
                if (metadata.path("state").stringValue().equals("cancelled")) return;
                if (!metadata.path("dispatch_stage").stringValue().equals("possibly_sent")) {
                    if (ex instanceof ArgumentsValidator.Invalid invalid) journal.failBeforeDispatch(id, "validation", invalid.code, invalid.locations);
                    else journal.failBeforeDispatch(id, category(ex), code(ex), Map.of());
                } else {
                    McpConnection connection = active.get(id);
                    JsonNode rpcError = connection == null ? null : connection.safeCallError();
                    JsonNode rawResult = connection == null ? null : connection.callResult();
                    if (rpcError != null) journal.complete(id, rpcError, "failed", OperationJournal.error("json_rpc", "json_rpc_error", Map.of("rpc_code", rpcError.path("error").path("code").intValue())));
                    else if (rawResult != null) {
                        boolean capability = code(ex).equals("unsupported_client_capability");
                        boolean toolError = rawResult.path("isError").booleanValue(false);
                        journal.complete(id, rawResult, capability || toolError ? "failed" : "completed",
                            capability ? OperationJournal.error("capability", code(ex), Map.of())
                                : toolError ? OperationJournal.error("tool", "tool_error", Map.of()) : null);
                    }
                    else journal.unknown(id, oversized(ex) ? "result" : "transport", oversized(ex) ? "result_too_large" : code(ex));
                }
            } catch (IOException | RuntimeException ignored) {
                try { journal.unknown(id, "local_api", "operation_journal_write_failed"); }
                catch (IOException | RuntimeException unavailable) { /* Durable possibly_sent remains conservative on recovery. */ }
            }
        } finally { active.remove(id); }
    }
    private void timeout(String id) {
        if (closed) return;
        try {
            journal.unknown(id, "transport", "tool_timeout");
            if (journal.metadata(id).path("state").stringValue().equals("unknown")) {
                var connection = active.get(id); if (connection != null) connection.cancelCurrent("deadline_exceeded");
            }
        } catch (IOException | RuntimeException ignored) { }
    }
    private static String category(Exception ex) {
        String code = code(ex);
        if (oversized(ex) || code.startsWith("catalog_") && code.endsWith("limit")) return "result";
        if (code.equals("unsupported_client_capability") || code.equals("unsupported_protocol_version")) return "capability";
        if (code.equals("operation_journal_write_failed")) return "local_api";
        if (java.util.Set.of("tool_not_allowed", "tool_not_found", "invalid_tool_catalog", "invalid_pagination_cursor").contains(code)) return "validation";
        if (java.util.Set.of("invalid_configuration", "server_not_found").contains(code)) return "configuration";
        return "transport";
    }
    private static String code(Exception ex) {
        if (ex instanceof ServerRegistry.Fault fault) return fault.code;
        for (Throwable cause = ex; cause != null; cause = cause.getCause())
            if (cause instanceof OwnedStdioTransport.Failure failure) return failure.code;
        if ("unsupported_client_capability".equals(ex.getMessage()) || "unsupported_protocol_version".equals(ex.getMessage())) return ex.getMessage();
        return "mcp_connection_failed";
    }
    private static boolean oversized(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current.getClass().getSimpleName().equals("MaxSizeExceededException")
                    || current instanceof OwnedStdioTransport.Failure failure && failure.code.equals("result_too_large")) return true;
        }
        return false;
    }
    private void scheduleCleanup() {
        scheduler.schedule("result-cleanup", () -> {
            if (closed) return;
            try { journal.prune(); } catch (IOException | RuntimeException ignored) { }
            if (!closed) scheduleCleanup();
        }, 60000);
    }
    @Override public void close() throws IOException {
        closed = true;
        try { journal.close(); } finally { scheduler.close(); }
    }
}
