package so.alaz.conduit.example.shop;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import so.alaz.conduit.api.Conduit;
import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.Economy;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * Case B example: a shop where the <strong>server owner</strong> chooses which
 * Conduit economy the shop charges against. The choice is an operator config
 * decision, not a per-player one.
 *
 * <p>The server may have several registered providers (e.g. the
 * {@code conduit-economy} dollars provider and the {@code conduit-points} points
 * provider). The owner pins one by its provider id in {@code config.yml}
 * ({@code economy: ConduitExamplePoints}); leaving it blank or {@code auto}
 * follows whichever provider Conduit resolves as active.
 *
 * <p>The handle of the active provider is kept current by
 * {@link Conduit#subscribeProvider(Class, org.bukkit.plugin.Plugin, java.util.function.Consumer)}:
 * the subscription stores it now and again after every change of the active
 * provider, and the registry removes the subscription when this plugin is
 * disabled. A pinned provider is resolved by id per command.
 *
 * <ul>
 *   <li>{@code /economies}: list registered economies (so the owner knows the
 *       valid ids) and show which one this shop is currently using.</li>
 *   <li>{@code /buy}: buy one item, paying in the configured economy. A
 *       purchase whose item has not been delivered when this plugin is
 *       disabled is refunded.</li>
 * </ul>
 *
 * <p>The plugin is compiled against contract 1.1, so {@link #onEnable()} first
 * calls {@link Conduit#runtimeApiVersion()}, which Conduit 0.3.x does not have;
 * a {@link LinkageError} there disables the plugin.
 */
public final class ConduitShopPlugin extends JavaPlugin {

    /** Flat price for the demo item. Scale 0 so it is valid for any currency precision. */
    static final BigDecimal ITEM_PRICE = new BigDecimal("5");

    private static final String CONFIG_KEY = "economy";

    private volatile CallerToken callerToken;
    private volatile Economy activeEconomy;
    private volatile DiamondDelivery delivery;

    @Override
    public void onEnable() {
        try {
            Conduit.runtimeApiVersion();
        } catch (LinkageError conduitTooOld) {
            getSLF4JLogger().error("Conduit 0.4.0 or later (contract 1.1) is required; the shop is disabled.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        saveDefaultConfig();
        this.callerToken = Conduit.getRegistry().registerCaller(this);
        Conduit.subscribeProvider(Economy.class, this, handle -> this.activeEconomy = handle);
        getServer().getCommandMap().register("conduitshop", new EconomiesCommand(this));
        this.delivery = new DiamondDelivery(this, callerToken, getSLF4JLogger(), () -> new ItemStack(Material.DIAMOND));
        getServer().getCommandMap().register("conduitshop", new BuyCommand(this, delivery));
        getSLF4JLogger().info("Conduit shop ready; configured economy = '{}'.", configuredEconomyName());
    }

    @Override
    public void onDisable() {
        DiamondDelivery pending = delivery;
        if (pending != null) {
            pending.refundPending();
        }
    }

    /**
     * @return the raw economy id the owner configured, or an empty string for auto
     */
    String configuredEconomyName() {
        return getConfig().getString(CONFIG_KEY, "").trim();
    }

    /**
     * @return the handle of the active provider the subscription last
     *         delivered, or empty before any provider has registered
     */
    Optional<Economy> activeEconomy() {
        return Optional.ofNullable(activeEconomy);
    }

    /**
     * Resolve the economy this shop should charge against, honouring the
     * owner's configuration. A pinned id is resolved per command with
     * {@code getProvider(String)}, so plugin load order does not matter.
     *
     * @return the handle of the configured provider, the active provider's
     *         handle as a fallback, or empty if no provider has registered
     */
    Optional<Economy> resolveConfiguredEconomy() {
        String configured = configuredEconomyName();
        if (configured.isEmpty() || configured.equalsIgnoreCase("auto")) {
            return activeEconomy();
        }
        Optional<Economy> match = Conduit.getRegistry().getProvider(configured);
        if (match.isEmpty()) {
            getSLF4JLogger().warn(
                    "Configured economy '{}' is not registered; falling back to active provider '{}'. "
                            + "Valid ids: {}",
                    configured,
                    activeEconomy().map(Economy::getName).orElse("none"),
                    Conduit.getRegistry().getProviders(Economy.class).stream().map(Economy::getName).toList());
            return activeEconomy();
        }
        return match;
    }

    /**
     * @return the caller token identifying this plugin to Conduit
     */
    CallerToken callerToken() {
        return callerToken;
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
