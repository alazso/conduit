package so.alaz.conduit.bridge.essentialsx;

import net.ess3.api.events.UserBalanceUpdateEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.jetbrains.annotations.NotNull;

import java.util.Objects;

/**
 * Reports the balance changes of EssentialsX to the {@link HostThreadExecutor}.
 *
 * <p>EssentialsX fires {@link UserBalanceUpdateEvent} after it has read the
 * balance and before it writes the new one, so its change is in progress from
 * the first listener ({@link EventPriority#LOWEST}) to the last
 * ({@link EventPriority#MONITOR}). A bridge change requested by a listener in
 * between runs after the write of EssentialsX. A {@code LOWEST} listener
 * registered before this one, and a {@code MONITOR} listener registered after
 * it, run outside that span.
 */
public final class HostBalanceChangeListener implements Listener {

    private final HostThreadExecutor writes;

    HostBalanceChangeListener(@NotNull HostThreadExecutor writes) {
        this.writes = Objects.requireNonNull(writes, "writes");
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onBalanceChangeStart(UserBalanceUpdateEvent event) {
        writes.hostChangeStarted();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBalanceChangeEnd(UserBalanceUpdateEvent event) {
        writes.hostChangeFinished();
    }
}
