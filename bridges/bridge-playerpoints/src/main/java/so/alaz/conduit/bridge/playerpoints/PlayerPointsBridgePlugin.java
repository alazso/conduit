package so.alaz.conduit.bridge.playerpoints;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.black_ixx.playerpoints.PlayerPoints;
import org.black_ixx.playerpoints.PlayerPointsAPI;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import so.alaz.conduit.api.Conduit;

import java.util.concurrent.Executor;

/**
 * Registers the {@link PlayerPointsEconomy} provider with the Conduit registry
 * when both Conduit and PlayerPoints are present.
 *
 * <p>The bridge is compiled against contract 1.1. {@link #onEnable()} first
 * calls {@link Conduit#runtimeApiVersion()}, which Conduit 0.3.x does not have;
 * a {@link LinkageError} there disables the bridge before any 1.1 type is
 * used. Registration is the last step of {@code onEnable} and unregistration
 * the first step of {@code onDisable}.
 */
public final class PlayerPointsBridgePlugin extends JavaPlugin {

    private PlayerPointsEconomy economy;

    @Override
    public void onEnable() {
        try {
            Conduit.runtimeApiVersion();
        } catch (LinkageError conduitTooOld) {
            getComponentLogger().error(Component.text(
                    "Conduit 0.4.0 or later (contract 1.1) is required; the Conduit PlayerPoints bridge will not register.",
                    NamedTextColor.RED));
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        Plugin ppPlugin = getServer().getPluginManager().getPlugin("PlayerPoints");
        if (!(ppPlugin instanceof PlayerPoints playerPoints)) {
            getComponentLogger().error(Component.text(
                    "PlayerPoints not found; the Conduit PlayerPoints bridge will not register.",
                    NamedTextColor.RED));
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        PlayerPointsAPI api = playerPoints.getAPI();
        if (api == null) {
            getComponentLogger().error(Component.text(
                    "PlayerPoints API unavailable; the Conduit PlayerPoints bridge will not register.",
                    NamedTextColor.RED));
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        Executor asyncExecutor = task -> getServer().getAsyncScheduler().runNow(this, scheduled -> task.run());
        this.economy = new PlayerPointsEconomy(new PlayerPointsBackendImpl(api), asyncExecutor);

        getComponentLogger().info(Component.text(
                "Registering the PlayerPoints economy provider with Conduit.", NamedTextColor.GREEN));
        Conduit.getRegistry().register(economy, this, ServicePriority.Normal);
    }

    @Override
    public void onDisable() {
        if (economy != null) {
            Conduit.getRegistry().unregister(economy);
        }
    }
}
