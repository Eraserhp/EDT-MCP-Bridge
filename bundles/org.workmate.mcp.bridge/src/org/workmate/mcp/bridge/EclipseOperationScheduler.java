package org.workmate.mcp.bridge;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.core.runtime.jobs.Job;
import org.workmate.mcp.runtime.OperationScheduler;

/** All network and long-running operations execute in system Jobs, outside SWT. */
final class EclipseOperationScheduler implements OperationScheduler {
    private final Set<Job> pending = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<Job, Thread> running = new ConcurrentHashMap<>();
    private boolean closed;
    @Override public synchronized void schedule(String name, Runnable work, long delayMillis) {
        if (closed) throw new IllegalStateException("bridge_stopped");
        Job[] holder = new Job[1];
        Job job = Job.create("MCP Bridge " + name, monitor -> {
            Job current = holder[0];
            running.put(current, Thread.currentThread());
            try { if (!monitor.isCanceled()) work.run(); }
            finally { running.remove(current); pending.remove(current); }
        });
        holder[0] = job; job.setSystem(true); pending.add(job); job.schedule(delayMillis);
    }
    @Override public synchronized void close() {
        closed = true;
        pending.forEach(Job::cancel);
        running.values().forEach(thread -> { if (thread != Thread.currentThread()) thread.interrupt(); });
        pending.clear();
    }
}
