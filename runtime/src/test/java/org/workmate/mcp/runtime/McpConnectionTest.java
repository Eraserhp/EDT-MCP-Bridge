package org.workmate.mcp.runtime;

import static org.junit.jupiter.api.Assertions.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class McpConnectionTest {
    @TempDir Path workspace;
    @Test void streamableHttpMatrixPreservesSessionAndSseResult() throws Exception {
        for (String version : List.of("2025-11-25", "2025-06-18", "2026-07-28")) for (boolean sse : new boolean[]{false, true}) {
            AtomicInteger calls = new AtomicInteger();
            AtomicInteger upgrades = new AtomicInteger();
            AtomicInteger sessions = new AtomicInteger();
            var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.createContext("/mcp", exchange -> {
                try (exchange) {
                    if (exchange.getRequestHeaders().containsKey("Upgrade")) upgrades.incrementAndGet();
                    if (!exchange.getRequestMethod().equals("POST")) { exchange.sendResponseHeaders(405, -1); return; }
                    var request = FixtureProtocol.JSON.readTree(exchange.getRequestBody().readAllBytes());
                    if ("fixture-session".equals(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"))
                            && version.equals(exchange.getRequestHeaders().getFirst("MCP-Protocol-Version"))) sessions.incrementAndGet();
                    if (!request.has("id")) { exchange.sendResponseHeaders(202, -1); return; }
                    String method = request.path("method").stringValue();
                    if (method.equals("initialize")) {
                        assertEquals("2025-11-25", request.path("params").path("protocolVersion").stringValue());
                        exchange.getResponseHeaders().set("Mcp-Session-Id", "fixture-session");
                    }
                    if (method.equals("tools/call")) calls.incrementAndGet();
                    String reply = FixtureProtocol.JSON.writeValueAsString(FixtureProtocol.reply(request, version, List.of()));
                    boolean streamed = sse && method.equals("tools/call");
                    if (streamed) reply = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"progressToken\":\"fixture\",\"progress\":1}}\n\n"
                        + "event: message\ndata: " + reply + "\n\n";
                    byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", streamed ? "text/event-stream" : "application/json");
                    exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes);
                }
            });
            http.start();
            var server = new ServerConfig.Server("fixture", "http", null, List.of(), null, Map.of(),
                URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/mcp"), Map.of());
            try (McpConnection connection = new McpConnection(server)) {
                if (version.equals("2026-07-28")) {
                    var error = assertThrows(IllegalStateException.class, connection::initialize);
                    assertEquals("unsupported_protocol_version", error.getMessage());
                    assertEquals(0, calls.get());
                    continue;
                }
                assertEquals(version, connection.initialize());
                assertEquals("echo", connection.listTools(null).path("tools").get(0).path("name").stringValue());
                var arguments = Map.<String, Object>of("path", "D:\\Пример\\MCP\\_Каталог\\с пробелами", "nested", List.of(true, 7));
                var result = connection.call("echo", arguments, Duration.ofSeconds(5));
                assertEquals(FixtureProtocol.JSON.valueToTree(arguments), result.path("structuredContent"));
                assertTrue(result.has("vendor_extension"));
                assertEquals(1, calls.get());
                assertEquals(0, upgrades.get(), "Preserve SDK HTTP/1.1 default; h2c breaks the tested FastMCP server");
                assertTrue(sessions.get() >= 2);
            } finally { http.stop(0); }
        }
    }
    @Test void stdioMatrixPreservesProcessArgumentsCwdAndRedactsStderr() throws Exception {
        for (String version : List.of("2025-11-25", "2025-06-18", "2026-07-28")) {
            String literal = "D:\\Пример\\MCP\\_Каталог\\с пробелами";
            Path cwd = Files.createDirectories(workspace.resolve("каталог с пробелами"));
            String command = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
            // The Windows Java launcher decodes argv using the native code page.
            Charset nativeCharset = Charset.forName(System.getProperty("native.encoding"));
            String processArgument = nativeCharset.newEncoder().canEncode(literal)
                ? literal : "MCP\\_directory\\with spaces";
            var args = List.of("-cp", System.getProperty("java.class.path"), StdioFixtureMain.class.getName(), version, processArgument);
            var server = new ServerConfig.Server("fixture", "stdio", command, args, cwd,
                Map.of("TEST_SECRET", "fixture-secret-123"), null, Map.of());
            long pid;
            try (McpConnection connection = new McpConnection(server)) {
                if (version.equals("2026-07-28")) {
                    var error = assertThrows(IllegalStateException.class, connection::initialize);
                    assertEquals("unsupported_protocol_version", error.getMessage());
                    continue;
                }
                assertEquals(version, connection.initialize());
                connection.listTools(null);
                var first = connection.call("echo", Map.of("path", literal), Duration.ofSeconds(5));
                var second = connection.call("echo", Map.of("path", literal), Duration.ofSeconds(5));
                pid = first.path("vendor_extension").path("pid").longValue();
                assertEquals(pid, second.path("vendor_extension").path("pid").longValue());
                assertEquals(processArgument, first.path("vendor_extension").path("argv").get(0).stringValue());
                assertEquals(literal, first.path("structuredContent").path("path").stringValue());
                assertEquals(cwd.toString(), first.path("vendor_extension").path("cwd").stringValue());
                assertTrue(ProcessHandle.of(pid).orElseThrow().isAlive());
                assertTrue(connection.diagnostics().stream().anyMatch(s -> s.contains("[REDACTED]")));
                assertTrue(connection.diagnostics().stream().noneMatch(s -> s.contains("fixture-secret-123")));
                var interactive = assertThrows(IllegalStateException.class,
                    () -> connection.call("echo", Map.of("interactive", true), Duration.ofSeconds(5)));
                assertEquals("unsupported_client_capability", interactive.getMessage());
            }
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
        }
    }
    @Test void rejectsUntrustedTlsCertificate() throws Exception {
        Path storePath = workspace.resolve("fixture.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool.exe").toString();
        var process = new ProcessBuilder(keytool, "-genkeypair", "-alias", "fixture", "-keyalg", "RSA",
            "-storetype", "PKCS12", "-keystore", storePath.toString(), "-dname", "CN=localhost",
            "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-validity", "1", "-storepass", "fixture-password",
            "-keypass", "fixture-password", "-noprompt").redirectErrorStream(true).start();
        assertTrue(process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
        var store = java.security.KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(storePath)) { store.load(in, "fixture-password".toCharArray()); }
        var keys = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "fixture-password".toCharArray());
        var ssl = javax.net.ssl.SSLContext.getInstance("TLS");
        ssl.init(keys.getKeyManagers(), null, null);
        var http = com.sun.net.httpserver.HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.setHttpsConfigurator(new com.sun.net.httpserver.HttpsConfigurator(ssl));
        AtomicInteger requests = new AtomicInteger();
        http.createContext("/mcp", exchange -> { requests.incrementAndGet(); exchange.close(); });
        http.start();
        var server = new ServerConfig.Server("untrusted", "http", null, List.of(), null, Map.of(),
            URI.create("https://127.0.0.1:" + http.getAddress().getPort() + "/mcp"), Map.of());
        try (var connection = new McpConnection(server)) {
            assertThrows(RuntimeException.class, connection::initialize);
            assertEquals(0, requests.get());
        } finally { http.stop(0); }
    }
}
