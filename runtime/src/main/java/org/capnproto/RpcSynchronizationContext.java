package org.capnproto;

import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Serializes short tasks without owning a thread or permitting reentrant execution.
 *
 * <p>Submissions are thread-safe. Tasks run in queue order, with a happens-before
 * relationship between successive tasks, but may run on different draining threads.
 * Concurrent submissions have the order established by the queue. This does not
 * make objects accessed outside the context thread-safe.
 *
 * <p>A task submitted to this context from one of its tasks runs after the current
 * task returns. Different contexts are independent and may execute inside each
 * other. Tasks must not block waiting for work queued to the same context.
 */
final class RpcSynchronizationContext implements Executor {
    private final Queue<Runnable> queue = new ConcurrentLinkedQueue<>();
    private final AtomicReference<Thread> drainingThread = new AtomicReference<>();
    private final Thread.UncaughtExceptionHandler exceptionHandler;

    /**
     * Creates a context. Task failures, including Errors, are passed to the handler
     * on the draining thread before the next task runs. The handler should not throw.
     * If it does, its failure escapes the drain and pending work requires another drain.
     * Unlike a thread's uncaught-exception handler, a returning handler does not end
     * the draining thread.
     */
    RpcSynchronizationContext(Thread.UncaughtExceptionHandler exceptionHandler) {
        this.exceptionHandler = Objects.requireNonNull(exceptionHandler, "exceptionHandler");
    }

    /**
     * Queues a task and attempts to drain. An idle context may run it before this
     * method returns; a busy context leaves it to its current drainer. Previously
     * queued work runs first. Do not call this while holding a lock needed by tasks.
     *
     * @throws NullPointerException if task is null
     */
    @Override
    public void execute(Runnable task) {
        executeLater(task);
        drain();
    }

    /**
     * Queues a task without starting a drain. An existing drainer may pick it up
     * immediately; otherwise a later execute() or drain() is required. Enqueuing
     * under an external lock does not prevent another thread from running the task.
     *
     * @throws NullPointerException if task is null
     */
    void executeLater(Runnable task) {
        queue.add(Objects.requireNonNull(task, "task"));
    }

    /**
     * Runs queued tasks on this thread if the context is idle. Concurrent or nested
     * calls return without waiting. Tasks run without holding a queue lock. If the
     * handler throws, ownership is released but remaining tasks are not discarded.
     */
    void drain() {
        var current = Thread.currentThread();
        while (drainingThread.compareAndSet(null, current)) {
            try {
                Runnable task;
                while ((task = queue.poll()) != null) {
                    try {
                        task.run();
                    }
                    catch (Throwable failure) {
                        exceptionHandler.uncaughtException(current, failure);
                    }
                }
            }
            finally {
                drainingThread.set(null);
            }

            // A producer may have seen the old owner after poll() found an empty queue.
            if (queue.isEmpty()) {
                return;
            }
        }
    }

    /**
     * Checks execution ownership, not fixed thread affinity. The same thread is
     * outside this context again when its drain finishes.
     *
     * @throws IllegalStateException if this thread is not draining this context
     */
    void requireInContext() {
        if (Thread.currentThread() != drainingThread.get()) {
            throw new IllegalStateException("Not executing in this RPC synchronization context");
        }
    }
}
