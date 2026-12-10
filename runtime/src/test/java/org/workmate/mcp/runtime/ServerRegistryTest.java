package org.workmate.mcp.runtime;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServerRegistryTest {
    @TempDir Path workspace;
    void configure(HttpFixture a, HttpFixture b) throws Exception {
        Files.write(workspace.resolve("mcp.json"), FixtureProtocol.JSON.writeValueAsBytes(Map.of("mcpServers", Map.of(
            "a", Map.of("url", a.uri().toString()), "b", Map.of("url", b.uri().toString())))));
    }
    @Test void paginationSchemasPermissionsRefreshAndNamesRemainDistinct() throws Exception {
        try (var a = new HttpFixture("a"); var b = new HttpFixture("b"); var registry = new ServerRegistry(workspace, workspace.resolve("mcp.json"), workspace.resolve("home"), java.util.List::of)) {
            configure(a, b);
            assertEquals(2, registry.servers().size());
            var first = registry.tools("a", false);
            assertEquals("a", first.get("server_id"));
            assertEquals(2, ((List<?>) first.get("tools")).size());
            assertEquals(2, a.discoveries.get());
            assertEquals("b", registry.tools("b", false).get("server_id"));
            var tool = registry.tool(registry.snapshot(), "a", "echo");
            assertTrue(tool.path("inputSchema").has("allOf"));
            assertTrue(tool.has("annotations")); assertTrue(tool.has("outputSchema"));
            registry.tools("a", false); assertEquals(2, a.discoveries.get());
            a.removeEcho.set(true);
            a.notifyChange.set(true);
            registry.call(registry.snapshot(), "a", "echo", Map.of());
            assertEquals(1, ((List<?>) registry.tools("a", false).get("tools")).size());
            assertEquals(1, ((List<?>) registry.tools("a", true).get("tools")).size());
            assertEquals("tool_not_found", assertThrows(ServerRegistry.Fault.class,
                () -> registry.tool(registry.snapshot(), "a", "echo")).code);
            var settings = workspace.resolve(".workmate/mcp-bridge.json");
            Files.write(settings, FixtureProtocol.JSON.writeValueAsBytes(Map.of("allowed_tools", Map.of("b", List.of("other")))));
            assertEquals(1, ((List<?>) registry.tools("b", false).get("tools")).size());
            assertEquals(2, b.discoveries.get());
            assertEquals("tool_not_allowed", assertThrows(ServerRegistry.Fault.class,
                () -> registry.tool(registry.snapshot(), "b", "echo")).code);
            assertEquals(0, b.calls.get());
        }
    }
    @Test void isolatedFailureDoesNotReplayAndReconnectsForNewWork() throws Exception {
        try (var a = new HttpFixture("a"); var b = new HttpFixture("b"); var registry = new ServerRegistry(workspace, workspace.resolve("mcp.json"), workspace.resolve("home"), java.util.List::of)) {
            configure(a, b);
            a.failNext.set(true);
            assertThrows(RuntimeException.class, () -> registry.call(registry.snapshot(), "a", "echo", Map.of()));
            assertEquals(1, a.calls.get());
            assertEquals("b", registry.call(registry.snapshot(), "b", "echo", Map.of()).path("vendor_extension").path("fixture").stringValue());
            assertEquals("a", registry.call(registry.snapshot(), "a", "echo", Map.of()).path("vendor_extension").path("fixture").stringValue());
            assertEquals(2, a.calls.get());
        }
    }
    @Test void activeWorkKeepsConnectionWhileNewSettingsApplyAndInvalidJsonBlocksNewWork() throws Exception {
        var executor = Executors.newFixedThreadPool(3);
        try (var a = new HttpFixture("a"); var b = new HttpFixture("b"); var registry = new ServerRegistry(workspace, workspace.resolve("mcp.json"), workspace.resolve("home"), java.util.List::of)) {
            configure(a, b); a.hold = new CountDownLatch(1);
            var original = registry.snapshot();
            var active = executor.submit(() -> registry.call(original, "a", "echo", Map.of()));
            assertTrue(a.entered.await(5, TimeUnit.SECONDS));
            Files.write(workspace.resolve("mcp.json"), FixtureProtocol.JSON.writeValueAsBytes(Map.of("servers", Map.of("a", Map.of("url", b.uri().toString())))));
            var updated = registry.snapshot();
            var queued = executor.submit(() -> registry.call(updated, "a", "echo", Map.of()));
            // A different server lane remains usable while server a is active.
            assertEquals("b", registry.call(original, "b", "echo", Map.of()).path("vendor_extension").path("fixture").stringValue());
            Files.writeString(workspace.resolve("mcp.json"), "invalid");
            assertEquals("invalid_configuration", assertThrows(ServerRegistry.Fault.class, registry::snapshot).code);
            assertFalse(active.isDone());
            assertFalse(queued.isDone()); assertEquals(1, b.calls.get());
            a.hold.countDown();
            assertEquals("a", active.get(5, TimeUnit.SECONDS).path("vendor_extension").path("fixture").stringValue());
            assertEquals("b", queued.get(5, TimeUnit.SECONDS).path("vendor_extension").path("fixture").stringValue());
            assertEquals(1, a.maximumActive.get());
        } finally { executor.shutdownNow(); }
    }
    @Test void stdioCrashIsIsolatedAndNewRequestCreatesNewProcess() throws Exception {
        long newPid;
        try (var http = new HttpFixture("http"); var registry = new ServerRegistry(workspace, workspace.resolve("mcp.json"), workspace.resolve("home"), java.util.List::of)) {
            String command = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
            Files.write(workspace.resolve("mcp.json"), FixtureProtocol.JSON.writeValueAsBytes(Map.of("servers", Map.of(
                "stdio", Map.of("command", command, "args", List.of("-cp", System.getProperty("java.class.path"), StdioFixtureMain.class.getName(), "2025-11-25")),
                "http", Map.of("url", http.uri().toString())))));
            ConfigurationFiles.prepare(workspace, null);
            Files.write(workspace.resolve(".workmate/mcp-bridge.json"), FixtureProtocol.JSON.writeValueAsBytes(Map.of("tool_timeout_seconds", 3)));
            var snapshot = registry.snapshot();
            long oldPid = registry.call(snapshot, "stdio", "echo", Map.of()).path("vendor_extension").path("pid").longValue();
            assertThrows(RuntimeException.class, () -> registry.call(snapshot, "stdio", "echo", Map.of("crash", true)));
            assertFalse(ProcessHandle.of(oldPid).map(ProcessHandle::isAlive).orElse(false));
            assertEquals("http", registry.call(snapshot, "http", "echo", Map.of()).path("vendor_extension").path("fixture").stringValue());
            newPid = registry.call(snapshot, "stdio", "echo", Map.of()).path("vendor_extension").path("pid").longValue();
            assertNotEquals(oldPid, newPid);
        }
        assertFalse(ProcessHandle.of(newPid).map(ProcessHandle::isAlive).orElse(false));
    }
    @Test void invalidArgumentsUnknownNamesAndUnsupportedSchemasNeverDispatch() throws Exception {
        try (var fixture = new HttpFixture("guard"); var registry = new ServerRegistry(workspace, workspace.resolve("mcp.json"), workspace.resolve("home"), java.util.List::of)) {
            configure(fixture, fixture);
            fixture.inputSchema = FixtureProtocol.JSON.readTree("{\"type\":\"object\",\"required\":[\"n\"],\"properties\":{\"n\":{\"type\":\"integer\"},\"d\":{\"default\":9}}}");
            for (var bad : List.of(Map.<String, Object>of(), Map.<String, Object>of("n", "1"))) {
                assertEquals("invalid_arguments", assertThrows(ArgumentsValidator.Invalid.class,
                    () -> registry.call(registry.snapshot(), "a", "echo", bad)).code);
            }
            assertEquals("tool_not_found", assertThrows(ServerRegistry.Fault.class,
                () -> registry.call(registry.snapshot(), "a", "missing", Map.of("n", 1))).code);
            assertEquals(0, fixture.calls.get());
            var result = registry.call(registry.snapshot(), "a", "echo", Map.of("n", 1));
            assertFalse(result.path("structuredContent").has("d"));
            assertEquals(1, fixture.calls.get());
            fixture.inputSchema = FixtureProtocol.JSON.readTree("{\"$ref\":\"http://127.0.0.1:9/schema\"}");
            registry.tools("a", true);
            assertEquals("unsupported_schema", assertThrows(ArgumentsValidator.Invalid.class,
                () -> registry.call(registry.snapshot(), "a", "echo", Map.of("n", 1))).code);
            assertEquals(1, fixture.calls.get());
        }
    }
}
