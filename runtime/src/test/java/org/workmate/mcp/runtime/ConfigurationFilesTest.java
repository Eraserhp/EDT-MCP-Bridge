package org.workmate.mcp.runtime;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigurationFilesTest {
    @TempDir Path workspace;
    @Test void pendingMoveRetainsSourceUntilDestinationsSucceedAndCanRetry() throws Exception {
        Path source=workspace.resolve("source.json"), blocked=workspace.resolve("blocked");
        Files.writeString(source,"{\"servers\":{\"a\":{\"command\":\"A\"},\"b\":{\"command\":\"B\"}}}");
        var from=SettingsFile.load(source);
        var original=from.servers();
        var first=SettingsFile.load(workspace.resolve("first.json"));
        var second=SettingsFile.load(blocked.resolve("second.json"));
        var a=first.servers(); a.rows().put("a",original.rows().remove("a"));
        var b=second.servers(); b.rows().put("b",original.rows().remove("b"));
        var changes=new java.util.LinkedHashMap<SettingsFile,ServerDocument>();
        changes.put(from,original); changes.put(first,a); changes.put(second,b);
        Files.writeString(blocked,"blocked");
        assertThrows(java.io.IOException.class,()->ServerDocument.saveChanges(changes));
        assertEquals(2,SettingsFile.load(source).servers().rows().size());
        Files.delete(blocked);
        ServerDocument.saveChanges(changes);
        assertTrue(SettingsFile.load(source).servers().rows().isEmpty());
        assertTrue(SettingsFile.load(first.path()).servers().rows().containsKey("a"));
        assertTrue(SettingsFile.load(second.path()).servers().rows().containsKey("b"));
    }
    @Test void firstSaveConflictInvalidSourceAndAccessErrorKeepData() throws Exception {
        Path path = workspace.resolve("new/list.json");
        var first = SettingsFile.load(path);
        var other = SettingsFile.load(path);
        first.saveServers(first.servers());
        byte[] empty = Files.readAllBytes(path);
        assertThrows(java.io.IOException.class,()->other.saveServers(other.servers()));
        assertArrayEquals(empty, Files.readAllBytes(path));
        assertTrue(SettingsFile.openServers(path).servers().rows().isEmpty());
        Files.writeString(path, "broken");
        assertThrows(java.io.IOException.class,()->first.saveServers(first.servers()));
        assertThrows(ServerConfig.InvalidConfig.class,()->SettingsFile.load(path).saveServers(ServerDocument.empty()));
        assertEquals("broken",Files.readString(path));
        assertThrows(java.io.IOException.class,()->SettingsFile.openServers(path.resolve("child")));
        assertEquals("broken",Files.readString(path));
    }
    @Test void oldFilesAreIgnoredAndNeverCreated() throws Exception {
        Path home = workspace.resolve("isolated-home");
        Path old = workspace.resolve("mcp.json");
        Path vscode = workspace.resolve(".vscode/mcp.json");
        Files.createDirectories(vscode.getParent());
        Files.writeString(vscode, "invalid");
        Path selected = ConfigurationFiles.prepare(workspace, null, home);
        assertEquals(ConfigurationResolver.serverList(home), selected);
        assertFalse(Files.exists(old));
        Files.writeString(old, "invalid");
        ConfigurationFiles.prepare(workspace, null, home);
        assertEquals("invalid", Files.readString(old));
        assertEquals("invalid", Files.readString(vscode));
        assertThrows(java.io.IOException.class, () -> ConfigurationFiles.prepare(workspace, Path.of("missing")));
        assertThrows(ServerConfig.InvalidConfig.class, () -> ConfigurationFiles.prepare(workspace, old));
    }
    @Test void userExamplesAreDisabledAndOnlyCreatedForAMissingFile() throws Exception {
        Path home = workspace.resolve("home");
        ConfigurationFiles.prepareUserServers(home);
        Path path = ConfigurationResolver.serverList(home);
        var rows = SettingsFile.load(path).servers().rows();
        assertEquals(2, rows.size());
        assertTrue(rows.get("example_http").has("url"));
        assertTrue(rows.get("example_stdio").has("command"));
        assertTrue(rows.values().stream().noneMatch(row -> row.has("type")));
        assertTrue(rows.values().stream().noneMatch(ServerConfig::enabled));
        byte[] empty = ServerDocument.empty().serialize();
        Files.write(path, empty);
        ConfigurationFiles.prepareUserServers(home);
        assertArrayEquals(empty, Files.readAllBytes(path));
    }

    @Test void serverTemplateCanBeCreatedAtChosenPathAndKeepsExistingBytes() throws Exception {
        Path path = workspace.resolve("списки/_Новый список.json");
        assertTrue(ConfigurationFiles.createServerTemplate(path));
        var rows = SettingsFile.load(path).servers().rows();
        assertEquals(java.util.Set.of("example_http", "example_stdio"), rows.keySet());
        assertTrue(rows.values().stream().noneMatch(ServerConfig::enabled));
        byte[] replacement = ServerDocument.empty().serialize();
        Files.write(path, replacement);
        assertFalse(ConfigurationFiles.createServerTemplate(path));
        assertArrayEquals(replacement, Files.readAllBytes(path));
    }

    @Test void concurrentTemplatePublicationNeverOverwrites() throws Exception {
        Path target = workspace.resolve("mcp.json");
        var executor = Executors.newFixedThreadPool(8);
        try {
            var calls = new ArrayList<Callable<Boolean>>();
            for (int i = 0; i < 16; i++) {
                final int id = i;
                calls.add(() -> ConfigurationFiles.createAbsent(target, "complete-" + id));
            }
            int winners = 0;
            for (var future : executor.invokeAll(calls)) if (future.get()) winners++;
            assertEquals(1, winners);
            assertTrue(Files.readString(target).matches("complete-[0-9]+"));
        } finally { executor.shutdownNow(); }
    }
}
