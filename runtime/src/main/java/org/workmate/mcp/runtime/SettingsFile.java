package org.workmate.mcp.runtime;

import java.io.IOException;
import java.nio.file.*;
import java.util.Arrays;

/** Byte snapshot shared by server lists and workspace settings editors. */
public final class SettingsFile {
    private final Path path;
    private byte[] original;

    private SettingsFile(Path path, byte[] original) {
        this.path = path;
        this.original = original;
    }

    public static SettingsFile load(Path path) throws IOException {
        return new SettingsFile(path, contents(path));
    }

    private static byte[] contents(Path path) throws IOException {
        try { return Files.readAllBytes(path); }
        catch (NoSuchFileException ex) { return null; }
    }

    public ServerDocument servers() {
        return original == null ? ServerDocument.empty() : ServerDocument.read(original);
    }

    public Path path() { return path; }

    public byte[] bytes() { return original == null ? null : original.clone(); }

    public void verify() throws IOException {
        if (!Arrays.equals(original, contents(path))) throw conflict();
    }

    private IOException conflict() { return new IOException("File changed: " + path); }

    public void createForEditor() throws IOException {
        if (original==null) {
            byte[] empty=ServerDocument.empty().serialize();
            if (ConfigurationFiles.createAbsent(path,empty)) original=empty;
        }
    }

    public static SettingsFile openServers(Path path) throws IOException {
        var file=load(path);
        file.createForEditor();
        return file;
    }

    public void saveServers(ServerDocument document) throws IOException {
        servers(); // A malformed original may only be repaired in the text editor.
        save(document.serialize());
    }

    public void save(byte[] bytes) throws IOException {
        synchronized (SettingsFile.class) {
            verify();
            if (original == null) {
                if (!ConfigurationFiles.createAbsent(path, bytes)) throw conflict();
            } else {
                Path temp = Files.createTempFile(path.getParent(), ".workmate-", ".tmp");
                try {
                    Files.copy(path, temp, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                    Files.write(temp, bytes);
                    verify();
                    Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } finally { Files.deleteIfExists(temp); }
            }
            original = bytes.clone();
        }
    }
}
