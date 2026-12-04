package so.alaz.conduit.core.scheduler;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

/**
 * Abstracts scheduling differences between Paper and Folia.
 *
 * <p>All internal Conduit operations route through this adapter so the same
 * code path is correct on both the single main thread (Paper) and the
 * region/entity threading model (Folia).
 */
@ApiStatus.Internal
public interface SchedulerAdapter {

    /**
     * Run a task on an asynchronous worker thread.
     *
     * @param task the task
     */
    void runAsync(@NotNull Runnable task);

    /**
     * Run a task on the global scheduler (Folia) or the main thread (Paper).
     *
     * @param task the task
     */
    void runGlobal(@NotNull Runnable task);
}
