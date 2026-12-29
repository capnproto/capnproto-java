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

/**
 * Shared by JUnit and a JDK-only runner, so the exact same checks can run without Maven.
 * Concurrency is coordinated with latches; timeouts are failure bounds, not scheduling.
 */
final class RpcSynchronizationContextChecks {
    private static final long TIMEOUT_SECONDS = 10;

    @FunctionalInterface
    interface Action {
        void run() throws Exception;
    }

    static final class Check {
        final String name;
        final Action action;

        Check(String name, Action action) {
            this.name = name;
            this.action = action;
        }
    }

    private static final class Fixture {
        final Queue<Throwable> failures = new ConcurrentLinkedQueue<>();
        final RpcSynchronizationContext context = new RpcSynchronizationContext(
                (thread, failure) -> failures.add(failure));

        void verify() {
            check(failures.isEmpty(), "Unexpected task failures: " + failures);
            expect(IllegalStateException.class, context::requireInContext);
        }
    }

    static List<Check> all() {
        return List.of(
                new Check("rejectsNullHandler", RpcSynchronizationContextChecks::rejectsNullHandler),
                new Check("rejectsNullTasksWithoutDraining", RpcSynchronizationContextChecks::rejectsNullTasksWithoutDraining),
                new Check("emptyDrainReleasesOwnership", RpcSynchronizationContextChecks::emptyDrainReleasesOwnership),
                new Check("idleExecuteRunsOnCaller", RpcSynchronizationContextChecks::idleExecuteRunsOnCaller),
                new Check("executeLaterWaitsForDrain", RpcSynchronizationContextChecks::executeLaterWaitsForDrain),
                new Check("executeDrainsEarlierTasksInOrder", RpcSynchronizationContextChecks::executeDrainsEarlierTasksInOrder),
                new Check("nestedExecuteAndDrainDoNotReenter", RpcSynchronizationContextChecks::nestedExecuteAndDrainDoNotReenter),
                new Check("nestedExecuteLaterRunsWithoutAnotherDrain", RpcSynchronizationContextChecks::nestedExecuteLaterRunsWithoutAnotherDrain),
                new Check("completedFutureCannotInterruptCurrentTask", RpcSynchronizationContextChecks::completedFutureCannotInterruptCurrentTask),
                new Check("futureCallbackFailureBelongsToItsStage", RpcSynchronizationContextChecks::futureCallbackFailureBelongsToItsStage),
                new Check("differentContextsAreIndependent", RpcSynchronizationContextChecks::differentContextsAreIndependent),
                new Check("taskFailuresAreReportedAndDrainContinues", RpcSynchronizationContextChecks::taskFailuresAreReportedAndDrainContinues),
                new Check("handlerMayEnqueueWithoutReentry", RpcSynchronizationContextChecks::handlerMayEnqueueWithoutReentry),
                new Check("throwingHandlerReleasesOwnership", RpcSynchronizationContextChecks::throwingHandlerReleasesOwnership),
                new Check("handlerErrorAlsoReleasesOwnership", RpcSynchronizationContextChecks::handlerErrorAlsoReleasesOwnership),
                new Check("longTaskChainDoesNotRecurse", RpcSynchronizationContextChecks::longTaskChainDoesNotRecurse),
                new Check("interruptedCallerRemainsInterrupted", RpcSynchronizationContextChecks::interruptedCallerRemainsInterrupted),
                new Check("busyContextRejectsOtherThreadOwnership", RpcSynchronizationContextChecks::busyContextRejectsOtherThreadOwnership),
                new Check("concurrentExecuteDoesNotWaitOrRunInParallel", RpcSynchronizationContextChecks::concurrentExecuteDoesNotWaitOrRunInParallel),
                new Check("completionOnAnotherThreadQueuesBehindOwner", RpcSynchronizationContextChecks::completionOnAnotherThreadQueuesBehindOwner),
                new Check("ownershipCanMoveBetweenThreads", RpcSynchronizationContextChecks::ownershipCanMoveBetweenThreads),
                new Check("concurrentSubmissionsAreExactlyOnceAndOrdered", RpcSynchronizationContextChecks::concurrentSubmissionsAreExactlyOnceAndOrdered),
                new Check("submissionAfterEmptyPollIsNotStranded", RpcSynchronizationContextChecks::submissionAfterEmptyPollIsNotStranded),
                new Check("oldDrainerDoesNotStealAnotherThreadsOwnership", RpcSynchronizationContextChecks::oldDrainerDoesNotStealAnotherThreadsOwnership));
    }

