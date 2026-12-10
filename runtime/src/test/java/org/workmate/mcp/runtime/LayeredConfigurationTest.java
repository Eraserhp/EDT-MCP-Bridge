package org.workmate.mcp.runtime;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class LayeredConfigurationTest {
    @TempDir Path root;
    final JsonMapper json = new JsonMapper();
    Path dir(String name) throws Exception { return Files.createDirectories(root.resolve(name)); }
    void servers(Path path, Map<String,?> servers) throws Exception {
        Files.createDirectories(path.getParent()); Files.write(path,json.writeValueAsBytes(Map.of("mcpServers",servers)));
    }
    Map<String,Object> http(String url) { return Map.of("url", url); }
    @Test void projectWinsWholeRecordWithoutResolvingShadowedSecrets() throws Exception {
        Path home=dir("home"), workspace=dir("workspace"), project=dir("external");
        servers(home.resolve(".workmate/mcp.json"), Map.of("x", Map.of("url","${env:MISSING}",
            "headers",Map.of("Authorization","${env:MISSING}")), "user",http("https://user.invalid/mcp")));
        servers(project.resolve(".workmate/mcp.json"), Map.of("x",http("https://project.invalid/mcp"),
            "project",http("https://project.invalid/mcp")));
        servers(workspace.resolve("mcp.json"), Map.of("x",http("https://workspace.invalid/mcp")));
        var config=new ConfigurationResolver(home).resolve(new BridgeContext(workspace,project),null,Map.of());
        assertEquals(Set.of("x","user","project"),config.servers().keySet());
        assertTrue(config.sources().get("x").overridden());
        assertEquals("project.invalid",config.servers().get("x").url().getHost());
        assertEquals("project",config.sources().get("x").scope());
    }
    @Test void flatListsUseOnlyConfiguredFilesAndPrioritiesAcrossProjects() throws Exception {
        Path home = dir("home"), workspace = dir("workspace"), project = dir("project");
        var settings = workspace.resolve(".workmate/mcp-bridge.json");
        var legacy = Path.of("legacy.json");
        String extra = "списки/_Первый файл.json";
        servers(workspace.resolve(legacy), Map.of("legacy", http("https://legacy.invalid")));
        servers(home.resolve(".workmate/mcp.json"), Map.of("home", http("https://home.invalid")));
        servers(project.resolve(".workmate/mcp.json"), Map.of("project", http("https://project.invalid")));
        servers(workspace.resolve(extra), Map.of("x", http("https://first.invalid"), "extra", http("https://first.invalid")));
        servers(workspace.resolve("second.json"), Map.of("x", Map.of("url", "https://second.invalid", "enabled", false)));

        var resolver = new ConfigurationResolver(home);
        var context = new BridgeContext(workspace, project);
        assertTrue(resolver.resolve(context, legacy, Map.of()).servers().containsKey("legacy"));
        var entries = List.of(new ServerLists.Entry(extra, ServerLists.Priority.HIGH),
            new ServerLists.Entry("second.json", ServerLists.Priority.HIGH));
        Files.write(settings, json.writeValueAsBytes(Map.of("server_lists", entries)));

        var config = resolver.resolve(context, legacy, Map.of());
        assertEquals(Set.of("extra"), config.servers().keySet());
        assertEquals(workspace.resolve("second.json"), config.sources().get("x").path());
        assertEquals("file", config.sources().get("x").scope());
        assertEquals(entries, config.settings().serverLists().files());
        assertEquals(config.sources(), resolver.resolve(new BridgeContext(workspace, null), legacy, Map.of()).sources());

        Files.write(settings, json.writeValueAsBytes(Map.of("server_lists", List.of())));
        assertTrue(resolver.resolve(context, legacy, Map.of()).servers().isEmpty());
    }

    @Test void legacyListMigrationKeepsPathsAndPriorities() throws Exception {
        Path home = dir("home"), workspace = dir("workspace"), a = dir("A"), b = dir("B");
        servers(a.resolve("selected.json"), Map.of("a", http("https://a.invalid")));
        servers(b.resolve(".workmate/mcp.json"), Map.of("b", http("https://b.invalid")));
        servers(workspace.resolve("one.json"), Map.of("one", http("https://one.invalid")));
        var value = Map.of("user", new ServerLists.Entry("", ServerLists.Priority.LOW),
            "projects", Map.of(a.toString(), new ServerLists.Entry("selected.json", ServerLists.Priority.HIGH)),
            "other", List.of(new ServerLists.Entry("one.json", ServerLists.Priority.LOW)));
        ConfigurationFiles.prepareSettings(workspace);
        Files.write(workspace.resolve(".workmate/mcp-bridge.json"), json.writeValueAsBytes(Map.of("server_lists", value)));
        var config = new ConfigurationResolver(home).resolve(new BridgeContext(workspace, a), null, Map.of());
        assertEquals(Set.of("a", "one"), config.servers().keySet());
        var lists = config.settings().serverLists();
        assertTrue(lists.needsMigration());
        var migrated = lists.forWorkspace(home, List.of(b, a));
        assertEquals(List.of(
            new ServerLists.Entry(a.resolve("selected.json").toString(), ServerLists.Priority.HIGH),
            new ServerLists.Entry(b.resolve(".workmate/mcp.json").toString(), ServerLists.Priority.MEDIUM),
            new ServerLists.Entry("one.json", ServerLists.Priority.LOW)), migrated.files());
        assertFalse(migrated.needsMigration());
    }

    @Test void serverListingReturnsConfiguredDescriptionWithoutOpeningConnection() throws Exception {
        Path home = dir("home"), workspace = dir("workspace");
        Path list = workspace.resolve("described.json");
        String description = "Справочник\nВторая строка";
        servers(list, Map.of(
            "described", Map.of("url", "https://example.invalid", "description", description),
            "legacy", http("https://example.invalid")));
        try (var registry = new ServerRegistry(workspace, list, home, List::of)) {
            var rows = registry.servers();
            var described = rows.stream().filter(row -> row.get("server_id").equals("described")).findFirst().orElseThrow();
            var legacy = rows.stream().filter(row -> row.get("server_id").equals("legacy")).findFirst().orElseThrow();
            assertEquals(description, described.get("description"));
            assertEquals("disconnected", described.get("state"));
            assertFalse(legacy.containsKey("description"));
        }
        byte[] invalid = json.writeValueAsBytes(Map.of("servers", Map.of(
            "disabled", Map.of("command", "server", "enabled", false, "description", 42))));
        var error = assertThrows(ServerConfig.InvalidConfig.class, () -> ServerDocument.read(invalid));
        assertEquals("servers.disabled.description", error.field);
    }

    @Test void structuralErrorInShadowedRecordAndAccessErrorsRemainVisible() throws Exception {
        Path home=dir("home"), workspace=dir("workspace"), project=dir("project");
        servers(home.resolve(".workmate/mcp.json"), Map.of("x",Map.of("command","ok","args","bad")));
        servers(workspace.resolve("mcp.json"),Map.of("x",http("https://valid.invalid")));
        assertThrows(ConfigurationResolver.Invalid.class,()->new ConfigurationResolver(home)
            .resolve(new BridgeContext(workspace,project),null,Map.of()));
        Files.delete(home.resolve(".workmate/mcp.json"));
        Files.createDirectory(home.resolve(".workmate/mcp.json"));
        var fault=assertThrows(ConfigurationResolver.Invalid.class,()->new ConfigurationResolver(home)
            .resolve(new BridgeContext(workspace,project),null,Map.of()));
        assertEquals("user",fault.paths.get(fault.paths.size()-1).get("scope"));
        assertEquals("error",fault.paths.get(fault.paths.size()-1).get("status"));
    }
    @Test void fallbackRelativeCwdVariablesAndLiteralValues() throws Exception {
        Path home=dir("home"), workspace=dir("workspace"), project=dir("внешний проект_1");
        String literal="D:\\Пример\\MCP\\_Каталог";
        servers(project.resolve(".workmate/mcp.json"),Map.of("s",Map.of("command","server",
            "cwd","child","args",List.of("${projectFolder}","${workspaceFolder}","${env:LITERAL}"))));
        var config=new ConfigurationResolver(home).resolve(new BridgeContext(workspace,project),null,Map.of("LITERAL",literal));
        assertEquals(project.resolve(".workmate/child"),config.servers().get("s").cwd());
        assertEquals(List.of(project.toString(),workspace.toString(),literal),config.servers().get("s").args());
        servers(project.resolve(".workmate/mcp.json"),Map.of());
        config=new ConfigurationResolver(home).resolve(new BridgeContext(workspace,project),null,Map.of());
        assertTrue(config.servers().isEmpty());
        assertFalse(Files.exists(workspace.resolve("mcp.json")));
    }
    @Test void noProjectVariableAndMissingExplicitPath() throws Exception {
        Path home=dir("home"), workspace=dir("workspace");
        servers(home.resolve(".workmate/mcp.json"), Map.of("s",Map.of("command","server","cwd","${projectFolder}")));
        assertEquals("project_context_required",assertThrows(ServerRegistry.Fault.class,
            ()->new ConfigurationResolver(home).resolve(new BridgeContext(workspace,null),null,Map.of())).code);
        servers(home.resolve(".workmate/mcp.json"), Map.of("user",http("https://user.invalid")));
        servers(workspace.resolve("chosen.json"),Map.of("only",http("https://chosen.invalid")));
        var config=new ConfigurationResolver(home).resolve(new BridgeContext(workspace,null),Path.of("chosen.json"),Map.of());
        assertEquals("layered",config.mode()); assertEquals(Set.of("only","user"),config.servers().keySet());
        assertThrows(ConfigurationResolver.Invalid.class,()->new ConfigurationResolver(home)
            .resolve(new BridgeContext(workspace,null),Path.of("missing.json"),Map.of()));
        assertFalse(Files.exists(workspace.resolve("mcp.json")));
    }
    @Test void globalOnlyAndFirstStartPreserveBytesAndDoNotCreateLocalLists() throws Exception {
        Path home=dir("home"), workspace=dir("workspace"), project=dir("project");
        Path global=home.resolve(".workmate/mcp.json");
        servers(global,Map.of("global",http("https://global.invalid")));
        byte[] before=Files.readAllBytes(global);
        var resolver=new ConfigurationResolver(home);
        resolver.resolve(new BridgeContext(workspace,project),null,Map.of());
        assertArrayEquals(before,Files.readAllBytes(global));
        assertFalse(Files.exists(workspace.resolve("mcp.json")));
        assertFalse(Files.exists(project.resolve(".workmate/mcp.json")));
        assertTrue(Files.exists(workspace.resolve(".workmate/mcp-bridge.json")));
        Files.delete(global);
        resolver.resolve(new BridgeContext(workspace,project),null,Map.of());
        assertTrue(resolver.resolve(new BridgeContext(workspace,project),null,Map.of()).servers().isEmpty());
        assertFalse(Files.exists(workspace.resolve("mcp.json")));
        for (Path base : List.of(workspace, project)) {
            for (String legacy : List.of("mcp.json", ".vscode/mcp.json")) {
                Path file = base.resolve(legacy);
                Files.createDirectories(file.getParent());
                Files.writeString(file, "invalid legacy data");
            }
        }
        assertTrue(resolver.resolve(new BridgeContext(workspace,project),null,Map.of()).servers().isEmpty());
    }
    @Test void edtRootsAreIndependentOfGitAndSelectLongestSegmentMatch() throws Exception {
        Path workspace=dir("workspace"), external=dir("outside"), nested=Files.createDirectory(external.resolve("nested"));
        Files.createDirectory(external.resolve(".git"));
        assertNull(BridgeContext.resolve(workspace,List.of(external),workspace,false).project());
        assertEquals(nested,BridgeContext.resolve(workspace,List.of(external,nested),nested.resolve("src"),false).project());
        assertThrows(ServerRegistry.Fault.class,()->BridgeContext.resolve(workspace,List.of(external),
            root.resolve("outside-sibling"),false));
        assertEquals("project_context_unavailable",assertThrows(ServerRegistry.Fault.class,
            ()->BridgeContext.resolve(workspace,List.of(),external,true)).code);
    }
    @Test void isolatedProjectFailureAndConnectionSnapshots() throws Exception {
        Path home=dir("home"), workspace=dir("workspace"), a=dir("A"), b=dir("B");
        try(var fa=new HttpFixture("A");var fb=new HttpFixture("B");
            var registry=new ServerRegistry(workspace,null,home,()->List.of(a,b))) {
            servers(a.resolve(".workmate/mcp.json"),Map.of("same",http(fa.uri().toString())));
            servers(b.resolve(".workmate/mcp.json"),Map.of("same",http(fb.uri().toString())));
            var ca=new BridgeContext(workspace,a);var cb=new BridgeContext(workspace,b);
            var original=registry.snapshot(ca);
            assertEquals("A",registry.call(original,"same","echo",Map.of()).path("vendor_extension").path("fixture").stringValue());
            assertEquals("B",registry.call(registry.snapshot(cb),"same","echo",Map.of()).path("vendor_extension").path("fixture").stringValue());
            Path selected = workspace.resolve("chosen.json");
            servers(selected, Map.of("same",http(fb.uri().toString())));
            for (Path path : List.of(selected, Path.of("chosen.json"))) {
                registry.setConfigPath(path);
                assertEquals("B",registry.call(registry.snapshot(ca),"same","echo",Map.of()).path("vendor_extension").path("fixture").stringValue());
                var sources = (Map<?,?>)registry.configuration(ca).get("sources");
                assertEquals(Map.of("scope","explicit","path",selected.toString(),"overridden",true), sources.get("same"));
            }
            assertEquals("A",registry.call(original,"same","echo",Map.of()).path("vendor_extension").path("fixture").stringValue());
            registry.setConfigPath(null);
            assertEquals("A",registry.call(registry.snapshot(ca),"same","echo",Map.of()).path("vendor_extension").path("fixture").stringValue());
            Files.writeString(a.resolve(".workmate/mcp.json"),"invalid");
            assertThrows(ConfigurationResolver.Invalid.class,()->registry.snapshot(ca));
            assertTrue(registry.configuration(ca).containsKey("paths"));
            assertEquals("B",registry.call(registry.snapshot(cb),"same","echo",Map.of()).path("vendor_extension").path("fixture").stringValue());
        }
    }
    @Test void deniedSelectedFileIsNotTreatedAsMissing() throws Exception {
        Path home=dir("home"), workspace=dir("workspace");
        servers(home.resolve(".workmate/mcp.json"),Map.of("s",http("https://workspace.invalid")));
        Path file=home.resolve(".workmate/mcp.json");
        var acl=Files.getFileAttributeView(file,java.nio.file.attribute.AclFileAttributeView.class);
        org.junit.jupiter.api.Assumptions.assumeTrue(acl!=null,"Windows ACL evidence");
        var before=acl.getAcl();
        try {
            var denied=java.nio.file.attribute.AclEntry.newBuilder()
                .setType(java.nio.file.attribute.AclEntryType.DENY).setPrincipal(acl.getOwner())
                .setPermissions(java.nio.file.attribute.AclEntryPermission.READ_DATA).build();
            var entries=new ArrayList<java.nio.file.attribute.AclEntry>(); entries.add(denied);entries.addAll(before);acl.setAcl(entries);
            var fault=assertThrows(ConfigurationResolver.Invalid.class,()->new ConfigurationResolver(home)
                .resolve(new BridgeContext(workspace,null),null,Map.of()));
            assertEquals("access_denied",fault.paths.get(fault.paths.size()-1).get("code"));
            assertTrue(Files.exists(file));
        } finally { acl.setAcl(before); }
        Files.createDirectories(workspace.resolve(".vscode"));
        servers(workspace.resolve(".vscode/mcp.json"),Map.of("fallback",http("https://fallback.invalid")));
        Files.writeString(file,"invalid");
        assertThrows(ConfigurationResolver.Invalid.class,()->new ConfigurationResolver(home)
            .resolve(new BridgeContext(workspace,null),null,Map.of()));
    }

    @Test void distributionExamplesMatchParserAndContextEnvelope() throws Exception {
        Path examples=Path.of(System.getProperty("workmate.examples",
            "../examples")).toAbsolutePath();
        assertTrue(Files.isDirectory(examples),"Distribution example path: "+examples);
        ServerConfig.read(examples.resolve("mcp.json"),root,Map.of());
        var context=json.readTree(Files.readAllBytes(examples.resolve("context.example.json")));
        assertEquals("configuration.inspect",context.path("action").stringValue());
        assertEquals("C:\\EDT\\workspace",context.path("context").path("workspace").stringValue());
        assertEquals("C:\\Projects\\example",context.path("context").path("project_directory").stringValue());
    }

}
