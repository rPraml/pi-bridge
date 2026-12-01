package dev.praml.pibridge;

import java.io.IOException;
import java.io.PrintStream;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import org.jspecify.annotations.Nullable;

import static dev.praml.pibridge.RpcFailure.Kind.CLEANUP;

/**
 * One foreground worker with a fixed number of one-shot execution slots.
 */
final class LocalWorker {
    static final int MAX_CONCURRENCY = 8;
    private static final Duration STOP_GRACE = Duration.ofSeconds(3);
    private final List<Attempt> active = new ArrayList<>();
    private final String owner = UUID.randomUUID().toString();
    private final @Nullable PiExecution execution;
    private final @Nullable DockerWorker docker;
    private final int concurrency;
    private final PrintStream err;

    LocalWorker(PiExecution execution, int concurrency, PrintStream err) {
        this.execution = execution;
        this.docker = null;
        this.concurrency = concurrency;
        this.err = err;
    }

    LocalWorker(DockerWorker docker, PrintStream err) {
        this.execution = null;
        this.docker = docker;
        this.concurrency = 1;
        this.err = err;
    }

    void run(QueueDatabase database) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        var lock = database.lockWorker();
        try {
            var queue = new TaskQueue(database);
            if (docker == null) {
                queue.dockerScope(null);
                queue.recover();
            } else {
                docker.prepare(queue);
            }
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

    @FunctionalInterface
    interface GithubGate {
        TaskQueue.@Nullable Claim claim(TaskQueue queue,
                String owner) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException;
    }

    @FunctionalInterface
    interface GithubAttempt {
        TaskQueue.Outcome execute(TaskQueue queue, TaskQueue.Claim claim);
    }

    TaskQueue.@Nullable Task runGithub(QueueDatabase database,
            GithubGate gate) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        return runGithub(database, gate, (queue, claim) -> execute(claim));
    }

    @FunctionalInterface
    interface GithubSettled {
        void report(TaskQueue queue, TaskQueue.Task task) throws IOException, SQLException, TaskQueue.Refusal;
    }

    TaskQueue.@Nullable Task runGithub(QueueDatabase database,
            GithubGate gate,
            GithubAttempt work) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        return runGithub(database, gate, work, null);
    }

    // Hold the worker lock across recovery, idle polling and every isolated attempt. Never visit the regular backlog.
    TaskQueue.@Nullable Task runGithub(QueueDatabase database,
            GithubGate gate,
            GithubAttempt work,
            @Nullable GithubSettled settled) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        if (concurrency != 1) {
            throw new IllegalStateException();
        }
        var lock = database.lockWorker();
        try {
            var queue = new TaskQueue(database);
            if (docker == null) {
                queue.dockerScope(null);
                queue.recover();
            } else {
                docker.prepare(queue);
            }
            while (true) {
                checkInterrupted();
                var claim = gate.claim(queue, owner);
                if (claim == null) {
                    return null;
                }
                var task = githubAttempt(queue, claim, work, settled != null);
                if (settled == null) {
                    return task;
                }
                settled.report(queue, task);
            }
        } finally {
            releaseWhenQuiescent(lock);
        }
    }

    private TaskQueue.Task githubAttempt(TaskQueue queue,
            TaskQueue.Claim claim,
            GithubAttempt work,
            boolean automatic) throws IOException, SQLException, TaskQueue.Refusal, InterruptedException {
        var attempt = new Attempt(claim, () -> work.execute(queue, claim));
        active.add(attempt);
        try {
            checkInterrupted();
            if (!queue.cancellationRequests(owner).contains(claim.id())) {
                checkInterrupted();
                attempt.thread.start();
            }
            err.println("pi-bridge: " + (automatic ? "automatic" : "supervised") + " GitHub task " + claim.id());
            while (attempt.thread.isAlive()) {
                if (queue.cancellationRequests(owner).contains(claim.id())) {
                    attempt.interrupt();
                }
                attempt.thread.join(Duration.ofMillis(100));
            }
            finish(queue, attempt, false);
            return queue.status(claim.id()).task();
        } catch (InterruptedException e) {
            stopAttempts();
            finish(queue, attempt, true);
            throw e;
        } finally {
            stopAttempts();
            active.remove(attempt);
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
        if (docker != null && active.isEmpty()) {
            docker.sweepIfDue();
        }
        while (active.size() < concurrency) {
            checkInterrupted();
            var claim = queue.claim(owner);
            if (claim == null) {
                return;
            }
            var attempt = new Attempt(claim, () -> execute(claim));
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

    private void finish(TaskQueue queue,
            Attempt attempt,
            boolean stopping) throws SQLException, TaskQueue.Refusal, IOException, InterruptedException {
        try {
            boolean unlaunched = attempt.thread.getState() == Thread.State.NEW;
            var outcome = unlaunched ? TaskQueue.Outcome.failure("CANCELLED", false) : attempt.result.get();
            if (docker != null && outcome.cleanupFailed()) {
                err.println("pi-bridge: Docker removal not confirmed; stopping worker for restart recovery");
                throw new IOException();
            }
            if (!queue.finish(attempt.claim, outcome, stopping)) {
                throw new IOException("worker lost its task claim");
            }
        } catch (ExecutionException e) {
            throw new IOException("attempt did not return an outcome", e);
        }
    }

    private TaskQueue.Outcome execute(TaskQueue.Claim claim) {
        try {
            var result = docker == null ? Objects.requireNonNull(execution).run(claim.prompt()) : docker.run(claim);
            return TaskQueue.Outcome.success(result);
        } catch (RpcFailure e) {
            if (e.kind == CLEANUP) {
                err.println("pi-bridge: " + CLEANUP.diagnostic);
            }
            boolean suppressedCleanup = PiExecution.reportCleanup(e, err);
            return TaskQueue.Outcome.failure(e.kind.name(), e.kind == CLEANUP || suppressedCleanup);
        } catch (DockerWorker.Failure e) {
            err.println("pi-bridge: " + e.getMessage());
            return TaskQueue.Outcome.failure("DOCKER_START", false);
        } catch (IOException | SecurityException e) {
            err.println(docker == null ? "pi-bridge: local workspace setup or cleanup failed" : "pi-bridge: Docker attempt setup failed");
            return TaskQueue.Outcome.failure(docker == null ? "WORKSPACE" : "DOCKER_START", PiExecution.reportCleanup(e, err));
        }
    }

    private void stopAttempts() throws IOException {
        for (var attempt : active) {
            attempt.interrupt();
        }
        long deadline = System.nanoTime() + (docker == null ? STOP_GRACE : DockerWorker.STOP_GRACE).toNanos();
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

    private static final class Attempt {
        private final TaskQueue.Claim claim;
        private final FutureTask<TaskQueue.Outcome> result;
        private final Thread thread;
        private boolean interrupted;

        Attempt(TaskQueue.Claim claim, java.util.concurrent.Callable<TaskQueue.Outcome> work) {
            this.claim = claim;
            result = new FutureTask<>(work);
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