    private static void rejectsNullHandler() {
        expect(NullPointerException.class, () -> new RpcSynchronizationContext(null));
    }

    private static void rejectsNullTasksWithoutDraining() {
        var f = new Fixture();
        var ran = new AtomicBoolean();
        f.context.executeLater(() -> ran.set(true));
        expect(NullPointerException.class, () -> f.context.execute(null));
        expect(NullPointerException.class, () -> f.context.executeLater(null));
        check(!ran.get(), "Invalid submission drained pending work");
        f.context.drain();
        check(ran.get(), "Pending work was lost");
        f.verify();
    }

    private static void emptyDrainReleasesOwnership() {
        var f = new Fixture();
        f.context.drain();
        f.context.drain();
        f.verify();
    }

    private static void idleExecuteRunsOnCaller() {
        var f = new Fixture();
        var caller = Thread.currentThread();
        var ran = new AtomicBoolean();
        f.context.execute(() -> {
            f.context.requireInContext();
            same(caller, Thread.currentThread());
            ran.set(true);
        });
        check(ran.get(), "Idle execute did not run the task");
        f.verify();
    }

    private static void executeLaterWaitsForDrain() {
        var f = new Fixture();
        var trace = new ArrayList<Integer>();
        f.context.executeLater(() -> trace.add(1));
        f.context.executeLater(() -> trace.add(2));
        check(trace.isEmpty(), "executeLater ran work in an idle context");
        f.context.drain();
        equal(List.of(1, 2), trace);
        f.context.drain();
        equal(List.of(1, 2), trace);
        f.verify();
    }

    private static void executeDrainsEarlierTasksInOrder() {
        var f = new Fixture();
        var trace = new ArrayList<Integer>();
        f.context.executeLater(() -> trace.add(1));
        f.context.executeLater(() -> trace.add(2));
        f.context.execute(() -> trace.add(3));
        equal(List.of(1, 2, 3), trace);
        f.verify();
    }

    private static void nestedExecuteAndDrainDoNotReenter() {
        var f = new Fixture();
        var trace = new ArrayList<String>();
        f.context.executeLater(() -> {
            trace.add("outer start");
            f.context.execute(() -> trace.add("nested"));
            f.context.drain();
            equal(List.of("outer start"), trace);
            f.context.requireInContext();
            trace.add("outer end");
        });
        f.context.executeLater(() -> trace.add("already queued"));
        f.context.drain();
        equal(List.of("outer start", "outer end", "already queued", "nested"), trace);
        f.verify();
    }

    private static void nestedExecuteLaterRunsWithoutAnotherDrain() {
        var f = new Fixture();
        var trace = new ArrayList<Integer>();
        f.context.execute(() -> {
            f.context.executeLater(() -> trace.add(2));
            trace.add(1);
        });
        equal(List.of(1, 2), trace);
        f.verify();
    }

    private static void completedFutureCannotInterruptCurrentTask() {
        var f = new Fixture();
        var trace = new ArrayList<String>();
        var done = new CompletableFuture<java.lang.Void>();
        f.context.execute(() -> {
            CompletableFuture.completedFuture("capability").thenAcceptAsync(value -> {
                f.context.requireInContext();
                trace.add("Resolve");
                done.complete(null);
            }, f.context);
            check(!done.isDone(), "Completed future interrupted publication");
            trace.add("Return");
            trace.add("bookkeeping");
        });
        check(done.isDone(), "Continuation was not drained");
        equal(List.of("Return", "bookkeeping", "Resolve"), trace);
        f.verify();
    }

