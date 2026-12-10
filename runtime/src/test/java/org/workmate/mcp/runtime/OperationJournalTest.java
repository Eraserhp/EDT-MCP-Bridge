package org.workmate.mcp.runtime;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OperationJournalTest {
    @TempDir Path state;
    private final BridgeSettings settings = new BridgeSettings(5, 1, 1024, 8192, 1, Map.of());
    private final String fingerprint = CanonicalRequest.fingerprint("a", "echo", FixtureProtocol.JSON.readTree("{\"secret\":\"argument-not-journalled\"}"));
    @Test void concurrentAdmissionConflictsAndNoArgumentsOnDisk() throws Exception {
        String id = UUID.randomUUID().toString();
        var executor = Executors.newFixedThreadPool(8);
        try (var journal = new OperationJournal(state)) {
            var calls = new ArrayList<Callable<Boolean>>();
            for (int i = 0; i < 32; i++) calls.add(() -> journal.accept(id, "a", "echo", fingerprint, settings).created());
            int admissions = 0;
            for (var result : executor.invokeAll(calls)) if (result.get()) admissions++;
            assertEquals(1, admissions);
            assertFalse(Files.readString(state.resolve(id + ".record.json")).contains("argument-not-journalled"));
            assertEquals("operation_conflict", assertThrows(ServerRegistry.Fault.class,
                () -> journal.accept(id, "a", "echo", "0".repeat(64), settings)).code);
            assertFalse(journal.accept(id.toUpperCase(java.util.Locale.ROOT), "a", "echo", fingerprint, settings).created());
            assertThrows(java.io.IOException.class, () -> new OperationJournal(state));
        } finally { executor.shutdownNow(); }
    }
    @Test void restartRecoveryRetentionAndPermanentTombstone() throws Exception {
        var clock = new MutableClock();
        String pending = UUID.randomUUID().toString();
        String done = UUID.randomUUID().toString();
        var response = FixtureProtocol.JSON.readTree("{\"content\":[{\"type\":\"text\",\"text\":\"ok\"},{\"type\":\"image\",\"data\":\"AA==\",\"mimeType\":\"image/png\"}],\"structuredContent\":{\"n\":7},\"isError\":false,\"extension\":[true,null]}");
        try (var journal = new OperationJournal(state, clock)) {
            journal.accept(pending, "a", "echo", fingerprint, settings); journal.dispatch(pending);
            journal.accept(done, "a", "echo", fingerprint, settings); journal.dispatch(done);
            journal.complete(done, response, "completed", null);
            assertEquals(response, journal.get(done).path("result"));
        }
        try (var journal = new OperationJournal(state, clock)) {
            assertEquals("unknown", journal.get(pending).path("state").stringValue());
            assertEquals("completed", journal.get(done).path("state").stringValue());
            assertEquals(response, journal.get(done).path("result"));
            clock.millis += 2000;
            assertTrue(journal.get(done).path("result_expired").booleanValue());
            assertEquals("result_expired", journal.get(done).path("result_error").path("code").stringValue());
            assertFalse(Files.exists(state.resolve(done + ".result.json")));
            assertFalse(journal.accept(done, "a", "echo", fingerprint, settings).created());
        }
        try (var journal = new OperationJournal(state, clock)) {
            assertFalse(journal.accept(done, "a", "echo", fingerprint, settings).created());
        }
    }
    @Test void cancellationBeforeDispatchAndLateConfirmedResult() throws Exception {
        try (var journal = new OperationJournal(state)) {
            String before = UUID.randomUUID().toString();
            journal.accept(before, "a", "echo", fingerprint, settings);
            assertEquals("cancelled", journal.cancel(before).path("state").stringValue());
            assertFalse(journal.dispatch(before));
            String after = UUID.randomUUID().toString();
            journal.accept(after, "a", "echo", fingerprint, settings); journal.dispatch(after);
            assertEquals("unknown", journal.cancel(after).path("state").stringValue());
            journal.complete(after, FixtureProtocol.JSON.readTree("{\"content\":[],\"isError\":false}"), "completed", null);
            assertEquals("completed", journal.get(after).path("state").stringValue());
            assertTrue(journal.get(after).path("cancel_requested").booleanValue());
        }
    }
    @Test void fileDeliveryLimitAndMissingResultNeverReadmit() throws Exception {
        try (var journal = new OperationJournal(state)) {
            String id = UUID.randomUUID().toString();
            journal.accept(id, "a", "echo", fingerprint, settings); journal.dispatch(id);
            var response = FixtureProtocol.JSON.valueToTree(Map.of("content", java.util.List.of(Map.of("type", "text", "text", "я".repeat(1500)))));
            journal.complete(id, response, "completed", null);
            assertTrue(journal.get(id).path("truncated").booleanValue());
            Path path = Path.of(journal.get(id).path("result_path").stringValue());
            assertEquals(response, FixtureProtocol.JSON.readTree(Files.readAllBytes(path)));
            Files.delete(path);
            assertEquals("result_missing", journal.get(id).path("result_error").path("code").stringValue());
            assertFalse(journal.accept(id, "a", "echo", fingerprint, settings).created());
            String large = UUID.randomUUID().toString();
            journal.accept(large, "a", "echo", fingerprint, settings); journal.dispatch(large);
            journal.complete(large, FixtureProtocol.JSON.valueToTree(Map.of("text", "x".repeat(10000))), "completed", null);
            assertEquals("result_too_large", journal.get(large).path("error").path("code").stringValue());
        }
    }
    static final class MutableClock extends Clock {
        long millis = 100000;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis); }
        @Override public long millis() { return millis; }
    }
}
