package so.alaz.conduit.bridge.template;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.Nullable;

import so.alaz.conduit.api.Conduit;

/**
 * Reference bridge plugin: registers the {@link TemplateEconomy} provider with
 * Conduit on enable and unregisters it on disable. Copy this module and swap in
 * your backend to publish a community bridge.
 *
 * <p>The bridge is compiled against contract 1.1. {@link #onEnable()} first
 * calls {@link Conduit#runtimeApiVersion()}, which Conduit 0.3.x does not have;
 * a {@link LinkageError} there disables the bridge before any 1.1 type is
 * used. Registration is the last step of {@code onEnable} and unregistration
 * the first step of {@code onDisable}. Unregistration is skipped when the
 * Conduit runtime is not initialised, which is the case when Conduit was
 * disabled before the bridge.
 */
public final class TemplateBridgePlugin extends JavaPlugin {

    private TemplateEconomy economy;

    @Override
    public void onEnable() {
        try {
            Conduit.runtimeApiVersion();
        } catch (LinkageError conduitTooOld) {
            getComponentLogger().error(Component.text(
                    "Conduit 0.4.0 or later (contract 1.1) is required; the Template bridge will not register.",
                    NamedTextColor.RED));
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        this.economy = new TemplateEconomy();
        getComponentLogger().info(Component.text(
                "Registering the Template economy provider with Conduit.", NamedTextColor.GREEN));
        Conduit.getRegistry().register(economy, this, ServicePriority.Normal);
    }

    @Override
    public void onDisable() {
        unregister(economy);
    }

    /**
     * Unregister {@code economy} from the Conduit registry. Does nothing when
     * {@code economy} is {@code null} or the Conduit runtime is not initialised.
     *
     * @param economy the registered provider, or {@code null} if none was registered
     */
    static void unregister(@Nullable TemplateEconomy economy) {
        if (economy != null && Conduit.isInitialized()) {
            Conduit.getRegistry().unregister(economy);
        }
    }
}