    private static void futureCallbackFailureBelongsToItsStage() {
        var f = new Fixture();
        var failure = new IllegalArgumentException("callback failed");
        var done = CompletableFuture.completedFuture("value").thenApplyAsync(value -> {
            f.context.requireInContext();
            throw failure;
        }, f.context);
        check(done.isDone(), "Continuation was not run");
        same(failure, expect(CompletionException.class, done::join).getCause());
        f.verify();
    }

    private static void differentContextsAreIndependent() {
        var first = new Fixture();
        var second = new Fixture();
        var trace = new ArrayList<String>();
        first.context.execute(() -> {
            expect(IllegalStateException.class, second.context::requireInContext);
            trace.add("first start");
            second.context.execute(() -> {
                first.context.requireInContext();
                second.context.requireInContext();
                trace.add("second");
                first.context.execute(() -> trace.add("back to first"));
            });
            expect(IllegalStateException.class, second.context::requireInContext);
            trace.add("first end");
        });
        equal(List.of("first start", "second", "first end", "back to first"), trace);
        first.verify();
        second.verify();
    }

    private static void taskFailuresAreReportedAndDrainContinues() {
        var trace = new ArrayList<String>();
        var failures = new ArrayList<Throwable>();
        var caller = Thread.currentThread();
        var context = new RpcSynchronizationContext((thread, failure) -> {
            same(caller, thread);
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
        equal(List.of(exception, error), failures);
        equal(List.of("reported", "middle", "reported", "last"), trace);
        expect(IllegalStateException.class, context::requireInContext);
    }

    private static void handlerMayEnqueueWithoutReentry() {
        var trace = new ArrayList<String>();
        var reference = new AtomicReference<RpcSynchronizationContext>();
        var context = new RpcSynchronizationContext((thread, failure) -> {
            var owner = reference.get();
            owner.requireInContext();
            trace.add("handler start");
            owner.execute(() -> trace.add("from handler"));
            owner.drain();
            equal(List.of("handler start"), trace);
            trace.add("handler end");
        });
        reference.set(context);
        context.executeLater(() -> { throw new IllegalStateException("failure"); });
        context.executeLater(() -> trace.add("queued"));
        context.drain();
        equal(List.of("handler start", "handler end", "queued", "from handler"), trace);
        expect(IllegalStateException.class, context::requireInContext);
    }

    private static void throwingHandlerReleasesOwnership() {
        checkThrowingHandler(new IllegalStateException("handler failed"));
    }

    private static void handlerErrorAlsoReleasesOwnership() {
        checkThrowingHandler(new AssertionError("handler error"));
    }

    private static void checkThrowingHandler(Throwable handlerFailure) {
        var original = new IllegalArgumentException("task failed");
        var ran = new AtomicBoolean();
        var context = new RpcSynchronizationContext((thread, failure) -> {
            same(original, failure);
            if (handlerFailure instanceof Error) {
                throw (Error) handlerFailure;
            }
            throw (RuntimeException) handlerFailure;
        });
        context.executeLater(() -> { throw original; });
        context.executeLater(() -> ran.set(true));
        same(handlerFailure, expect(Throwable.class, context::drain));
        check(!ran.get(), "Drain continued after its error handler threw");
        expect(IllegalStateException.class, context::requireInContext);
        context.drain();
        check(ran.get(), "Handler failure stranded the remaining work permanently");
        expect(IllegalStateException.class, context::requireInContext);
    }

    private static void longTaskChainDoesNotRecurse() {
        var f = new Fixture();
        int limit = 100_000;
        var count = new int[1];
        var depth = new int[1];
        Runnable chain = new Runnable() {
            @Override
            public void run() {
                equal(1, ++depth[0]);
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
        equal(limit, count[0]);
        equal(0, depth[0]);
        f.verify();
    }

    private static void interruptedCallerRemainsInterrupted() {
        var f = new Fixture();
        try {
            Thread.currentThread().interrupt();
            f.context.execute(() -> check(Thread.currentThread().isInterrupted(), "Interrupt was cleared"));
            check(Thread.currentThread().isInterrupted(), "Drain changed the interrupt flag");
        } finally {
            Thread.interrupted();
        }
        f.verify();
    }

    private static void busyContextRejectsOtherThreadOwnership() throws Exception {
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
            expect(IllegalStateException.class, f.context::requireInContext);
            f.context.drain();
            check(!drain.isDone(), "Concurrent drain did not return while the owner was busy");
            release.countDown();
            finish(drain);
        } finally {
            release.countDown();
            stop(pool);
        }
        f.verify();
    }

    private static void concurrentExecuteDoesNotWaitOrRunInParallel() throws Exception {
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
                same(owner.get(), Thread.currentThread());
                trace.add(2);
            });
            check(trace.isEmpty(), "Submission ran alongside the current task");
            f.context.executeLater(() -> trace.add(3));
            release.countDown();
            finish(drain);
            equal(List.of(1, 2, 3), trace);
        } finally {
            release.countDown();
            stop(pool);
        }
        f.verify();
    }

