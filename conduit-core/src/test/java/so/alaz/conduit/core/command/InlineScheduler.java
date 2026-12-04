package so.alaz.conduit.core.command;

import org.jetbrains.annotations.NotNull;

import so.alaz.conduit.core.scheduler.SchedulerAdapter;

/**
 * A scheduler that runs every task immediately on the calling thread.
 */
enum InlineScheduler implements SchedulerAdapter {
    INSTANCE;

    @Override
    public void runAsync(@NotNull Runnable task) {
        task.run();
    }

    @Override
    public void runGlobal(@NotNull Runnable task) {
        task.run();
    }
}
