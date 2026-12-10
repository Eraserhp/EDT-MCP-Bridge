package org.workmate.mcp.runtime;

/** Production injects Eclipse Jobs; standalone executors are for tests. */
public interface OperationScheduler extends AutoCloseable {
    void schedule(String name, Runnable work, long delayMillis);
    @Override void close();
    static OperationScheduler forTests() {
        var executor = java.util.concurrent.Executors.newScheduledThreadPool(8, runnable -> {
            var thread = new Thread(runnable, "mcp-bridge-test-job"); thread.setDaemon(true); return thread;
        });
        return new OperationScheduler() {
            @Override public void schedule(String name, Runnable work, long delayMillis) {
                executor.schedule(work, delayMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
            @Override public void close() { executor.shutdownNow(); }
        };
    }
}
