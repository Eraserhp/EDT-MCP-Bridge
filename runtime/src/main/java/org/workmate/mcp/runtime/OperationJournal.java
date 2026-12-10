package org.workmate.mcp.runtime;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Durable local deduplication. Arguments are never written to the journal. */
public final class OperationJournal implements AutoCloseable {
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    public record Accepted(String id, boolean created) { }
    private final Path directory;
    private final Clock clock;
    private final Map<String, ObjectNode> records = new HashMap<>();
    private final FileChannel lockChannel;
    private final FileLock lock;
    private boolean closed;

    public OperationJournal(Path directory) throws IOException { this(directory, Clock.systemUTC()); }
    public OperationJournal(Path directory, Clock clock) throws IOException {
        this.directory = directory.toAbsolutePath(); this.clock = clock;
        Files.createDirectories(this.directory); PrivateFiles.restrict(this.directory);
        lockChannel = FileChannel.open(this.directory.resolve("journal.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock acquired = null;
        try {
            try { acquired = lockChannel.tryLock(); }
            catch (java.nio.channels.OverlappingFileLockException ex) { throw new IOException("operation_journal_owned"); }
            if (acquired == null) throw new IOException("operation_journal_owned");
            PrivateFiles.restrict(this.directory.resolve("journal.lock"));
            try (var files = Files.list(this.directory)) {
                for (Path path : files.filter(p -> p.getFileName().toString().endsWith(".record.json")).toList()) {
                    JsonNode value = JSON.readTree(Files.readAllBytes(path));
                    if (!(value instanceof ObjectNode record)) throw new IOException("operation_journal_corrupt");
                    String id = id(record.path("operation_id").stringValue(""));
                    if (!path.equals(recordPath(id)) || !record.path("fingerprint").stringValue("").matches("[0-9a-f]{64}")
                            || !Set.of("running", "completed", "failed", "cancelled", "unknown").contains(record.path("state").stringValue(""))) {
                        throw new IOException("operation_journal_corrupt");
                    }
                    if (record.has("result_path") && !record.path("result_path").stringValue().equals(resultPath(id).toString())) throw new IOException("operation_journal_corrupt");
                    records.put(id, record);
                    if (record.has("pending_state") && Files.isRegularFile(resultPath(id))) commitResult(record);
                    else if (record.path("state").stringValue().equals("running")) {
                        record.put("state", "unknown"); record.remove("pending_state"); record.remove("pending_error");
                        record.set("error", error("transport", "service_restarted", Map.of())); persist(record);
                    }
                }
            }
            prune();
        } catch (IOException | RuntimeException ex) {
            if (acquired != null) acquired.release(); lockChannel.close(); throw ex;
        }
        lock = acquired;
    }

    public static String id(String value) {
        try {
            String canonical = UUID.fromString(value).toString();
            if (!canonical.equalsIgnoreCase(value)) throw new IllegalArgumentException();
            return canonical;
        } catch (RuntimeException ex) { throw new ServerRegistry.Fault("invalid_operation_id"); }
    }
    public synchronized boolean existing(String supplied, String fingerprint) throws IOException {
        ensureOpen(); String id = id(supplied); ObjectNode record = records.get(id);
        if (record == null) return false;
        if (!record.path("fingerprint").stringValue().equals(fingerprint)) throw new ServerRegistry.Fault("operation_conflict");
        expire(record); return true;
    }
    public synchronized Accepted accept(String supplied, String server, String tool, String fingerprint, BridgeSettings settings) throws IOException {
        return acceptRecord(supplied, server, tool, fingerprint, settings, null);
    }
    private Accepted acceptRecord(String supplied, String server, String tool, String fingerprint,
                                  BridgeSettings settings, BridgeContext context) throws IOException {
        ensureOpen(); String id = id(supplied);
        if (existing(id, fingerprint)) return new Accepted(id, false);
        long now = clock.millis();
        ObjectNode record = JSON.createObjectNode().put("operation_id", id).put("server_id", server).put("tool_name", tool)
            .put("fingerprint", fingerprint).put("state", "running").put("dispatch_stage", "accepted")
            .put("cancel_requested", false).put("created_at_ms", now).put("updated_at_ms", now)
            .put("tool_timeout_seconds", settings.toolSeconds()).put("inline_limit_bytes", settings.inlineBytes())
            .put("result_limit_bytes", settings.resultBytes()).put("retention_seconds", settings.retentionSeconds());
        if (context != null) record.set("context", JSON.valueToTree(context.view()));
        persist(record); records.put(id, record);
        return new Accepted(id, true);
    }
    public synchronized boolean existing(String supplied, String fingerprint, String legacy, BridgeContext context) throws IOException {
        ensureOpen();
        ObjectNode record = records.get(id(supplied));
        if (record == null) return false;
        if (!record.has("context") && context.project() == null) return existing(supplied, legacy);
        return existing(supplied, fingerprint);
    }
    public synchronized Accepted accept(String supplied, String server, String tool, String fingerprint,
                                        BridgeSettings settings, BridgeContext context) throws IOException {
        return acceptRecord(supplied, server, tool, fingerprint, settings, context);
    }
    public synchronized boolean dispatch(String supplied) throws IOException {
        ObjectNode record = record(supplied);
        if (!record.path("state").stringValue().equals("running") || record.path("cancel_requested").booleanValue()) return false;
        record.put("dispatch_stage", "possibly_sent").put("deadline_at_ms", clock.millis() + record.path("tool_timeout_seconds").longValue() * 1000);
        persist(record); return true;
    }
    public synchronized JsonNode cancel(String supplied) throws IOException {
        ObjectNode record = record(supplied);
        if (record.path("state").stringValue().equals("running") || record.path("state").stringValue().equals("unknown")) {
            record.put("cancel_requested", true);
            if (record.path("dispatch_stage").stringValue().equals("accepted")) {
                record.put("state", "cancelled").put("dispatch_stage", "not_sent");
            } else {
                record.put("state", "unknown"); record.set("error", error("transport", "cancellation_unconfirmed", Map.of()));
            }
            persist(record);
        }
        return view(record);
    }
    public synchronized void unknown(String supplied, String category, String code) throws IOException {
        ObjectNode record = record(supplied);
        if (!record.path("state").stringValue().equals("running")) return;
        record.put("state", "unknown"); record.set("error", error(category, code, Map.of())); persist(record);
    }
    public synchronized void failBeforeDispatch(String supplied, String category, String code, Object details) throws IOException {
        ObjectNode record = record(supplied);
        if (!record.path("dispatch_stage").stringValue().equals("accepted") || !record.path("state").stringValue().equals("running")) return;
        record.put("state", "failed").put("dispatch_stage", "not_sent")
            .put("expires_at_ms", clock.millis() + record.path("retention_seconds").longValue() * 1000);
        record.set("error", error(category, code, details)); persist(record);
    }
    public synchronized void complete(String supplied, JsonNode result, String state, ObjectNode error) throws IOException {
        ObjectNode record = record(supplied);
        if (!record.path("dispatch_stage").stringValue().equals("possibly_sent")
                || !Set.of("running", "unknown").contains(record.path("state").stringValue())) return;
        byte[] bytes = JSON.writeValueAsBytes(result);
        if (bytes.length > record.path("result_limit_bytes").intValue()) {
            record.put("state", "failed").put("result_size", bytes.length);
            record.set("error", error("result", "result_too_large", Map.of())); persist(record); return;
        }
        record.put("pending_state", state).put("result_size", bytes.length)
            .put("expires_at_ms", clock.millis() + record.path("retention_seconds").longValue() * 1000);
        record.set("pending_error", error == null ? JSON.nullNode() : error); persist(record);
        PrivateFiles.publish(resultPath(record.path("operation_id").stringValue()), bytes);
        commitResult(record);
    }
    private void commitResult(ObjectNode record) throws IOException {
        record.put("state", record.path("pending_state").stringValue());
        JsonNode error = record.get("pending_error");
        if (error != null && !error.isNull()) record.set("error", error); else record.remove("error");
        record.remove("pending_state"); record.remove("pending_error");
        record.put("result_path", resultPath(record.path("operation_id").stringValue()).toString()); persist(record);
    }
    public synchronized JsonNode get(String supplied) throws IOException { ObjectNode record = record(supplied); expire(record); return view(record); }
    public synchronized JsonNode metadata(String supplied) { return record(supplied).deepCopy(); }
    public synchronized void prune() throws IOException { ensureOpen(); for (ObjectNode record : records.values()) expire(record); }
    private void expire(ObjectNode record) throws IOException {
        if (!record.has("expires_at_ms") || record.path("expires_at_ms").longValue() > clock.millis()) return;
        if (record.has("result_path")) {
            Files.deleteIfExists(resultPath(record.path("operation_id").stringValue()));
            record.remove("result_path"); record.put("result_expired", true);
            record.set("result_error", error("result", "result_expired", Map.of())); persist(record);
        }
        if (record.path("error") instanceof ObjectNode error && error.has("details")) {
            error.remove("details"); persist(record);
        }
    }
    private JsonNode view(ObjectNode record) throws IOException {
        ObjectNode result = record.deepCopy();
        for (String internal : Set.of("fingerprint", "pending_state", "pending_error", "inline_limit_bytes", "result_limit_bytes", "retention_seconds", "tool_timeout_seconds")) result.remove(internal);
        if (record.has("result_path")) {
            Path path = resultPath(record.path("operation_id").stringValue());
            if (!Files.isRegularFile(path)) {
                result.put("result_missing", true); result.set("result_error", error("result", "result_missing", Map.of()));
            } else if (record.path("result_size").longValue() <= record.path("inline_limit_bytes").longValue()) {
                result.set("result", JSON.readTree(Files.readAllBytes(path))); result.put("truncated", false);
            } else result.put("truncated", true);
        }
        return result;
    }
    public static ObjectNode error(String category, String code, Object details) {
        var error = JSON.createObjectNode().put("category", category).put("code", code).put("message", code);
        error.set("details", JSON.valueToTree(details)); return error;
    }
    private ObjectNode record(String supplied) {
        ensureOpen(); ObjectNode record = records.get(id(supplied));
        if (record == null) throw new ServerRegistry.Fault("operation_not_found");
        return record;
    }
    private Path recordPath(String id) { return directory.resolve(id + ".record.json"); }
    private Path resultPath(String id) { return directory.resolve(id + ".result.json"); }
    private void persist(ObjectNode record) throws IOException {
        record.put("updated_at_ms", clock.millis()); PrivateFiles.publish(recordPath(record.path("operation_id").stringValue()), JSON.writeValueAsBytes(record));
    }
    private void ensureOpen() { if (closed) throw new ServerRegistry.Fault("operation_journal_closed"); }
    @Override public synchronized void close() throws IOException {
        if (closed) return;
        try {
            for (ObjectNode record : records.values()) if (record.path("state").stringValue().equals("running")) {
                record.put("state", "unknown"); record.set("error", error("transport", "service_stopped", Map.of())); persist(record);
            }
        } finally { closed = true; try { lock.release(); } finally { lockChannel.close(); } }
    }
}
