package org.workmate.mcp.runtime;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

final class HttpFixture implements AutoCloseable {
    final AtomicInteger calls = new AtomicInteger();
    final AtomicInteger discoveries = new AtomicInteger();
    final AtomicInteger active = new AtomicInteger();
    final AtomicInteger maximumActive = new AtomicInteger();
    final AtomicBoolean removeEcho = new AtomicBoolean();
    final AtomicBoolean failNext = new AtomicBoolean();
    final AtomicBoolean notifyChange = new AtomicBoolean();
    final CountDownLatch entered = new CountDownLatch(1);
    volatile CountDownLatch hold;
    volatile tools.jackson.databind.JsonNode inputSchema;
    private final HttpServer server;
    private final java.util.concurrent.ExecutorService workers = Executors.newCachedThreadPool();
    final String name;
    HttpFixture(String name) throws Exception {
        this.name = name;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(workers);
        server.createContext("/mcp", exchange -> {
            try (exchange) {
                if (!exchange.getRequestMethod().equals("POST")) { exchange.sendResponseHeaders(405, -1); return; }
                var request = FixtureProtocol.JSON.readTree(exchange.getRequestBody().readAllBytes());
                if (!request.has("id")) { exchange.sendResponseHeaders(202, -1); return; }
                String method = request.path("method").stringValue("");
                var response = (tools.jackson.databind.node.ObjectNode) FixtureProtocol.JSON.valueToTree(
                    FixtureProtocol.reply(request, "2025-11-25", List.of()));
                if (method.equals("tools/list")) {
                    discoveries.incrementAndGet();
                    boolean second = request.path("params").path("cursor").stringValue("").equals("second");
                    String toolName = removeEcho.get() || second ? "other" : "echo";
                    var tool = Map.of("name", toolName, "description", "fixture " + name,
                        "inputSchema", inputSchema != null ? inputSchema : Map.of("type", "object", "properties", Map.of(), "allOf", List.of(Map.of("type", "object"))),
                        "outputSchema", Map.of("type", "object"), "annotations", Map.of("readOnlyHint", true));
                    Object result = !second && !removeEcho.get() ? Map.of("tools", List.of(tool), "nextCursor", "second") : Map.of("tools", List.of(tool));
                    response.set("result", FixtureProtocol.JSON.valueToTree(result));
                }
                if (method.equals("tools/call")) {
                    calls.incrementAndGet();
                    int running = active.incrementAndGet(); maximumActive.accumulateAndGet(running, Math::max);
                    entered.countDown();
                    try {
                        if (hold != null && !hold.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Fixture timeout");
                        if (failNext.getAndSet(false)) return;
                    } catch (InterruptedException ex) { Thread.currentThread().interrupt(); return; }
                    finally { active.decrementAndGet(); }
                    ((tools.jackson.databind.node.ObjectNode) response.path("result").path("vendor_extension")).put("fixture", name);
                }
                boolean notification = method.equals("tools/call") && notifyChange.getAndSet(false);
                byte[] bytes = notification ? ("event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}\n\n"
                    + "event: message\ndata: " + FixtureProtocol.JSON.writeValueAsString(response) + "\n\n").getBytes(StandardCharsets.UTF_8)
                    : FixtureProtocol.JSON.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("Content-Type", notification ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
    }
    URI uri() { return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/mcp"); }
    @Override public void close() { if (hold != null) hold.countDown(); server.stop(0); workers.shutdownNow(); }
}
