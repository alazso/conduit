package so.alaz.conduit.bridge.essentialsx;

import org.jetbrains.annotations.NotNull;

import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/**
 * Runs the balance changes of the bridge on the thread where EssentialsX applies
 * its own: the server main thread in production.
 *
 * <p>A task submitted on that thread runs before {@link #execute(Runnable)}
 * returns, so a caller there that waits for the result is not waiting for a later
 * tick. A task submitted from any other thread is handed to the scheduler, which
 * runs it on that thread. A task submitted on that thread while another task of
 * this executor is running there is handed to the scheduler too, so it runs after
 * the running task and never inside it. That covers a change requested from
 * inside a write of the bridge, for example by a listener of the EssentialsX
 * balance event, which EssentialsX fires before it writes; a caller there must
 * not wait on that thread for the result.
 */
final class HostThreadExecutor implements Executor {

    private final BooleanSupplier onHostThread;
    private final Executor scheduler;

    // Read and written on the host thread only.
    private boolean running;

    /**
     * @param onHostThread answers whether the calling thread is the host thread
     * @param scheduler    runs a task on the host thread later
     */
    HostThreadExecutor(@NotNull BooleanSupplier onHostThread, @NotNull Executor scheduler) {
        this.onHostThread = Objects.requireNonNull(onHostThread, "onHostThread");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    }

    @Override
    public void execute(@NotNull Runnable task) {
        Objects.requireNonNull(task, "task");
        if (onHostThread.getAsBoolean() && !running) {
            runMarked(task);
        } else {
            scheduler.execute(() -> runMarked(task));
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
}
