package org.workmate.mcp.runtime;

import java.nio.file.Path;
import java.util.Map;

/** A deliberate crash after forced dispatch registration, with no shutdown hook. */
public class JournalCrashFixtureMain {
    public static void main(String[] args) throws Exception {
        try (var journal = new OperationJournal(Path.of(args[0]))) {
            var settings = new BridgeSettings(5, 1, 1024, 8192, 60, Map.of());
            journal.accept(args[1], "a", "echo", "1".repeat(64), settings);
            journal.dispatch(args[1]);
            // halt bypasses resource cleanup to exercise recovery after a crash.
            Runtime.getRuntime().halt(0);
        }
    }
}