    private static void completionOnAnotherThreadQueuesBehindOwner() throws Exception {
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
            check(!continuation.isDone(), "External completion interrupted the owner");
            release.countDown();
            finish(drain);
            finish(continuation);
            equal(List.of("current task", "continuation"), trace);
        } finally {
            release.countDown();
            stop(pool);
        }
        f.verify();
    }

    private static void ownershipCanMoveBetweenThreads() throws Exception {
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
                equal(41, value[0]);
                ++value[0];
            })));
            f.context.execute(() -> equal(42, value[0]));
            check(firstThread != secondThread.get(), "Ownership never moved to another thread");
        } finally {
            stop(pool);
        }
        f.verify();
    }

    private static void concurrentSubmissionsAreExactlyOnceAndOrdered() throws Exception {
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
                            equal(1, active.incrementAndGet());
                            try {
                                f.context.requireInContext();
                                equal(seq, next[id]++);
                                equal(1, seen.incrementAndGet(id * perProducer + seq));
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
            equal(producers * perProducer, completed[0]);
            equal(0, active.get());
            for (int i = 0; i < seen.length(); ++i) {
                equal(1, seen.get(i));
            }
        } finally {
            start.countDown();
            stop(pool);
        }
        f.verify();
    }

    private static void submissionAfterEmptyPollIsNotStranded() throws Exception {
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
            equal(List.of(1), trace);
            release.countDown();
            finish(drain);
            equal(List.of(1, 2), trace);
            check(queue.isEmpty(), "Submitted work was stranded without a drainer");
        } finally {
            release.countDown();
            stop(pool);
        }
        f.verify();
    }

    private static void oldDrainerDoesNotStealAnotherThreadsOwnership() throws Exception {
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
            equal(List.of(1), trace);
            resumeSecond.countDown();
            finish(second);
            equal(List.of(1, 2, 3), trace);
        } finally {
            resumeFirst.countDown();
            resumeSecond.countDown();
            stop(pool);
        }
        f.verify();
    }

    private static void installQueue(RpcSynchronizationContext context, Queue<Runnable> queue)
            throws ReflectiveOperationException {
        // Instrument only the queue in race tests; keep test hooks out of production code.
        Field field = RpcSynchronizationContext.class.getDeclaredField("queue");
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
            check(latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "Timed out waiting for a test checkpoint");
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
            check(pool.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS), "Test workers did not terminate");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while stopping test workers", failure);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void equal(Object expected, Object actual) {
        check(expected.equals(actual), "Expected " + expected + ", got " + actual);
    }

    private static void same(Object expected, Object actual) {
        check(expected == actual, "Objects are not identical");
    }

    private static <T extends Throwable> T expect(Class<T> type, Action action) {
        try {
            action.run();
        } catch (Throwable failure) {
            if (type.isInstance(failure)) {
                return type.cast(failure);
            }
            throw new AssertionError("Expected " + type.getName() + ", got " + failure, failure);
        }
        throw new AssertionError("Expected " + type.getName());
    }

    public static void main(String[] args) throws Exception {
        int passed = 0;
        for (var test : all()) {
            test.action.run();
            ++passed;
            System.out.println("PASS " + test.name);
        }
        System.out.println(passed + " checks passed");
    }
}
