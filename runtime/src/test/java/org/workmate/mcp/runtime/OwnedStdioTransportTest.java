package org.workmate.mcp.runtime;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

class OwnedStdioTransportTest {
    @TempDir Path workspace;
    private ServerConfig.Server server(String... extra) {
        var args = new ArrayList<>(List.of("-cp", System.getProperty("java.class.path"), StdioFixtureMain.class.getName(), "2025-11-25"));
        args.addAll(List.of(extra));
        return new ServerConfig.Server("stdio", "stdio", Path.of(System.getProperty("java.home"), "bin", "java.exe").toString(),
            args, workspace, Map.of(), null, Map.of());
    }
    private void configure(HttpFixture other) throws Exception {
        var stdio = server();
        Files.write(workspace.resolve("mcp.json"), FixtureProtocol.JSON.writeValueAsBytes(Map.of("servers", Map.of(
            "stdio", Map.of("command", stdio.command(), "args", stdio.args(), "env", Map.of("COUNTER_FILE", workspace.resolve("counter").toString())),
            "http", Map.of("url", other.uri().toString())))));
        ConfigurationFiles.prepare(workspace, null);
        Files.write(workspace.resolve(".workmate/mcp-bridge.json"), FixtureProtocol.JSON.writeValueAsBytes(Map.of(
            "tool_timeout_seconds", 3, "inline_limit_bytes", 1024, "result_limit_bytes", 4096)));
    }
    @Test void terminalFailuresReleaseLaneReconnectAndNeverReplayAcceptedUuid() throws Exception {
        try (var other = new HttpFixture("independent"); var registry = new ServerRegistry(workspace, workspace.resolve("mcp.json"), workspace.resolve("home"), java.util.List::of);
             var runner = new OperationRunner(registry, new OperationJournal(workspace.resolve("state")), OperationScheduler.forTests())) {
            configure(other);
            for (String scenario : List.of("large", "crash", "eof", "invalid_utf8", "invalid_json", "truncated", "multibyte")) {
                Map<String, Object> values = switch (scenario) {
                    case "large", "crash", "multibyte" -> Map.of(scenario, true);
                    default -> Map.of("stream_mode", scenario);
                };
                JsonNode arguments = FixtureProtocol.JSON.valueToTree(values);
                String id = UUID.randomUUID().toString();
                runner.start(id, "stdio", "echo", arguments);
                JsonNode result = OperationRunnerTest.await(runner, id, "unknown");
                String code = result.path("error").path("code").stringValue();
                assertNotEquals("tool_timeout", code, scenario);
                if (scenario.equals("large") || scenario.equals("multibyte")) assertEquals("result_too_large", code);
                assertEquals(result, runner.start(id, "stdio", "echo", arguments));
                String independent = UUID.randomUUID().toString();
                runner.start(independent, "http", "echo", FixtureProtocol.JSON.readTree("{}"));
                OperationRunnerTest.await(runner, independent, "completed");
                String next = UUID.randomUUID().toString();
                runner.start(next, "stdio", "echo", FixtureProtocol.JSON.readTree("{}"));
                OperationRunnerTest.await(runner, next, "completed");
            }
            assertEquals(14, Files.readAllLines(workspace.resolve("counter")).size());
        }
    }
    @Test void fragmentedUtf8MultipleMessagesAndFinalResponseBeforeExitArePreserved() throws Exception {
        for (int i = 0; i < 8; i++) try (var connection = new McpConnection(server())) {
            var args = Map.<String, Object>of("fragmented", true, "text", "Кириллица 😀", "reply_then_exit", true);
            var result = connection.call("echo", args, Duration.ofSeconds(5));
            assertEquals(FixtureProtocol.JSON.valueToTree(args), result.path("structuredContent"));
        }
    }
    @Test void blockedWriteDoesNotPreventBoundedShutdown() throws Exception {
        var json = io.modelcontextprotocol.json.McpJsonDefaults.getMapper();
        var received = new CountDownLatch(1);
        try (var transport = new TestTransport(server("--blocked-input"), json, 4096)) {
            transport.value.connect(message -> message.doOnNext(ignored -> received.countDown())).block();
            assertTrue(received.await(3, TimeUnit.SECONDS));
            long start = System.nanoTime();
            var write = transport.value.sendMessage(new io.modelcontextprotocol.spec.McpSchema.JSONRPCNotification("2.0", "notifications/test", Map.of("data", "x".repeat(2 * 1024 * 1024)))).subscribe(ignored -> { }, ignored -> { });
            transport.value.closeGracefully().block(Duration.ofSeconds(4));
            assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(4)) < 0);
            write.dispose();
        }
    }
    @Test void byteBoundaryIsInclusive() throws Exception {
        for (int limit : new int[]{4096, 4095}) {
            var received = new CountDownLatch(1);
            try (var transport = new TestTransport(server("--frame", "4096"), io.modelcontextprotocol.json.McpJsonDefaults.getMapper(), limit)) {
                transport.value.connect(message -> message.doOnNext(ignored -> received.countDown())).block();
                if (limit == 4096) assertTrue(received.await(3, TimeUnit.SECONDS));
                else {
                    var failure = (OwnedStdioTransport.Failure) transport.value.failure().block(Duration.ofSeconds(3));
                    assertEquals("result_too_large", failure.code); assertEquals(1, received.getCount());
                }
            }
        }
    }
    private static class TestTransport implements AutoCloseable {
        final OwnedStdioTransport value;
        TestTransport(ServerConfig.Server server, io.modelcontextprotocol.json.McpJsonMapper json, int maximum) {
            value = new OwnedStdioTransport(server, json, maximum, ignored -> { });
        }
        public void close() { value.closeGracefully().block(Duration.ofSeconds(4)); }
    }
    @Test void closesOwnedDescendantAndStdioCanConfirmLateResult() throws Exception {
        long childPid, parentPid;
        try (var connection = new McpConnection(server())) {
            var result = connection.call("echo", Map.of("spawn_child", true), Duration.ofSeconds(5));
            childPid = result.path("vendor_extension").path("child_pid").longValue();
            parentPid = result.path("vendor_extension").path("pid").longValue();
            assertTrue(ProcessHandle.of(childPid).orElseThrow().isAlive());
        }
        assertFalse(ProcessHandle.of(parentPid).map(ProcessHandle::isAlive).orElse(false));
        assertFalse(ProcessHandle.of(childPid).map(ProcessHandle::isAlive).orElse(false));
        try (var other = new HttpFixture("unused"); var registry = new ServerRegistry(workspace, workspace.resolve("mcp.json"), workspace.resolve("home"), java.util.List::of);
             var runner = new OperationRunner(registry, new OperationJournal(workspace.resolve("state")), OperationScheduler.forTests())) {
            configure(other);
            Files.write(workspace.resolve(".workmate/mcp-bridge.json"), FixtureProtocol.JSON.writeValueAsBytes(Map.of("tool_timeout_seconds", 1)));
            String id = UUID.randomUUID().toString();
            runner.start(id, "stdio", "echo", FixtureProtocol.JSON.valueToTree(Map.of("delay_ms", 1800)));
            OperationRunnerTest.await(runner, id, "unknown"); runner.cancel(id);
            OperationRunnerTest.await(runner, id, "completed");
            assertEquals(1, Files.readAllLines(workspace.resolve("counter")).size());
        }
    }
    @Test void failureBeforeDispatchIsTransportAndDoesNotClaimSent() throws Exception {
        Files.write(workspace.resolve("mcp.json"), FixtureProtocol.JSON.writeValueAsBytes(Map.of("servers", Map.of("broken", Map.of("command", workspace.resolve("absent.exe").toString())))));
        ConfigurationFiles.prepare(workspace, null);
        try (var registry = new ServerRegistry(workspace, workspace.resolve("mcp.json"), workspace.resolve("home"), java.util.List::of);
             var runner = new OperationRunner(registry, new OperationJournal(workspace.resolve("state")), OperationScheduler.forTests())) {
            String id = UUID.randomUUID().toString(); runner.start(id, "broken", "echo", FixtureProtocol.JSON.readTree("{}"));
            var result = OperationRunnerTest.await(runner, id, "failed");
            assertEquals("transport", result.path("error").path("category").stringValue());
            assertEquals("not_sent", result.path("dispatch_stage").stringValue());
        }
    }
    @Test void rpcErrorToolErrorAndFileResultRemainDistinct() throws Exception {
        try (var other = new HttpFixture("unused"); var registry = new ServerRegistry(workspace, workspace.resolve("mcp.json"), workspace.resolve("home"), java.util.List::of);
             var runner = new OperationRunner(registry, new OperationJournal(workspace.resolve("state")), OperationScheduler.forTests())) {
            configure(other);
            String rpc = UUID.randomUUID().toString();
            runner.start(rpc, "stdio", "echo", FixtureProtocol.JSON.valueToTree(Map.of("rpc_error", true)));
            var rpcResult = OperationRunnerTest.await(runner, rpc, "failed");
            assertEquals("json_rpc", rpcResult.path("error").path("category").stringValue());
            assertEquals("preserved", rpcResult.path("result").path("error").path("data").path("detail").stringValue());
            String tool = UUID.randomUUID().toString();
            runner.start(tool, "stdio", "echo", FixtureProtocol.JSON.valueToTree(Map.of("tool_error", true)));
            var toolResult = OperationRunnerTest.await(runner, tool, "failed");
            assertEquals("tool", toolResult.path("error").path("category").stringValue());
            assertTrue(toolResult.path("result").path("isError").booleanValue());
            assertTrue(toolResult.path("result").has("vendor_extension"));
            String mixed = UUID.randomUUID().toString();
            runner.start(mixed, "stdio", "echo", FixtureProtocol.JSON.valueToTree(Map.of("multimodal", true)));
            var mixedResult = OperationRunnerTest.await(runner, mixed, "completed").path("result");
            assertEquals("image", mixedResult.path("content").get(1).path("type").stringValue());
            assertTrue(mixedResult.has("structuredContent")); assertTrue(mixedResult.has("vendor_extension"));
        }
    }
}
