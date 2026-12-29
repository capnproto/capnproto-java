package org.capnproto;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class RpcContextTest {
    // Latches coordinate concurrency. Timeouts only bound failures.
    private static final long TIMEOUT_SECONDS = 10;

    private static final class Fixture {
        final Queue<Throwable> failures = new ConcurrentLinkedQueue<>();
        final RpcContext context = new RpcContext(
                (thread, failure) -> failures.add(failure));

        void verify() {
            assertTrue(failures.isEmpty(), "Unexpected task failures: " + failures);
            assertThrows(IllegalStateException.class, context::requireInContext);
        }
    }

    @Test
    public void rejectsNullHandler() {
        assertThrows(NullPointerException.class, () -> new RpcContext(null));
    }

    @Test
    public void rejectsNullTasksWithoutDraining() {
        var f = new Fixture();
        var ran = new AtomicBoolean();
        f.context.executeLater(() -> ran.set(true));
        assertThrows(NullPointerException.class, () -> f.context.execute(null));
        assertThrows(NullPointerException.class, () -> f.context.executeLater(null));
        assertFalse(ran.get(), "Invalid submission drained pending work");
        f.context.drain();
        assertTrue(ran.get(), "Pending work was lost");
        f.verify();
    }

    @Test
    public void emptyDrainReleasesOwnership() {
        var f = new Fixture();
        f.context.drain();
        f.context.drain();
        f.verify();
    }

    @Test
    public void idleExecuteRunsOnCaller() {
        var f = new Fixture();
        var caller = Thread.currentThread();
        var ran = new AtomicBoolean();
        f.context.execute(() -> {
            f.context.requireInContext();
            assertSame(caller, Thread.currentThread());
            ran.set(true);
        });
        assertTrue(ran.get(), "Idle execute did not run the task");
        f.verify();
    }

    @Test
    public void executeLaterWaitsForDrain() {
        var f = new Fixture();
        var trace = new ArrayList<Integer>();
        f.context.executeLater(() -> trace.add(1));
        f.context.executeLater(() -> trace.add(2));
        assertTrue(trace.isEmpty(), "executeLater ran work in an idle context");
        f.context.drain();
        assertEquals(List.of(1, 2), trace);
        f.context.drain();
        assertEquals(List.of(1, 2), trace);
        f.verify();
    }

    @Test
    public void executeDrainsEarlierTasksInOrder() {
        var f = new Fixture();
        var trace = new ArrayList<Integer>();
        f.context.executeLater(() -> trace.add(1));
        f.context.executeLater(() -> trace.add(2));
        f.context.execute(() -> trace.add(3));
        assertEquals(List.of(1, 2, 3), trace);
        f.verify();
    }

    @Test
    public void nestedExecuteAndDrainDoNotReenter() {
        var f = new Fixture();
        var trace = new ArrayList<String>();
        f.context.executeLater(() -> {
            trace.add("outer start");
            f.context.execute(() -> trace.add("nested"));
            f.context.drain();
            assertEquals(List.of("outer start"), trace);
            f.context.requireInContext();
            trace.add("outer end");
        });
        f.context.executeLater(() -> trace.add("already queued"));
        f.context.drain();
        assertEquals(List.of("outer start", "outer end", "already queued", "nested"), trace);
        f.verify();
    }

    @Test
    public void nestedExecuteLaterRunsWithoutAnotherDrain() {
        var f = new Fixture();
        var trace = new ArrayList<Integer>();
        f.context.execute(() -> {
            f.context.executeLater(() -> trace.add(2));
            trace.add(1);
        });
        assertEquals(List.of(1, 2), trace);
        f.verify();
    }

    @Test
    public void completedFutureCannotInterruptCurrentTask() {
        var f = new Fixture();
        var trace = new ArrayList<String>();
        var done = new CompletableFuture<java.lang.Void>();
        f.context.execute(() -> {
            CompletableFuture.completedFuture("capability").thenAcceptAsync(value -> {
                f.context.requireInContext();
                trace.add("Resolve");
                done.complete(null);
            }, f.context);
            assertFalse(done.isDone(), "Completed future interrupted publication");
            trace.add("Return");
            trace.add("bookkeeping");
        });
        assertTrue(done.isDone(), "Continuation was not drained");
        assertEquals(List.of("Return", "bookkeeping", "Resolve"), trace);
        f.verify();
    }

    @Test
    public void futureCallbackFailureBelongsToItsStage() {
        var f = new Fixture();
        var failure = new IllegalArgumentException("callback failed");
        var done = CompletableFuture.completedFuture("value").thenApplyAsync(value -> {
            f.context.requireInContext();
            throw failure;
        }, f.context);
        assertTrue(done.isDone(), "Continuation was not run");
        assertSame(failure, assertThrows(CompletionException.class, done::join).getCause());
        f.verify();
    }

    @Test
    public void differentContextsAreIndependent() {
        var first = new Fixture();
        var second = new Fixture();
        var trace = new ArrayList<String>();
        first.context.execute(() -> {
            assertThrows(IllegalStateException.class, second.context::requireInContext);
            trace.add("first start");
            second.context.execute(() -> {
                first.context.requireInContext();
                second.context.requireInContext();
                trace.add("second");
                first.context.execute(() -> trace.add("back to first"));
            });
            assertThrows(IllegalStateException.class, second.context::requireInContext);
            trace.add("first end");
        });
        assertEquals(List.of("first start", "second", "first end", "back to first"), trace);
        first.verify();
        second.verify();
    }

    @Test
    public void taskFailuresAreReportedAndDrainContinues() {
        var trace = new ArrayList<String>();
        var failures = new ArrayList<Throwable>();
        var caller = Thread.currentThread();
        var context = new RpcContext((thread, failure) -> {
            assertSame(caller, thread);
            failures.add(failure);
            trace.add("reported");
        });
        var exception = new IllegalStateException("task failed");
        var error = new AssertionError("task error");
        context.executeLater(() -> { throw exception; });
        context.executeLater(() -> trace.add("middle"));
        context.executeLater(() -> { throw error; });
        context.executeLater(() -> trace.add("last"));
        context.drain();
        assertEquals(List.of(exception, error), failures);
        assertEquals(List.of("reported", "middle", "reported", "last"), trace);
        assertThrows(IllegalStateException.class, context::requireInContext);
    }

    @Test
    public void handlerMayEnqueueWithoutReentry() {
        var trace = new ArrayList<String>();
        var reference = new AtomicReference<RpcContext>();
        var context = new RpcContext((thread, failure) -> {
            var owner = reference.get();
            owner.requireInContext();
            trace.add("handler start");
            owner.execute(() -> trace.add("from handler"));
            owner.drain();
            assertEquals(List.of("handler start"), trace);
            trace.add("handler end");
        });
        reference.set(context);
        context.executeLater(() -> { throw new IllegalStateException("failure"); });
        context.executeLater(() -> trace.add("queued"));
        context.drain();
        assertEquals(List.of("handler start", "handler end", "queued", "from handler"), trace);
        assertThrows(IllegalStateException.class, context::requireInContext);
    }

    @Test
    public void throwingHandlerReleasesOwnership() {
        checkThrowingHandler(new IllegalStateException("handler failed"));
    }

    @Test
    public void handlerErrorAlsoReleasesOwnership() {
        checkThrowingHandler(new AssertionError("handler error"));
    }

    private static void checkThrowingHandler(Throwable handlerFailure) {
        var original = new IllegalArgumentException("task failed");
        var ran = new AtomicBoolean();
        var context = new RpcContext((thread, failure) -> {
            assertSame(original, failure);
            if (handlerFailure instanceof Error) {
                throw (Error) handlerFailure;
            }
            throw (RuntimeException) handlerFailure;
        });
        context.executeLater(() -> { throw original; });
        context.executeLater(() -> ran.set(true));
        assertSame(handlerFailure, assertThrows(Throwable.class, context::drain));
        assertFalse(ran.get(), "Drain continued after its error handler threw");
        assertThrows(IllegalStateException.class, context::requireInContext);
        context.drain();
        assertTrue(ran.get(), "Handler failure stranded the remaining work permanently");
        assertThrows(IllegalStateException.class, context::requireInContext);
    }

    @Test
    public void longTaskChainDoesNotRecurse() {
        var f = new Fixture();
        int limit = 100_000;
        var count = new int[1];
        var depth = new int[1];
        Runnable chain = new Runnable() {
            @Override
            public void run() {
                assertEquals(1, ++depth[0]);
                try {
                    if (++count[0] < limit) {
                        f.context.execute(this);
                    }
                } finally {
                    --depth[0];
                }
            }
        };
        f.context.execute(chain);
        assertEquals(limit, count[0]);
        assertEquals(0, depth[0]);
        f.verify();
    }

    @Test
    public void interruptedCallerRemainsInterrupted() {
        var f = new Fixture();
        try {
            Thread.currentThread().interrupt();
            f.context.execute(() -> assertTrue(Thread.currentThread().isInterrupted(), "Interrupt was cleared"));
            assertTrue(Thread.currentThread().isInterrupted(), "Drain changed the interrupt flag");
        } finally {
            Thread.interrupted();
        }
        f.verify();
    }

    @Test
    public void busyContextRejectsOtherThreadOwnership() throws Exception {
        var f = new Fixture();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = workers(1);
        try {
            var drain = pool.submit(() -> f.context.execute(() -> {
                f.context.requireInContext();
                entered.countDown();
                await(release);
                f.context.requireInContext();
            }));
            await(entered);
            assertThrows(IllegalStateException.class, f.context::requireInContext);
            f.context.drain();
            assertFalse(drain.isDone(), "Concurrent drain did not return while the owner was busy");
            release.countDown();
            finish(drain);
        } finally {
            release.countDown();
            stop(pool);
        }
        f.verify();
    }

    @Test
    public void concurrentExecuteDoesNotWaitOrRunInParallel() throws Exception {
        var f = new Fixture();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var owner = new AtomicReference<Thread>();
        var trace = new ArrayList<Integer>();
        var pool = workers(1);
        try {
            var drain = pool.submit(() -> f.context.execute(() -> {
                owner.set(Thread.currentThread());
                entered.countDown();
                await(release);
                trace.add(1);
            }));
            await(entered);
            f.context.execute(() -> {
                assertSame(owner.get(), Thread.currentThread());
                trace.add(2);
            });
            assertTrue(trace.isEmpty(), "Submission ran alongside the current task");
            f.context.executeLater(() -> trace.add(3));
            release.countDown();
            finish(drain);
            assertEquals(List.of(1, 2, 3), trace);
        } finally {
            release.countDown();
            stop(pool);
        }
        f.verify();
    }

    @Test
    public void completionOnAnotherThreadQueuesBehindOwner() throws Exception {
        var f = new Fixture();
        var source = new CompletableFuture<String>();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var trace = new ArrayList<String>();
        var pool = workers(1);
        var continuation = source.thenAcceptAsync(value -> {
            f.context.requireInContext();
            trace.add(value);
        }, f.context);
        try {
            var drain = pool.submit(() -> f.context.execute(() -> {
                entered.countDown();
                await(release);
                trace.add("current task");
            }));
            await(entered);
            source.complete("continuation");
            assertFalse(continuation.isDone(), "External completion interrupted the owner");
            release.countDown();
            finish(drain);
            finish(continuation);
            assertEquals(List.of("current task", "continuation"), trace);
        } finally {
            release.countDown();
            stop(pool);
        }
        f.verify();
    }

    @Test
    public void ownershipCanMoveBetweenThreads() throws Exception {
        var f = new Fixture();
        var firstThread = Thread.currentThread();
        var secondThread = new AtomicReference<Thread>();
        var value = new int[1];
        var pool = workers(1);
        f.context.execute(() -> value[0] = 41);
        try {
            finish(pool.submit(() -> f.context.execute(() -> {
                f.context.requireInContext();
                secondThread.set(Thread.currentThread());
                assertEquals(41, value[0]);
                ++value[0];
            })));
            f.context.execute(() -> assertEquals(42, value[0]));
            assertNotSame(firstThread, secondThread.get(), "Ownership never moved to another thread");
        } finally {
            stop(pool);
        }
        f.verify();
    }

    @Test
    public void concurrentSubmissionsAreExactlyOnceAndOrdered() throws Exception {
        var f = new Fixture();
        int producers = 6;
        int perProducer = 2_000;
        var start = new CountDownLatch(1);
        var ready = new CountDownLatch(producers);
        var seen = new AtomicIntegerArray(producers * perProducer);
        var active = new AtomicInteger();
        var next = new int[producers];
        var completed = new int[1];
        var pool = workers(producers);
        var submissions = new ArrayList<Future<?>>();
        try {
            for (int producer = 0; producer < producers; ++producer) {
                final int id = producer;
                submissions.add(pool.submit(() -> {
                    ready.countDown();
                    await(start);
                    for (int sequence = 0; sequence < perProducer; ++sequence) {
                        final int seq = sequence;
                        f.context.execute(() -> {
                            assertEquals(1, active.incrementAndGet());
                            try {
                                f.context.requireInContext();
                                assertEquals(seq, next[id]++);
                                assertEquals(1, seen.incrementAndGet(id * perProducer + seq));
                                ++completed[0];
                            } finally {
                                active.decrementAndGet();
                            }
                        });
                    }
                }));
            }
            await(ready);
            start.countDown();
            for (var submission : submissions) {
                finish(submission);
            }
            // Do not drain here: that would hide a stranded-task handoff bug.
            assertEquals(producers * perProducer, completed[0]);
            assertEquals(0, active.get());
            for (int i = 0; i < seen.length(); ++i) {
                assertEquals(1, seen.get(i));
            }
        } finally {
            start.countDown();
            stop(pool);
        }
        f.verify();
    }

    @Test
    public void submissionAfterEmptyPollIsNotStranded() throws Exception {
        var f = new Fixture();
        var sawEmpty = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pause = new AtomicBoolean(true);
        var trace = new ArrayList<Integer>();
        var queue = new ConcurrentLinkedQueue<Runnable>() {
            @Override
            public Runnable poll() {
                var task = super.poll();
                if (task == null && pause.compareAndSet(true, false)) {
                    sawEmpty.countDown();
                    await(release);
                }
                return task;
            }
        };
        installQueue(f.context, queue);
        var pool = workers(1);
        try {
            var drain = pool.submit(() -> f.context.execute(() -> trace.add(1)));
            await(sawEmpty);
            // The owner has found no work, but has not relinquished ownership yet.
            f.context.execute(() -> trace.add(2));
            assertEquals(List.of(1), trace);
            release.countDown();
            finish(drain);
            assertEquals(List.of(1, 2), trace);
            assertTrue(queue.isEmpty(), "Submitted work was stranded without a drainer");
        } finally {
            release.countDown();
            stop(pool);
        }
        f.verify();
    }

    @Test
    public void oldDrainerDoesNotStealAnotherThreadsOwnership() throws Exception {
        var f = new Fixture();
        var releasedOwnership = new CountDownLatch(1);
        var resumeFirst = new CountDownLatch(1);
        var secondRunning = new CountDownLatch(1);
        var resumeSecond = new CountDownLatch(1);
        var pause = new AtomicBoolean(true);
        var trace = new ArrayList<Integer>();
        var queue = new ConcurrentLinkedQueue<Runnable>() {
            @Override
            public boolean isEmpty() {
                if (pause.compareAndSet(true, false)) {
                    releasedOwnership.countDown();
                    await(resumeFirst);
                }
                return super.isEmpty();
            }
        };
        installQueue(f.context, queue);
        var pool = workers(2);
        try {
            var first = pool.submit(() -> f.context.execute(() -> trace.add(1)));
            await(releasedOwnership);
            var second = pool.submit(() -> f.context.execute(() -> {
                f.context.requireInContext();
                secondRunning.countDown();
                await(resumeSecond);
                f.context.requireInContext();
                trace.add(2);
            }));
            await(secondRunning);
            f.context.executeLater(() -> trace.add(3));
            resumeFirst.countDown();
            finish(first);
            assertEquals(List.of(1), trace);
            resumeSecond.countDown();
            finish(second);
            assertEquals(List.of(1, 2, 3), trace);
        } finally {
            resumeFirst.countDown();
            resumeSecond.countDown();
            stop(pool);
        }
        f.verify();
    }

    private static void installQueue(RpcContext context, Queue<Runnable> queue)
            throws ReflectiveOperationException {
        // Instrument only the queue in race tests; keep test hooks out of production code.
        Field field = RpcContext.class.getDeclaredField("queue");
        field.setAccessible(true);
        field.set(context, queue);
    }

    private static ExecutorService workers(int count) {
        return Executors.newFixedThreadPool(count, runnable -> {
            var thread = new Thread(runnable, "rpc-context-test");
            thread.setDaemon(true);
            return thread;
        });
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "Timed out waiting for a test checkpoint");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while awaiting a test checkpoint", failure);
        }
    }

    private static void finish(Future<?> future) throws Exception {
        future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private static void stop(ExecutorService pool) {
        pool.shutdownNow();
        try {
            assertTrue(pool.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS), "Test workers did not terminate");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while stopping test workers", failure);
        }
    }
}
