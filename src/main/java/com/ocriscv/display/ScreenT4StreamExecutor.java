package com.ocriscv.display;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.ocriscv.OcRiscVMod;

/**
 * Bounded off-thread daemon worker pool for Tier 4 Screen Stream V3 frame encoding &amp; Deflate
 * compression, removing synchronous compression CPU work from the Minecraft server tick thread.
 *
 * <p>
 * Thread count is bounded to {@code min(2, max(1, cpus / 2))} daemon threads named
 * {@code ocriscv-t4-stream-enc-%d}. Shut down cleanly on {@code FMLServerStoppedEvent} and lazily
 * re-created on subsequent integrated server starts or unit tests.
 */
public final class ScreenT4StreamExecutor {

    private static final int WORK_QUEUE_CAPACITY = 128;
    private static final long SHUTDOWN_AWAIT_MS = 500L;

    private static final Object POOL_LOCK = new Object();
    private static final AtomicInteger THREAD_COUNTER = new AtomicInteger(0);
    private static ThreadPoolExecutor executor;

    private ScreenT4StreamExecutor() {}

    /**
     * Computes the bounded worker count {@code min(2, max(1, cpus / 2))}.
     */
    public static int computeWorkerCount() {
        int cpus = Runtime.getRuntime()
            .availableProcessors();
        return Math.min(2, Math.max(1, cpus / 2));
    }

    private static ThreadPoolExecutor getOrCreateLocked() {
        if (executor == null || executor.isShutdown() || executor.isTerminated()) {
            int threads = computeWorkerCount();
            executor = new ThreadPoolExecutor(
                threads,
                threads,
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(WORK_QUEUE_CAPACITY),
                new ThreadFactory() {

                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "ocriscv-t4-stream-enc-" + THREAD_COUNTER.incrementAndGet());
                        t.setDaemon(true);
                        t.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
                        return t;
                    }
                },
                new ThreadPoolExecutor.AbortPolicy());
            executor.allowCoreThreadTimeOut(true);
        }
        return executor;
    }

    /**
     * Submits an off-thread Stream V3 encode task without blocking the server tick thread.
     *
     * @return {@code true} if accepted, {@code false} if the bounded queue is saturated or
     *         rejected.
     */
    public static boolean submit(final Runnable task) {
        if (task == null) {
            return false;
        }
        synchronized (POOL_LOCK) {
            ThreadPoolExecutor pool = getOrCreateLocked();
            try {
                pool.execute(new Runnable() {

                    @Override
                    public void run() {
                        try {
                            task.run();
                        } catch (Throwable t) {
                            OcRiscVMod.LOG.warn("Unhandled error in Tier 4 screen Stream V3 encoder worker", t);
                        }
                    }
                });
                return true;
            } catch (RuntimeException rejected) {
                return false;
            }
        }
    }

    /**
     * Returns whether the bounded daemon pool is currently initialized and active.
     */
    public static boolean isRunning() {
        synchronized (POOL_LOCK) {
            return executor != null && !executor.isShutdown() && !executor.isTerminated();
        }
    }

    /**
     * Shuts down the encoder pool cleanly on server stop, clearing the singleton reference so a
     * subsequent integrated server session lazily re-creates it.
     */
    public static void shutdown() {
        ThreadPoolExecutor toStop;
        synchronized (POOL_LOCK) {
            toStop = executor;
            executor = null;
        }
        if (toStop != null) {
            toStop.shutdownNow();
            try {
                toStop.awaitTermination(SHUTDOWN_AWAIT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread()
                    .interrupt();
            }
        }
    }
}
