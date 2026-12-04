package so.alaz.conduit.core.scheduler;

import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

/**
 * {@link SchedulerAdapter} backed by Paper's region scheduler API. These
 * schedulers are present on both Paper and Folia (Paper provides main-thread
 * equivalents), so a single code path is correct on both platforms.
 */
@ApiStatus.Internal
public final class SchedulerAdapterImpl implements SchedulerAdapter {

    private final Plugin plugin;

    public SchedulerAdapterImpl(@NotNull Plugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void runAsync(@NotNull Runnable task) {
        plugin.getServer().getAsyncScheduler().runNow(plugin, t -> task.run());
    }

    @Override
    public void runGlobal(@NotNull Runnable task) {
        plugin.getServer().getGlobalRegionScheduler().execute(plugin, task);
    }
}
