package org.workmate.mcp.runtime;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class ServerConfigTest {
    @TempDir Path workspace;
    private Map<String, ServerConfig.Server> parse(String json, Map<String, String> env) {
        return ServerConfig.parse(json.getBytes(StandardCharsets.UTF_8), workspace.resolve("mcp.json"), workspace, env);
    }
    @Test void presetsPreserveIndependentServerRulesAndEmptyLists() {
        var mapper = new JsonMapper();
        var one=Map.of("left",java.util.List.of("echo"),"right",java.util.List.of());
        var two=Map.of("right",java.util.List.of("echo"),"left",java.util.List.of());
        var config=BridgeSettings.parse(mapper.writeValueAsBytes(Map.of("tool_presets",
            Map.of("Первый",one,"Второй",two),"allowed_tools",one)));
        assertEquals(Map.of("Первый",one,"Второй",two),config.toolPresets());
        assertTrue(config.permits("left","echo"));
        assertFalse(config.permits("right","echo"));
        assertTrue(config.permits("third","echo"));
        assertTrue(BridgeSettings.parse(mapper.writeValueAsBytes(Map.of())).toolPresets().isEmpty());
        assertThrows(ServerConfig.InvalidConfig.class,()->BridgeSettings.parse(mapper.writeValueAsBytes(
            Map.of("tool_presets",Map.of("Broken",Map.of("left","echo"))))));
    }
    @Test void editableDefinitionsRetainLiteralValuesAndDialect() {
        var mapper = new JsonMapper();
        for (String dialect : java.util.List.of("servers", "mcpServers")) {
            var definitions = Map.of("служба", Map.of("command","сервер","cwd","папка",
                "args",java.util.List.of("второй","первый"),"env",Map.of("KEY","${env:VALUE}")),
                "http",Map.of("url","https://example.invalid","headers",Map.of("Key","${env:SECRET}")));
            var bytes = mapper.writeValueAsBytes(Map.of(dialect, definitions));
            var document = ServerDocument.read(bytes);
            assertEquals(mapper.readTree(bytes),mapper.readTree(document.serialize()));
            document.rows().remove("http");
            assertEquals(java.util.Set.of("служба"),ServerDocument.read(document.serialize()).rows().keySet());
        }
    }
    @Test void enabledIsStrictAndDefaultsToTrue() {
        var mapper = new JsonMapper();
        for (String dialect : java.util.List.of("servers", "mcpServers")) {
            for (var definition : java.util.List.of(Map.of("url","http://localhost"),Map.of("command","server"))) {
                var fields = new java.util.LinkedHashMap<String,Object>(definition);
                var document = Map.of(dialect, Map.of("s", fields));
                assertTrue(parse(mapper.writeValueAsString(document),Map.of()).containsKey("s"));
                for (boolean value : new boolean[]{true,false}) {
                    fields.put("enabled",value);
                    assertEquals(value,parse(mapper.writeValueAsString(document),Map.of()).containsKey("s"));
                }
                fields.put("enabled","false");
                assertThrows(ServerConfig.InvalidConfig.class,()->parse(mapper.writeValueAsString(document),Map.of()));
            }
        }
    }
    @Test void supportsBothDialectsAndLiteralPaths() {
        String literal = "D:\\Пример\\MCP\\_Каталог\\путь с пробелами";
        for (String dialect : new String[]{"mcpServers", "servers"}) {
            String json = new JsonMapper().writeValueAsString(Map.of(dialect, Map.of(
                "stdio", Map.of("command", literal + "\\server.exe", "args", java.util.List.of(literal, "${env:TEXT}"), "cwd", literal, "env", Map.of("ROOT", "${workspaceFolder}")),
                "http", Map.of("url", "https://localhost:8003/mcp", "headers", Map.of("Authorization", "Bearer ${env:TOKEN}")))));
            var servers = parse(json, Map.of("TEXT", "${env:DO_NOT_EXPAND}", "TOKEN", "test-secret"));
            assertEquals(literal + "\\server.exe", servers.get("stdio").command());
            assertEquals(literal, servers.get("stdio").args().get(0));
            assertEquals(Path.of(literal), servers.get("stdio").cwd());
            assertEquals("${env:DO_NOT_EXPAND}", servers.get("stdio").args().get(1));
            assertEquals(workspace.toString(), servers.get("stdio").env().get("ROOT"));
            assertEquals("Bearer test-secret", servers.get("http").headers().get("Authorization"));
            assertFalse(servers.get("http").toString().contains("test-secret"));
        }
    }
    @Test void relativeCwdUsesSelectedFileParent() {
        var servers = ServerConfig.parse("{\"servers\":{\"s\":{\"command\":\"java\",\"cwd\":\"child\"}}}".getBytes(StandardCharsets.UTF_8),
            workspace.resolve(".vscode/mcp.json"), workspace, Map.of());
        assertEquals(workspace.resolve(".vscode/child"), servers.get("s").cwd());
    }
    @Test void rejectsAmbiguityDuplicatesUnsupportedFieldsAndJsonc() {
        for (String bad : new String[]{
            "{\"mcpServers\":{},\"servers\":{}}",
            "{\"servers\":{\"s\":{},\"s\":{}}}",
            "{\"servers\":{\"s\":{\"command\":\"a\",\"url\":\"http://localhost/mcp\"}}}",
            "{\"servers\":{\"s\":{\"command\":\"a\",\"disabled\":true}}}",
            "{\"servers\":{\"s\":{\"type\":\"http\",\"url\":\"http://localhost/mcp\",\"command\":\"a\"}}}",
            "{\"servers\":{\"s\":{\"command\":\"a\",\"args\":[4]}}}",
            "{\"servers\":{/*comment*/}}", "{\"servers\":{}} {}"}) {
            assertThrows(ServerConfig.InvalidConfig.class, () -> parse(bad, Map.of()), bad);
        }
    }
    @Test void missingEnvironmentAndInteractiveInputFailWithoutLeakingSource() {
        var missing = assertThrows(ServerConfig.InvalidConfig.class, () -> parse(
            "{\"servers\":{\"s\":{\"url\":\"http://${env:HOST}/mcp\"}}}", Map.of()));
        assertTrue(missing.getMessage().contains("HOST"));
        assertThrows(ServerConfig.InvalidConfig.class, () -> parse(
            "{\"servers\":{\"s\":{\"command\":\"${input:secret}\"}}}", Map.of()));
        var invalid = assertThrows(ServerConfig.InvalidConfig.class, () -> parse(
            "{\"servers\":{\"s\":{\"url\":\"test-secret\" broken}}}", Map.of()));
        assertFalse(invalid.getMessage().contains("test-secret"));
    }
}
