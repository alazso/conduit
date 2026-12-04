package so.alaz.conduit.bridge.essentialsx;

import net.ess3.api.IEssentials;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import so.alaz.conduit.api.Conduit;

import java.util.concurrent.Executor;

/**
 * Registers the {@link EssentialsXEconomy} provider with the Conduit registry
 * when both Conduit and EssentialsX are present.
 */
public final class EssentialsXBridgePlugin extends JavaPlugin {

    private EssentialsXEconomy economy;

    @Override
    public void onEnable() {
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
        Executor writes = new HostThreadExecutor(getServer()::isPrimaryThread,
                task -> getServer().getGlobalRegionScheduler().execute(this, task));
        this.economy = new EssentialsXEconomy(new EssentialsXBackend(essentials), reads, writes);

        Conduit.getRegistry().register(economy, this, ServicePriority.Normal);
        getComponentLogger().info(Component.text(
                "Registered EssentialsX economy provider with Conduit.", NamedTextColor.GREEN));
    }

    @Override
    public void onDisable() {
        if (economy != null) {
            Conduit.getRegistry().unregister(economy);
        }
    }
}
