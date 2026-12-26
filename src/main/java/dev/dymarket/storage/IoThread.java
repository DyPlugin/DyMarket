package dev.dymarket.storage;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The single DyMarket-IO thread. Every disk read and write runs here, one after another, so the database never
 * sees two writers and the server threads never touch the disk.
 *
 * <p>While the plugin stops, work that was already queued still runs. Work a running task adds at that point runs
 * at once on this thread; work from any other thread waits until the queue is empty, so it never overlaps.
 */
public final class IoThread implements java.util.concurrent.Executor {
    private static final int WAITING = 0, STARTED = 1, ABANDONED = 2;

    private final ExecutorService executor;
    private final Logger logger;
    private final long callSeconds;
    private final Object lateLock = new Object();
    private volatile Thread thread;

    public IoThread(Logger logger) {
        this(logger, 10);
    }

    IoThread(Logger logger, long callSeconds) {
        this.logger = logger;
        this.callSeconds = callSeconds;
        this.executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread created = new Thread(runnable, "DyMarket-IO");
            created.setDaemon(true);
            thread = created;
            return created;
        });
    }

    public boolean isIoThread() {
        return Thread.currentThread() == thread;
    }

    @Override
    public void execute(Runnable task) {
        run(() -> {
            try {
                task.run();
            } catch (Throwable failure) {
                logger.log(Level.WARNING, "DyMarket-IO task failed", failure);
            }
        });
    }

    /** Queues the body, or runs it in turn when the thread no longer takes work. */
    private void run(Runnable body) {
        try {
            executor.execute(body);
        } catch (RejectedExecutionException stopping) {
            if (isIoThread()) {
                body.run();
                return;
            }
            await(30);
            synchronized (lateLock) {
                body.run();
            }
        }
    }

    public <T> CompletableFuture<T> submit(Callable<T> task) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Runnable body = () -> {
            try {
                result.complete(task.call());
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        };
        if (isIoThread()) body.run();
        else run(body);
        return result;
    }

    /**
     * Runs a task on the IO thread and waits for it (directly when already there). Used where a caller needs an
     * answer now, for example an offline player's balance asked for by another plugin; the disk work itself still
     * happens on the IO thread. A task that has not started when the wait ends is dropped, so the caller's
     * failure is final and the task cannot run later behind its back.
     */
    public <T> T call(Callable<T> task) throws Exception {
        if (isIoThread()) return task.call();
        AtomicInteger state = new AtomicInteger(WAITING);
        CompletableFuture<T> answer = submit(() -> state.compareAndSet(WAITING, STARTED) ? task.call() : null);
        try {
            try {
                return answer.get(callSeconds, TimeUnit.SECONDS);
            } catch (TimeoutException slow) {
                if (state.compareAndSet(WAITING, ABANDONED)) throw new IllegalStateException("DyMarket-IO did not answer in time");
                // The task is running: its result still counts, so wait for it a little longer.
                return answer.get(callSeconds, TimeUnit.SECONDS);
            }
        } catch (java.util.concurrent.ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof Exception exception) throw exception;
            throw new IllegalStateException(cause);
        } catch (TimeoutException timeout) {
            throw new IllegalStateException("DyMarket-IO did not answer in time");
        }
    }

    /** Stops accepting work and waits for queued work to finish. */
    public void shutdown() {
        shutdown(null);
    }

    /** Stops accepting work, waits for queued work, then runs {@code last} (the final save) on the calling thread. */
    public void shutdown(Runnable last) {
        executor.shutdown();
        if (!await(30)) {
            logger.warning("DyMarket-IO is still writing after 30 seconds; waiting for it.");
            if (!await(60)) logger.severe("DyMarket-IO did not finish within 90 seconds.");
        }
        if (last == null) return;
        synchronized (lateLock) {
            last.run();
        }
    }

    private boolean await(long seconds) {
        try {
            return executor.awaitTermination(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
