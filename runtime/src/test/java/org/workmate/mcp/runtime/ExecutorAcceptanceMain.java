package org.workmate.mcp.runtime;

import java.nio.charset.Charset;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Real native executor CLI evidence. Its stdout is not a Naparnik chat return_value. */
public class ExecutorAcceptanceMain {
    private static Path workspace, script, executable;
    public static void main(String[] args) throws Exception {
        script = Path.of(args[0]).toAbsolutePath();
        executable = Path.of(System.getProperty("user.home"), ".workmate", "Executor", "bin", "executor-x.exe");
        workspace = Files.createTempDirectory("workmate-executor-кириллица с пробелами-").toRealPath();
        Path state = workspace.resolve(".metadata/.plugins/org.workmate.mcp.bridge");
        require(run("", List.of()).contains("methods="), "help");
        require(run("Health", List.of()).contains("workspace_context_required"), "unbound directory without plugin");
        Files.createDirectories(state);
        Files.write(state.resolve("startup.json"), FixtureProtocol.JSON.writeValueAsBytes(Map.of("state", "starting", "started_at_ms", System.currentTimeMillis())));
        require(run("Health", List.of()).contains("bridge_starting"), "starting");
        Files.write(state.resolve("startup.json"), FixtureProtocol.JSON.writeValueAsBytes(Map.of("state", "failed", "started_at_ms", System.currentTimeMillis())));
        require(run("Health", List.of()).contains("bridge_start_failed"), "failed startup");
        try (var fixture = new HttpFixture("executor")) {
            String javaExecutable = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
            Files.write(workspace.resolve("mcp.json"), FixtureProtocol.JSON.writeValueAsBytes(Map.of("servers", Map.of(
                "http", Map.of("url", fixture.uri().toString()), "stdio", Map.of("command", javaExecutable,
                    "args", List.of("-cp", System.getProperty("java.class.path"), StdioFixtureMain.class.getName(), "2025-11-25"))))));
            ConfigurationFiles.prepare(workspace, null);
            Files.write(workspace.resolve(".workmate/mcp-bridge.json"), FixtureProtocol.JSON.writeValueAsBytes(Map.of("inline_limit_bytes", 1024, "tool_timeout_seconds", 2)));
            byte[] descriptor;
            try (var service = new LocalService(workspace, state,workspace.resolve("mcp.json"))) {
                descriptor = Files.readAllBytes(state.resolve("connection.json"));
                String health = run("Health", List.of()); require(health.contains("ready=true"), "ready health: " + health);
                require(run("Servers", List.of()).contains("server_id=http"), "server list");
                require(run("Inspect", List.of("stdio")).contains("2025-11-25"), "stdio inspection");
                require(run("Tools", List.of("http")).contains("name=echo"), "discovery");
                require(run("Describe", List.of("http", "echo")).contains("inputSchema="), "schema");
                String id = run("NewId", List.of()).trim(); UUID.fromString(id);
                String literal = "D:\\Пример\\MCP\\_Каталог\\с пробелами";
                var values = Map.of("path", literal, "nested", Arrays.asList(true, null, 7), "decimal", new java.math.BigDecimal("1.2345678901234567890123456789"));
                String arguments = FixtureProtocol.JSON.writeValueAsString(values);
                Path file = workspace.resolve("arguments.json"); Files.writeString(file, arguments);
                fixture.hold = new CountDownLatch(1);
                String start = run("StartFile", List.of(id, "http", "echo", file.getFileName().toString()));
                require(start.contains("state=running"), "finite admission");
                require(fixture.entered.await(3, TimeUnit.SECONDS), "dispatch");
                require(run("Get", List.of(id)).contains("state=running"), "poll");
                require(run("Cancel", List.of(id)).contains("state=unknown"), "unconfirmed cancellation");
                require(run("StartFile", List.of(id, "http", "echo", file.getFileName().toString())).contains("operation_id=" + id), "same UUID retry");
                fixture.hold.countDown(); fixture.hold = null;
                await(id, "completed"); require(fixture.calls.get() == 1, "at most one remote call");
                var stored = resultFile(state, id);
                require(stored.path("structuredContent").equals(FixtureProtocol.JSON.valueToTree(values)), "literal JSON including decimal");
                String stdio = UUID.randomUUID().toString();
                require(run("Start", List.of(stdio, "stdio", "echo", "{}" )).contains("ok=true"), "stdio admission");
                await(stdio, "completed");
                String large = UUID.randomUUID().toString();
                Path largeArguments = workspace.resolve("large.json"); Files.writeString(largeArguments, "{\"large\":true}");
                require(run("StartFile", List.of(large, "stdio", "echo", largeArguments.getFileName().toString())).contains("ok=true"), "large admission");
                String view = await(large, "completed"); require(view.contains("truncated=true") && view.contains("result_path="), "file delivery");
                require(resultFile(state, large).path("content").get(0).path("text").stringValue().length() == 10000, "full file");
                Path unicodeFile = workspace.resolve("аргументы с пробелом.json"); Files.writeString(unicodeFile, arguments);
                String fileId = UUID.randomUUID().toString();
                Path envelope = workspace.resolve("request.json");
                Files.write(envelope, FixtureProtocol.JSON.writeValueAsBytes(Map.of("action", "tools.start_file", "payload", Map.of(
                    "operation_id", fileId, "server_id", "http", "tool_name", "echo", "arguments_file", unicodeFile.toString()))));
                String fileReply = run("RequestFile", List.of(envelope.getFileName().toString()));
                require(fileReply.contains("ok=true"), "Unicode argument filename from UTF-8 request file: " + fileReply);
                await(fileId, "completed");
                require(resultFile(state, fileId).path("structuredContent").equals(FixtureProtocol.JSON.valueToTree(values)), "Unicode filename preserves data");
                var encodedValues = new LinkedHashMap<String, Object>(values);
                encodedValues.put("query", "Кириллица 😀 и \"кавычки\"");
                String encodedId = UUID.randomUUID().toString();
                String encodedRequest = Base64.getEncoder().encodeToString(FixtureProtocol.JSON.writeValueAsBytes(Map.of(
                    "action", "tools.start", "payload", Map.of("operation_id", encodedId, "server_id", "http", "tool_name", "echo",
                    "arguments_json", FixtureProtocol.JSON.writeValueAsString(encodedValues)))));
                require(run("RequestBase64", List.of(Base64.getEncoder().encodeToString(
                    FixtureProtocol.JSON.writeValueAsBytes(Map.of("action", "health", "payload", Map.of()))))).contains("ready=true"), "Base64 health");
                require(run("RequestBase64", List.of(Base64.getEncoder().encodeToString(
                    FixtureProtocol.JSON.writeValueAsBytes(Map.of("action", "tools.list", "payload", Map.of("server_id", "http", "refresh", true)))))).contains("name=echo"), "Base64 refresh");
                Set<Path> inputFiles;
                try (var entries = Files.list(workspace)) { inputFiles = entries.collect(java.util.stream.Collectors.toSet()); }
                int encodedBefore = fixture.calls.get();
                require(run("RequestBase64", List.of(encodedRequest)).contains("ok=true"), "Base64 admission");
                await(encodedId, "completed");
                require(resultFile(state, encodedId).path("structuredContent").equals(FixtureProtocol.JSON.valueToTree(encodedValues)), "Base64 exact Unicode/path/decimal");
                require(run("RequestBase64", List.of(encodedRequest)).contains("operation_id=" + encodedId), "Base64 same UUID");
                require(fixture.calls.get() == encodedBefore + 1, "Base64 deduplication");
                try (var entries = Files.list(workspace)) { require(inputFiles.equals(entries.collect(java.util.stream.Collectors.toSet())), "Base64 creates no input files"); }
                for (String invalid : List.of("", "!invalid!", "/w==", "e30=", "ew==", "W10=", "bnVsbA==", "e30=\n",
                        Base64.getEncoder().encodeToString("{\"action\":\"health\",\"payload\":[]}".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                        Base64.getEncoder().encodeToString("{\"action\":\"tools.start_file\",\"payload\":{}}".getBytes(java.nio.charset.StandardCharsets.UTF_8)))) {
                    require(run("RequestBase64", List.of(invalid)).contains("invalid_request_base64"), "Base64 invalid request");
                }
                require(fixture.calls.get() == encodedBefore + 1, "Base64 invalid requests not dispatched");
                String longId = UUID.randomUUID().toString();
                var longValues = new LinkedHashMap<String, Object>(encodedValues);
                longValues.put("query", "Запрос ".repeat(1000));
                String longRequest = Base64.getEncoder().encodeToString(FixtureProtocol.JSON.writeValueAsBytes(Map.of(
                    "action", "tools.start", "payload", Map.of("operation_id", longId, "server_id", "http", "tool_name", "echo",
                    "arguments_json", FixtureProtocol.JSON.writeValueAsString(longValues)))));
                require(longRequest.length() > 16000, "regression request exceeds removed cap");
                require(run("RequestBase64", List.of(longRequest)).contains("ok=true"), "long Base64 admission");
                await(longId, "completed");
                require(resultFile(state, longId).path("structuredContent").equals(FixtureProtocol.JSON.valueToTree(longValues)), "long Base64 exact data");
                require(run("RequestBase64", List.of(longRequest)).contains("operation_id=" + longId), "long Base64 same UUID");
                require(fixture.calls.get() == encodedBefore + 2, "long Base64 deduplication");
                try (var entries = Files.list(workspace)) { require(inputFiles.equals(entries.collect(java.util.stream.Collectors.toSet())), "long Base64 creates no input files"); }
                System.out.println("BASE64_LONG_REQUEST_OK encoded_chars=" + longRequest.length());
                int before = fixture.calls.get();
                require(run("Start", List.of(UUID.randomUUID().toString(), "http", "echo", "[]")).contains("invalid_arguments"), "top-level array");
                require(fixture.calls.get() == before, "invalid input not dispatched");
                var changed = FixtureProtocol.JSON.readTree(descriptor).deepCopy();
                ((tools.jackson.databind.node.ObjectNode) changed).put("token", "incorrect"); Files.write(state.resolve("connection.json"), FixtureProtocol.JSON.writeValueAsBytes(changed));
                require(run("Health", List.of()).contains("invalid_token"), "invalid token");
                ((tools.jackson.databind.node.ObjectNode) changed).put("token", FixtureProtocol.JSON.readTree(descriptor).path("token").stringValue());
                ((tools.jackson.databind.node.ObjectNode) changed).put("instance_id", "stale"); Files.write(state.resolve("connection.json"), FixtureProtocol.JSON.writeValueAsBytes(changed));
                require(run("Health", List.of()).contains("bridge_identity_mismatch"), "stale instance");
                Files.write(state.resolve("connection.json"), descriptor);
            }
            Files.write(state.resolve("connection.json"), descriptor);
            require(run("Health", List.of()).contains("bridge_unavailable"), "dead descriptor");
        }
        System.out.println("EXECUTOR_ACCEPTANCE_OK workspace=" + workspace);
    }
    private static tools.jackson.databind.JsonNode resultFile(Path state, String id) throws Exception {
        return FixtureProtocol.JSON.readTree(Files.readAllBytes(state.resolve("operations").resolve(id + ".result.json")));
    }
    private static String await(String id, String state) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8); String output;
        do { output = run("Get", List.of(id)); if (output.contains("state=" + state)) return output; Thread.sleep(20); } while (System.nanoTime() < until);
        throw new AssertionError("Expected " + state + ": " + output);
    }
    private static String run(String method, List<String> arguments) throws Exception {
        var command = new ArrayList<String>(); command.add(executable.toString());
        command.add("-Dfile.encoding=UTF-8"); command.add("-Dexecutor.location=" + executable.getParent().getParent());
        command.add(script + (method.isEmpty() ? "" : "::" + method)); command.addAll(arguments);
        var process = new ProcessBuilder(command).directory(workspace.toFile()).redirectErrorStream(true).start();
        var bytes = CompletableFuture.supplyAsync(() -> { try { return process.getInputStream().readAllBytes(); } catch (Exception ex) { throw new RuntimeException(ex); } });
        if (!process.waitFor(20, TimeUnit.SECONDS)) { process.destroyForcibly(); throw new AssertionError("Executor timeout"); }
        String output = new String(bytes.get(3, TimeUnit.SECONDS), Charset.forName("windows-1251"));
        require(process.exitValue() == 0, "executor " + method + ": " + output); return output;
    }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
