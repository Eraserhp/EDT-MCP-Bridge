package org.workmate.mcp.runtime;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/** Owns stdio I/O only. MCP messages and sessions remain the official SDK's responsibility. */
final class OwnedStdioTransport implements McpClientTransport {
    static final class Failure extends RuntimeException {
        final String code;
        Failure(String code) { super(code); this.code = code; }
    }
    private final ServerConfig.Server server;
    private final McpJsonMapper json;
    private final int maximum;
    private final Consumer<String> stderr;
    private final Sinks.One<Throwable> terminal = Sinks.one();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final AtomicBoolean cleaning = new AtomicBoolean();
    private final CountDownLatch cleaned = new CountDownLatch(1);
    private final CountDownLatch stdoutDone = new CountDownLatch(1);
    private final ExecutorService readers = Executors.newFixedThreadPool(2, OwnedStdioTransport::thread);
    private final ExecutorService writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(32), OwnedStdioTransport::thread, new ThreadPoolExecutor.AbortPolicy());
    private final reactor.core.scheduler.Scheduler writes = Schedulers.fromExecutorService(writer);
    private volatile Process process;
    private volatile Consumer<Throwable> exceptions = ignored -> { };

    OwnedStdioTransport(ServerConfig.Server server, McpJsonMapper json, int maximum, Consumer<String> stderr) {
        this.server = server; this.json = json; this.maximum = maximum; this.stderr = stderr;
    }
    private static Thread thread(Runnable work) {
        Thread thread = new Thread(work, "workmate-mcp-stdio"); thread.setDaemon(true); return thread;
    }
    Mono<Throwable> failure() { return terminal.asMono(); }
    @Override public Mono<Void> connect(Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler) {
        return Mono.fromRunnable(() -> {
            if (!started.compareAndSet(false, true) || stopped.get()) throw new Failure("stdio_closed");
            try {
                var command = new java.util.ArrayList<String>(); command.add(server.command()); command.addAll(server.args());
                var builder = new ProcessBuilder(command).directory(server.cwd().toFile());
                builder.environment().putAll(server.env());
                synchronized (this) {
                    if (stopped.get()) throw new Failure("stdio_closed");
                    process = builder.start();
                }
                readers.execute(() -> readStdout(handler));
                readers.execute(this::readStderr);
                process.onExit().thenRun(() -> thread(() -> {
                    try { stdoutDone.await(1, TimeUnit.SECONDS); }
                    catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                    fail("stdio_process_exited");
                }).start());
            } catch (IOException | RejectedExecutionException ex) { fail("stdio_start_failed"); throw new Failure("stdio_start_failed"); }
        });
    }
    private void readStdout(Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler) {
        try {
            var line = new ByteArrayOutputStream(Math.min(maximum, 8192));
            byte[] chunk = new byte[8192];
            int count;
            while ((count = process.getInputStream().read(chunk)) != -1) {
                for (int i = 0; i < count; i++) {
                    if (chunk[i] == '\n') {
                        byte[] bytes = line.toByteArray(); line.reset();
                        String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
                        if (text.endsWith("\r")) text = text.substring(0, text.length() - 1);
                        McpSchema.JSONRPCMessage message;
                        try { message = McpSchema.deserializeJsonRpcMessage(json, text); }
                        catch (Exception ex) { throw new Failure("stdio_invalid_message"); }
                        handler.apply(Mono.just(message)).block(Duration.ofSeconds(10));
                    } else {
                        if (line.size() >= maximum && !(line.size() == maximum && chunk[i] == '\r')) throw new Failure("result_too_large");
                        line.write(chunk[i]);
                    }
                }
            }
            fail(line.size() == 0 ? "stdio_eof" : "stdio_truncated_message");
        } catch (java.nio.charset.CharacterCodingException ex) { fail("stdio_invalid_utf8"); }
        catch (Failure ex) { fail(ex.code); }
        catch (Exception ex) { fail("stdio_read_failed"); }
        finally { stdoutDone.countDown(); }
    }
    private void readStderr() {
        // Bound before decoding, and keep draining even for an unterminated diagnostic line.
        try {
            var line = new ByteArrayOutputStream(8192); boolean truncated = false; int value;
            while ((value = process.getErrorStream().read()) != -1) {
                if (value == '\n') {
                    stderr.accept(line.toString(StandardCharsets.UTF_8) + (truncated ? " [truncated]" : ""));
                    line.reset(); truncated = false;
                } else if (line.size() < 65536) line.write(value); else truncated = true;
            }
            if (line.size() > 0) stderr.accept(line.toString(StandardCharsets.UTF_8));
        } catch (IOException ignored) { }
    }
    private void fail(String code) {
        var failure = new Failure(code);
        if (terminal.tryEmitValue(failure).isSuccess()) {
            try { exceptions.accept(failure); } catch (RuntimeException ignored) { }
            stopped.set(true);
            thread(this::cleanup).start();
        }
    }
    @Override public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
        return Mono.fromRunnable(() -> {
            if (stopped.get() || process == null) throw new Failure("stdio_closed");
            try {
                byte[] bytes = json.writeValueAsBytes(message);
                process.getOutputStream().write(bytes); process.getOutputStream().write('\n'); process.getOutputStream().flush();
            } catch (IOException ex) { fail("stdio_write_failed"); throw new Failure("stdio_write_failed"); }
        }).subscribeOn(writes).then();
    }
    private void cleanup() {
        if (!cleaning.compareAndSet(false, true)) return;
        try {
            Process child;
            synchronized (this) { child = process; }
            if (child != null) {
                List<ProcessHandle> descendants = child.descendants().toList();
                // stdin may be blocked in a write. Termination runs independently of the writer.
                thread(() -> { try { child.getOutputStream().close(); } catch (IOException ignored) { } }).start();
                try { child.waitFor(300, TimeUnit.MILLISECONDS); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                descendants.forEach(handle -> { if (handle.isAlive()) handle.destroy(); });
                if (child.isAlive()) child.destroy();
                try { child.waitFor(700, TimeUnit.MILLISECONDS); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                descendants.forEach(handle -> { if (handle.isAlive()) handle.destroyForcibly(); });
                if (child.isAlive()) child.destroyForcibly();
                try { child.waitFor(1, TimeUnit.SECONDS); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                try { child.getInputStream().close(); child.getErrorStream().close(); } catch (IOException ignored) { }
            }
        } finally { readers.shutdownNow(); writes.dispose(); writer.shutdownNow(); cleaned.countDown(); }
    }
    @Override public Mono<Void> closeGracefully() {
        return Mono.fromRunnable(() -> {
            fail("stdio_closed"); cleanup();
            try { if (!cleaned.await(3, TimeUnit.SECONDS)) throw new Failure("stdio_cleanup_timeout"); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
        });
    }
    @Override public <T> T unmarshalFrom(Object value, TypeRef<T> type) { return json.convertValue(value, type); }
    @Override public void setExceptionHandler(Consumer<Throwable> handler) { exceptions = handler; }
    @Override public List<String> protocolVersions() { return McpConnection.VERSIONS; }
}
