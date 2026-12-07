package so.alaz.conduit.example.points;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import so.alaz.conduit.api.Conduit;
import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

/**
 * Sibling of {@code conduit-economy}, but registers a whole-number "points"
 * {@link Economy}. With both plugins installed the server has two registered
 * economies, which is the precondition for the {@code conduit-shop} Case B demo.
 *
 * <p>Its consumer commands are named {@code /points} and {@code /sendpoints} so
 * they do not collide with {@code conduit-economy}'s {@code /wallet} and
 * {@code /pay}. Like {@code conduit-economy}, it consumes through
 * {@link #handle()}, the registry handle of its own provider resolved by
 * provider id, not through the active provider.
 *
 * <p>The plugin is compiled against contract 1.1. {@link #onEnable()} first
 * calls {@link Conduit#runtimeApiVersion()}, which Conduit 0.3.x does not have;
 * a {@link LinkageError} there disables the plugin before any 1.1 type is used.
 * Registering the provider is the last step of {@code onEnable} and
 * unregistering it the first step of {@code onDisable}. Unregistering is
 * skipped when the Conduit runtime is not initialised, which is the case when
 * Conduit was disabled before this plugin.
 */
public final class ConduitPointsPlugin extends JavaPlugin implements Listener {

    /** Starting points granted to brand-new accounts on first join. */
    static final BigDecimal STARTING_POINTS = new BigDecimal("100");

    private volatile InMemoryPointsEconomy economy;
    private volatile CallerToken callerToken;

    @Override
    public void onEnable() {
        try {
            Conduit.runtimeApiVersion();
        } catch (LinkageError conduitTooOld) {
            getSLF4JLogger().error("Conduit 0.4.0 or later (contract 1.1) is required; the example points economy will not register.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        this.callerToken = Conduit.getRegistry().registerCaller(this);
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getCommandMap().register("conduitpoints", new PointsWalletCommand(this));
        getServer().getCommandMap().register("conduitpoints", new PointsPayCommand(this));

        this.economy = new InMemoryPointsEconomy();
        getSLF4JLogger().info("Registering the example points provider with Conduit; /points and /sendpoints ready.");
        Conduit.getRegistry().register(economy, this, ServicePriority.Normal);
    }

    @Override
    public void onDisable() {
        InMemoryPointsEconomy own = economy;
        if (own != null && Conduit.isInitialized()) {
            Conduit.getRegistry().unregister(own);
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        handle().ifPresent(eco -> CallerToken.runWith(callerToken, () -> eco.createAccount(id)
                .thenAccept(created -> {
                    if (created instanceof EconomyResult.Success) {
                        CallerToken.runWith(callerToken, () -> eco.deposit(id, STARTING_POINTS, "starting points"));
                    }
                })));
    }

    /**
     * @return the caller token identifying this plugin to Conduit
     */
    CallerToken callerToken() {
        return callerToken;
    }

    /**
     * @return the registry handle of this plugin's own points provider, or
     *         empty when it is not registered
     */
    Optional<Economy> handle() {
        InMemoryPointsEconomy own = economy;
        return own == null ? Optional.empty() : Conduit.getRegistry().getProvider(own.getName());
    }

    static Component info(String message) {
        return Component.text(message, NamedTextColor.GRAY);
    }

    static Component success(String message) {
        return Component.text(message, NamedTextColor.GREEN);
    }

    static Component error(String message) {
        return Component.text(message, NamedTextColor.RED);
    }
}
