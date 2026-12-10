package org.workmate.mcp.runtime;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

class OperationRunnerTest {
    @TempDir Path workspace;
    private void configure(HttpFixture fixture, int timeout) throws Exception {
        Files.write(workspace.resolve("mcp.json"), FixtureProtocol.JSON.writeValueAsBytes(Map.of("servers", Map.of("a", Map.of("url", fixture.uri().toString())))));
        ConfigurationFiles.prepare(workspace, null);
        Files.write(workspace.resolve(".workmate/mcp-bridge.json"), FixtureProtocol.JSON.writeValueAsBytes(Map.of("tool_timeout_seconds", timeout)));
    }
    @Test void concurrentRetryPollAndConflictNeverDuplicateServerEffects() throws Exception {
        var clients = Executors.newFixedThreadPool(8);
        try (var fixture = new HttpFixture("dedupe"); var registry = new ServerRegistry(workspace, workspace.resolve("mcp.json"), workspace.resolve("home"), java.util.List::of);
             var runner = new OperationRunner(registry, new OperationJournal(workspace.resolve("state")), OperationScheduler.forTests())) {
            configure(fixture, 5); fixture.hold = new CountDownLatch(1);
            String id = UUID.randomUUID().toString();
            JsonNode arguments = FixtureProtocol.JSON.readTree("{\"path\":\"D:\\\\Пример\\\\MCP\\\\_Каталог\",\"nested\":[true,null,7]}");
            var requests = new ArrayList<Callable<JsonNode>>();
            for (int i = 0; i < 32; i++) requests.add(() -> runner.start(id, "a", "echo", arguments));
            long start = System.nanoTime();
            for (var future : clients.invokeAll(requests)) assertEquals(id, future.get().path("operation_id").stringValue());
            assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(3)) < 0);
            assertTrue(fixture.entered.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < 20; i++) assertEquals("running", runner.get(id).path("state").stringValue());
            assertEquals(1, fixture.calls.get());
            assertEquals("operation_conflict", assertThrows(ServerRegistry.Fault.class,
                () -> runner.start(id, "a", "echo", FixtureProtocol.JSON.readTree("{\"changed\":true}"))).code);
            fixture.hold.countDown();
            JsonNode result = await(runner, id, "completed");
            assertEquals(arguments, result.path("result").path("structuredContent"));
            assertTrue(result.path("result").has("vendor_extension"));
            assertEquals(1, fixture.calls.get());
        } finally { clients.shutdownNow(); }
    }
    @Test void timeoutAndUnconfirmedCancellationAllowLateResult() throws Exception {
        try (var fixture = new HttpFixture("late"); var registry = new ServerRegistry(workspace, workspace.resolve("mcp.json"), workspace.resolve("home"), java.util.List::of);
             var runner = new OperationRunner(registry, new OperationJournal(workspace.resolve("state")), OperationScheduler.forTests())) {
            configure(fixture, 1); fixture.hold = new CountDownLatch(1);
            String id = UUID.randomUUID().toString();
            runner.start(id, "a", "echo", FixtureProtocol.JSON.readTree("{}"));
            assertTrue(fixture.entered.await(5, TimeUnit.SECONDS));
            await(runner, id, "unknown");
            assertEquals("unknown", runner.cancel(id).path("state").stringValue());
            assertTrue(runner.get(id).path("cancel_requested").booleanValue());
            fixture.hold.countDown();
            await(runner, id, "completed");
            assertEquals(1, fixture.calls.get());
        }
    }
    @Test void crashAfterDispatchRecoversUnknownWithoutReadmission() throws Exception {
        String id = UUID.randomUUID().toString();
        Path state = workspace.resolve("state");
        String java = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
        var process = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), JournalCrashFixtureMain.class.getName(), state.toString(), id)
            .redirectErrorStream(true).start();
        assertTrue(process.waitFor(10, TimeUnit.SECONDS)); assertEquals(0, process.exitValue());
        try (var journal = new OperationJournal(state)) {
            assertEquals("unknown", journal.get(id).path("state").stringValue());
            assertFalse(journal.accept(id, "a", "echo", "1".repeat(64), new BridgeSettings(5, 1, 1024, 8192, 60, Map.of())).created());
        }
    }
    static JsonNode await(OperationRunner runner, String id, String state) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        JsonNode result;
        do {
            result = runner.get(id);
            if (result.path("state").stringValue().equals(state)) return result;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        fail("Expected " + state + " but received " + result); return result;
    }
}
