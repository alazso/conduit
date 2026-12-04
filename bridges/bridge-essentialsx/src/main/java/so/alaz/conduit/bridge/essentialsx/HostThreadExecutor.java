package so.alaz.conduit.bridge.essentialsx;

import org.jetbrains.annotations.NotNull;

import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * Runs the balance changes of the bridge on the thread where EssentialsX applies
 * its own: the server main thread in production.
 *
 * <p>A task submitted on that thread runs before {@link #execute(Runnable)}
 * returns, so a caller there that waits for the result is not waiting for a later
 * tick. A task submitted from any other thread is handed to the scheduler, which
 * runs it on that thread. A task submitted on that thread while a balance change
 * is in progress there is handed to the scheduler too, so it runs after that
 * change and never inside it. A change is in progress while a task of this
 * executor runs, and while EssentialsX changes a balance, from
 * {@link #hostChangeStarted()} to {@link #hostChangeFinished()}. That covers a
 * change requested by a listener of the EssentialsX balance event, which
 * EssentialsX fires before it writes; a caller there must not wait on that
 * thread for the result.
 *
 * <p>{@link #close()} runs every task still waiting for the scheduler on the
 * calling thread, so a task that the scheduler drops when the plugin is
 * disabled still runs. From then on a task that cannot run at once, and a task
 * the scheduler refuses, is refused with {@link RejectedExecutionException}.
 */
final class HostThreadExecutor implements Executor {

    private final BooleanSupplier onHostThread;
    private final Executor scheduler;
    private final Queue<Deferred> deferred = new ConcurrentLinkedQueue<>();
    private volatile boolean closed;

    // Read and written on the host thread only.
    private boolean running;
    private int hostChanges;

    /**
     * @param onHostThread answers whether the calling thread is the host thread
     * @param scheduler    runs a task on the host thread later
     */
    HostThreadExecutor(@NotNull BooleanSupplier onHostThread, @NotNull Executor scheduler) {
        this.onHostThread = Objects.requireNonNull(onHostThread, "onHostThread");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    }

    /**
     * @throws RejectedExecutionException if the task cannot run at once and the
     *                                    executor is closed or the scheduler
     *                                    refuses it
     */
    @Override
    public void execute(@NotNull Runnable task) {
        Objects.requireNonNull(task, "task");
        if (onHostThread.getAsBoolean() && !running && hostChanges == 0) {
            runMarked(task);
            return;
        }
        Deferred later = new Deferred(task);
        deferred.add(later);
        if (closed) {
            refuse(later, null);
            return;
        }
        try {
            scheduler.execute(later);
        } catch (RuntimeException refused) {
            refuse(later, refused);
        }
    }

    /**
     * EssentialsX has started a balance change on the calling thread. Has an
     * effect on the host thread only.
     */
    void hostChangeStarted() {
        if (onHostThread.getAsBoolean()) {
            hostChanges++;
        }
    }

    /**
     * The balance change of EssentialsX reported by the matching
     * {@link #hostChangeStarted()} has reached its last listener. Has an effect
     * on the host thread only.
     */
    void hostChangeFinished() {
        if (onHostThread.getAsBoolean() && hostChanges > 0) {
            hostChanges--;
        }
    }

    /**
     * Refuse later deferrals and run every task still waiting for the scheduler,
     * in submission order, on the calling thread.
     */
    void close() {
        closed = true;
        Deferred next;
        while ((next = deferred.poll()) != null) {
            if (next.claimed.compareAndSet(false, true)) {
                runMarked(next.task);
            }
        }
    }

    // A task already claimed by close() or by the scheduler runs there and is not refused.
    private void refuse(Deferred later, RuntimeException cause) {
        if (later.claimed.compareAndSet(false, true)) {
            deferred.remove(later);
            throw new RejectedExecutionException("The EssentialsX bridge is shutting down", cause);
        }
    }

    private void runMarked(Runnable task) {
        boolean outer = running;
        running = true;
        try {
            task.run();
        } finally {
            running = outer;
        }
    }

    /** A task handed to the scheduler; it runs once, from the scheduler or from {@link #close()}. */
    private final class Deferred implements Runnable {

        private final Runnable task;
        private final AtomicBoolean claimed = new AtomicBoolean();

        private Deferred(Runnable task) {
            this.task = task;
        }

        @Override
        public void run() {
            if (claimed.compareAndSet(false, true)) {
                deferred.remove(this);
                runMarked(task);
            }
        }
    }
}
