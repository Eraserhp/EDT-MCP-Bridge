package org.workmate.mcp.runtime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Creates complete templates atomically without replacing existing user data. */
public final class ConfigurationFiles {
    public static final String SETTINGS = """
        {
          "discovery_timeout_seconds": 5,
          "tool_timeout_seconds": 300,
          "inline_limit_bytes": 32768,
          "result_limit_bytes": 10485760,
          "retention_seconds": 604800,
          "allowed_tools": {}
        }
        """;
    private ConfigurationFiles() { }

    public static void prepareUserServers(Path home) throws IOException {
        createServerTemplate(ConfigurationResolver.serverList(home));
    }

    /** Writes a new list with disabled HTTP and stdio examples. */
    public static boolean createServerTemplate(Path path) throws IOException {
        return createAbsent(path, """
            {
              "mcpServers": {
                "example_http": {
                  "enabled": false,
                  "url": "https://mcp.example.invalid:8443/mcp"
                },
                "example_stdio": {
                  "enabled": false,
                  "command": "replace-with-mcp-server",
                  "args": []
                }
              }
            }
            """);
    }

    public static Path prepare(Path workspace, Path explicitPath) throws IOException {
        return prepare(workspace,explicitPath,Path.of(System.getProperty("user.home")));
    }

    static Path prepare(Path workspace, Path explicitPath, Path userHome) throws IOException {
        Path selected = explicitPath == null
            ? ConfigurationResolver.serverList(userHome)
            : workspace.resolve(explicitPath);
        prepareSettings(workspace);
        Path settings = workspace.resolve(".workmate/mcp-bridge.json");
        if (explicitPath != null || !Files.notExists(selected)) ServerConfig.read(selected, workspace, System.getenv());
        try {
            BridgeSettings.read(settings);
        } catch (RuntimeException ex) { throw new IOException("Invalid bridge settings: " + settings); }
        return selected;
    }

    public static void prepareSettings(Path workspace) throws IOException {
        Path settings = workspace.resolve(".workmate/mcp-bridge.json");
        Files.createDirectories(settings.getParent());
        createAbsent(settings, SETTINGS);
    }

    static boolean createAbsent(Path destination, String content) throws IOException {
        return createAbsent(destination, content.getBytes(StandardCharsets.UTF_8));
    }

    static boolean createAbsent(Path destination, byte[] bytes) throws IOException {
        Files.createDirectories(destination.getParent());
        if (Files.exists(destination)) return false;
        Path temporary = Files.createTempFile(destination.getParent(), ".mcp-template-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try {
                // Hard-link publication is atomic and fails if the destination exists.
                // ATOMIC_MOVE alone permits replacement on some filesystems.
                Files.createLink(destination, temporary);
                return true;
            } catch (java.nio.file.FileAlreadyExistsException ex) { return false; }
        } finally { Files.deleteIfExists(temporary); }
    }
}
