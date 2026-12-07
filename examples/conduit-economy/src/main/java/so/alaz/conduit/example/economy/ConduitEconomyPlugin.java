package so.alaz.conduit.example.economy;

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
 * A small end-to-end Conduit test plugin for the dev server. It does two things:
 *
 * <ol>
 *   <li><b>Provides</b> an in-memory {@link Economy} so the Conduit stack has a
 *       backend to expose (visible via {@code /conduit economy} and PAPI).</li>
 *   <li><b>Consumes</b> <em>its own</em> economy in a join listener and the
 *       {@code /wallet} and {@code /pay} commands.</li>
 * </ol>
 *
 * <p><b>Independence:</b> this plugin operates on {@link #handle()}, the
 * registry handle of its own provider resolved by provider id, not on
 * {@link Conduit#getEconomy()}. The latter resolves to whichever provider is
 * <em>active</em> across the whole server, so a provider that consumes through
 * it would read and write a different economy when another provider has higher
 * priority. The handle runs every call through Conduit's validation,
 * interceptors and events.
 *
 * <p>The plugin is compiled against contract 1.1. {@link #onEnable()} first
 * calls {@link Conduit#runtimeApiVersion()}, which Conduit 0.3.x does not have;
 * a {@link LinkageError} there disables the plugin before any 1.1 type is used.
 * Registering the provider is the last step of {@code onEnable} and
 * unregistering it the first step of {@code onDisable}. Unregistering is
 * skipped when the Conduit runtime is not initialised, which is the case when
 * Conduit was disabled before this plugin.
 *
 * <p>Balances are in-memory only and reset on restart: it is a disposable
 * harness for verifying Conduit on a development server.
 */
public final class ConduitEconomyPlugin extends JavaPlugin implements Listener {

    /** Starting balance granted to brand-new accounts on first join. */
    static final BigDecimal STARTING_BALANCE = new BigDecimal("250.00");

    private volatile InMemoryEconomy economy;
    private volatile CallerToken callerToken;

    @Override
    public void onEnable() {
        try {
            Conduit.runtimeApiVersion();
        } catch (LinkageError conduitTooOld) {
            getSLF4JLogger().error("Conduit 0.4.0 or later (contract 1.1) is required; the example economy will not register.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        this.callerToken = Conduit.getRegistry().registerCaller(this);
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getCommandMap().register("conduiteco", new WalletCommand(this));
        getServer().getCommandMap().register("conduiteco", new PayCommand(this));

        this.economy = new InMemoryEconomy();
        getSLF4JLogger().info("Registering the example economy provider with Conduit; /wallet and /pay ready.");
        Conduit.getRegistry().register(economy, this, ServicePriority.Normal);
    }

    @Override
    public void onDisable() {
        InMemoryEconomy own = economy;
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
                        CallerToken.runWith(callerToken, () -> eco.deposit(id, STARTING_BALANCE, "starting balance"));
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
     * @return the registry handle of this plugin's own provider, or empty when
     *         it is not registered
     */
    Optional<Economy> handle() {
        InMemoryEconomy own = economy;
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
