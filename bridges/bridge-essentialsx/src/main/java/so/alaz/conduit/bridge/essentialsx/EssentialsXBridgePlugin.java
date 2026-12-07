package so.alaz.conduit.bridge.essentialsx;

import net.ess3.api.IEssentials;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.Conduit;

import java.util.concurrent.Executor;

/**
 * Registers the {@link EssentialsXEconomy} provider with the Conduit registry
 * when both Conduit and EssentialsX are present.
 *
 * <p>The bridge is compiled against contract 1.1. {@link #onEnable()} first
 * calls {@link Conduit#runtimeApiVersion()}, which Conduit 0.3.x does not have;
 * a {@link LinkageError} there disables the bridge before any 1.1 type is
 * used. Registration is the last step of {@code onEnable} and unregistration
 * the first step of {@code onDisable}. Unregistration is skipped when the
 * Conduit runtime is not initialised, which is the case when Conduit was
 * disabled before the bridge. {@code onDisable} then runs the balance changes
 * still waiting for a tick, on the disabling thread, because the scheduler
 * drops the tasks of a disabled plugin.
 */
public final class EssentialsXBridgePlugin extends JavaPlugin {

    private EssentialsXEconomy economy;
    private HostThreadExecutor writes;

    @Override
    public void onEnable() {
        try {
            Conduit.runtimeApiVersion();
        } catch (LinkageError conduitTooOld) {
            getComponentLogger().error(Component.text(
                    "Conduit 0.4.0 or later (contract 1.1) is required; the Conduit EssentialsX bridge will not register.",
                    NamedTextColor.RED));
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        Plugin essPlugin = getServer().getPluginManager().getPlugin("Essentials");
        if (!(essPlugin instanceof IEssentials essentials)) {
            getComponentLogger().error(Component.text(
                    "EssentialsX not found; the Conduit EssentialsX bridge will not register.",
                    NamedTextColor.RED));
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        if (essentials.getSettings().isEcoDisabled()) {
            getComponentLogger().error(Component.text(
                    "The EssentialsX economy is disabled (disable-eco: true); the Conduit EssentialsX bridge will not register.",
                    NamedTextColor.RED));
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        Executor reads = task -> getServer().getAsyncScheduler().runNow(this, scheduled -> task.run());
        this.writes = new HostThreadExecutor(getServer()::isPrimaryThread,
                task -> getServer().getGlobalRegionScheduler().execute(this, task));
        getServer().getPluginManager().registerEvents(new HostBalanceChangeListener(writes), this);
        this.economy = new EssentialsXEconomy(new EssentialsXBackend(essentials), reads, writes);

        getComponentLogger().info(Component.text(
                "Registering the EssentialsX economy provider with Conduit.", NamedTextColor.GREEN));
        Conduit.getRegistry().register(economy, this, ServicePriority.Normal);
    }

    @Override
    public void onDisable() {
        unregister(economy);
        if (writes != null) {
            writes.close();
        }
    }

    /**
     * Unregister {@code economy} from the Conduit registry. Does nothing when
     * {@code economy} is {@code null} or the Conduit runtime is not initialised.
     *
     * @param economy the registered provider, or {@code null} if none was registered
     */
    static void unregister(@Nullable EssentialsXEconomy economy) {
        if (economy != null && Conduit.isInitialized()) {
            Conduit.getRegistry().unregister(economy);
        }
    }
}
