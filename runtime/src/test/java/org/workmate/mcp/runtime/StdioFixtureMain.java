package org.workmate.mcp.runtime;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public class StdioFixtureMain {
    public static void main(String[] args) throws Exception {
        if (args.length > 1 && args[1].equals("--frame")) {
            int bytes = Integer.parseInt(args[2]);
            String prefix = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/test\",\"params\":{\"value\":\"";
            String suffix = "\"}}";
            System.out.println(prefix + "x".repeat(bytes - prefix.length() - suffix.length()) + suffix);
            System.out.flush(); Thread.sleep(30000); return;
        }
        if (args.length > 1 && args[1].equals("--blocked-input")) {
            System.out.println("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/ready\"}"); System.out.flush();
            Thread.sleep(30000); return;
        }
        System.err.println("fixture stderr " + System.getenv().getOrDefault("TEST_SECRET", "no-secret"));
        try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(System.in, StandardCharsets.UTF_8));
             var writer = new java.io.PrintWriter(new java.io.OutputStreamWriter(System.out, StandardCharsets.UTF_8), true)) {
            for (String line; (line = reader.readLine()) != null;) {
                var request = FixtureProtocol.JSON.readTree(line);
                var arguments = request.path("params").path("arguments");
                long descendant = 0;
                if (arguments.path("spawn_child").booleanValue(false)) {
                    String javaCommand = java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
                    descendant = new ProcessBuilder(javaCommand, "-cp", System.getProperty("java.class.path"), StdioFixtureMain.class.getName(), args[0], "--blocked-input")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start().pid();
                }
                if (arguments.path("delay_ms").isNumber()) Thread.sleep(arguments.path("delay_ms").longValue());
                if (request.path("method").stringValue("").equals("tools/call")) {
                    String counter = System.getenv("COUNTER_FILE");
                    if (counter != null) java.nio.file.Files.writeString(java.nio.file.Path.of(counter), "call\n",
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                    switch (arguments.path("stream_mode").stringValue("")) {
                        case "eof" -> { System.out.close(); Thread.sleep(30000); return; }
                        case "invalid_utf8" -> { System.out.write(new byte[]{(byte)0xc3, (byte)0x28, 10}); System.out.flush(); Thread.sleep(30000); return; }
                        case "invalid_json" -> { System.out.println("{broken}"); System.out.flush(); Thread.sleep(30000); return; }
                        case "truncated" -> { System.out.print("{\"jsonrpc\":"); System.out.close(); Thread.sleep(30000); return; }
                        case "hang" -> { Thread.sleep(30000); return; }
                    }
                }
                if (request.path("method").stringValue("").equals("tools/call")
                        && request.path("params").path("arguments").path("crash").booleanValue(false)) System.exit(7);
                if (request.path("method").stringValue("").equals("tools/call")
                        && request.path("params").path("arguments").path("interactive").booleanValue(false)) {
                    writer.println("{\"jsonrpc\":\"2.0\",\"id\":\"input-1\",\"method\":\"elicitation/create\",\"params\":{\"message\":\"input needed\",\"requestedSchema\":{\"type\":\"object\",\"properties\":{}}}}");
                    var rejected = FixtureProtocol.JSON.readTree(reader.readLine());
                    if (!rejected.path("error").path("message").stringValue("").equals("unsupported_client_capability")) throw new AssertionError("Fabricated elicitation answer");
                }
                if (request.has("id")) {
                    var response = FixtureProtocol.JSON.valueToTree(FixtureProtocol.reply(request, args[0], Arrays.asList(args).subList(1, args.length)));
                    if (request.path("method").stringValue("").equals("tools/call")
                            && request.path("params").path("arguments").path("large").booleanValue(false)) {
                        ((tools.jackson.databind.node.ObjectNode) response.path("result").path("content").get(0)).put("text", "x".repeat(10000));
                    }
                    if (arguments.path("multibyte").booleanValue(false))
                        ((tools.jackson.databind.node.ObjectNode) response.path("result").path("content").get(0)).put("text", "я".repeat(3000));
                    if (arguments.path("tool_error").booleanValue(false))
                        ((tools.jackson.databind.node.ObjectNode) response.path("result")).put("isError", true);
                    if (arguments.path("rpc_error").booleanValue(false))
                        response = FixtureProtocol.JSON.readTree("{\"jsonrpc\":\"2.0\",\"id\":" + request.path("id") + ",\"error\":{\"code\":-32001,\"message\":\"fixture error\",\"data\":{\"detail\":\"preserved\"}}}");
                    if (descendant != 0) ((tools.jackson.databind.node.ObjectNode) response.path("result").path("vendor_extension")).put("child_pid", descendant);
                    if (arguments.path("multimodal").booleanValue(false)) {
                        var content = (tools.jackson.databind.node.ArrayNode) response.path("result").path("content");
                        content.addObject().put("type", "image").put("mimeType", "image/png").put("data", "aW1hZ2U=");
                    }
                    String encoded = FixtureProtocol.JSON.writeValueAsString(response);
                    if (arguments.path("fragmented").booleanValue(false)) {
                        byte[] bytes = ("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}\n" + encoded + "\n").getBytes(StandardCharsets.UTF_8);
                        for (byte value : bytes) { System.out.write(value); System.out.flush(); }
                    } else writer.println(encoded);
                    if (arguments.path("reply_then_exit").booleanValue(false)) System.exit(0);
                }
            }
        }
    }
}
