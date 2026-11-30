package dev.praml.pibridge;

import java.io.IOException;
import java.io.PrintStream;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

import static dev.praml.pibridge.RpcFailure.Kind.CLEANUP;

/**
 * One foreground worker with a fixed number of one-shot execution slots.
 */
final class LocalWorker {
    static final int MAX_CONCURRENCY = 8;
    private static final Duration STOP_GRACE = Duration.ofSeconds(3);
    private final List<Attempt> active = new ArrayList<>();
    private final String owner = UUID.randomUUID().toString();
    private final PiExecution execution;
    private final int concurrency;
    private final PrintStream err;

    LocalWorker(PiExecution execution, int concurrency, PrintStream err) {
        this.execution = execution;
        this.concurrency = concurrency;
        this.err = err;
    }

    void run(QueueDatabase database) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        var lock = database.lockWorker();
        try {
            var queue = new TaskQueue(database);
            queue.recover();
            boolean graceful = false;
            try {
                while (true) {
                    checkInterrupted();
                    tick(queue);
                    Thread.sleep(active.isEmpty() ? 250 : 100);
                }
            } catch (InterruptedException e) {
                graceful = true;
                throw e;
            } finally {
                stopAttempts();
                if (graceful) {
                    // Persist shutdown only after cleanup. A DB failure leaves recovery to the next worker.
                    for (var attempt : active) {
                        finish(queue, attempt, true);
                    }
                }
            }
        } finally {
            releaseWhenQuiescent(lock);
        }
    }

    private void tick(TaskQueue queue) throws SQLException, TaskQueue.Refusal, InterruptedException, IOException {
        if (!active.isEmpty()) {
            var cancelled = queue.cancellationRequests(owner);
            for (var iter = active.iterator(); iter.hasNext(); ) {
                var attempt = iter.next();
                if (!attempt.thread.isAlive()) {
                    finish(queue, attempt, false);
                    iter.remove();
                } else if (cancelled.contains(attempt.claim.id())) {
                    attempt.interrupt();
                }
            }
        }
        while (active.size() < concurrency) {
            checkInterrupted();
            var claim = queue.claim(owner);
            if (claim == null) {
                return;
            }
            var attempt = new Attempt(claim);
            active.add(attempt);
            // A native SQLite call can return after shutdown was requested. Track the claim but do not launch it.
            checkInterrupted();
            attempt.thread.start();
        }
    }

    private static void checkInterrupted() throws InterruptedException {
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
    }

    private static void finish(TaskQueue queue,
            Attempt attempt,
            boolean stopping) throws SQLException, TaskQueue.Refusal, IOException, InterruptedException {
        try {
            boolean unlaunched = attempt.thread.getState() == Thread.State.NEW;
            var outcome = unlaunched ? TaskQueue.Outcome.failure("CANCELLED", false) : attempt.result.get();
            if (!queue.finish(attempt.claim, outcome, stopping)) {
                throw new IOException("worker lost its task claim");
            }
        } catch (ExecutionException e) {
            throw new IOException("attempt did not return an outcome", e);
        }
    }

    private TaskQueue.Outcome execute(String prompt) {
        try {
            return TaskQueue.Outcome.success(execution.run(prompt));
        } catch (RpcFailure e) {
            if (e.kind == CLEANUP) {
                err.println("pi-bridge: " + CLEANUP.diagnostic);
            }
            boolean suppressedCleanup = PiExecution.reportCleanup(e, err);
            return TaskQueue.Outcome.failure(e.kind.name(), e.kind == CLEANUP || suppressedCleanup);
        } catch (IOException | SecurityException e) {
            err.println("pi-bridge: local workspace setup or cleanup failed");
            return TaskQueue.Outcome.failure("WORKSPACE", PiExecution.reportCleanup(e, err));
        }
    }

    private void stopAttempts() throws IOException {
        for (var attempt : active) {
            attempt.interrupt();
        }
        long deadline = System.nanoTime() + STOP_GRACE.toNanos();
        boolean interrupted = Thread.interrupted();
        try {
            for (var attempt : active) {
                while (attempt.thread.isAlive()) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        err.println("pi-bridge: worker cleanup deadline exceeded; outstanding attempts require restart reconciliation");
                        throw new IOException();
                    }
                    try {
                        attempt.thread.join(Duration.ofNanos(remaining));
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void releaseWhenQuiescent(QueueDatabase.WorkerLock lock) throws IOException {
        var live = active.stream().map(a -> a.thread).filter(Thread::isAlive).toList();
        if (live.isEmpty()) {
            lock.close();
            return;
        }
        // An OS call can outlive our shutdown budget. Keep ownership until those threads exit or the JVM exits.
        Thread.ofVirtual().name("queue-lock-cleanup").start(() -> {
            try (lock) {
                for (Thread thread : live) {
                    thread.join();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                err.println("pi-bridge: could not release worker lock");
            }
        });
    }

    private final class Attempt {
        private final TaskQueue.Claim claim;
        private final FutureTask<TaskQueue.Outcome> result;
        private final Thread thread;
        private boolean interrupted;

        Attempt(TaskQueue.Claim claim) {
            this.claim = claim;
            result = new FutureTask<>(() -> execute(claim.prompt()));
            thread = Thread.ofVirtual().name("queue-attempt").unstarted(result);
        }

        void interrupt() {
            if (!interrupted) {
                interrupted = true;
                thread.interrupt();
            }
        }
    }
}
