package so.alaz.conduit.example.enderfee;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.plugin.java.JavaPlugin;

import so.alaz.conduit.api.Conduit;
import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * A consumer-only Conduit example that charges money for an <em>in-game action</em>:
 * opening an ender chest costs a flat fee.
 *
 * <p>It demonstrates the correct async gating pattern. Economy operations are
 * asynchronous, so we cannot block the synchronous interact event to decide
 * whether to allow it. Instead we cancel the default open immediately, withdraw
 * the fee through the economy handle, and only on a successful debit re-open
 * the chest on the player's own region/entity thread (Folia-safe). With no
 * economy provider registered the chest stays closed and the player is told so.
 *
 * <p>The handle is kept current by
 * {@link Conduit#subscribeProvider(Class, org.bukkit.plugin.Plugin, java.util.function.Consumer)}:
 * the subscription stores the handle of the active provider now and again after
 * every change of the active provider, and the registry removes it when this
 * plugin is disabled.
 *
 * <p>This plugin only <em>consumes</em> the economy: it relies on a registered
 * provider being present (e.g. the {@code conduit-economy} example or any bridge).
 * It is compiled against contract 1.1, so {@link #onEnable()} first calls
 * {@link Conduit#runtimeApiVersion()}, which Conduit 0.3.x does not have; a
 * {@link LinkageError} there disables the plugin.
 */
public final class ConduitEnderFeePlugin extends JavaPlugin implements Listener {

    /** Flat fee charged per ender-chest access. Scale 0 is valid for any currency precision. */
    static final BigDecimal ACCESS_FEE = new BigDecimal("10");

    private static final String WITHDRAW_REASON = "Ender chest access fee";

    private volatile CallerToken callerToken;
    private volatile Economy economy;

    @Override
    public void onEnable() {
        try {
            Conduit.runtimeApiVersion();
        } catch (LinkageError conduitTooOld) {
            getSLF4JLogger().error("Conduit 0.4.0 or later (contract 1.1) is required; the ender chest fee is disabled.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        this.callerToken = Conduit.getRegistry().registerCaller(this);
        Conduit.subscribeProvider(Economy.class, this, handle -> this.economy = handle);
        getServer().getPluginManager().registerEvents(this, this);
        getSLF4JLogger().info("Ender chest access fee active: {} per open.", ACCESS_FEE);
    }

    @EventHandler(ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        Block block = event.getClickedBlock();
        if (block == null || block.getType() != Material.ENDER_CHEST) {
            return;
        }

        // Gate the action on payment: suppress the vanilla open and decide async.
        event.setCancelled(true);
        chargeThenOpen(event.getPlayer());
    }

    private void chargeThenOpen(Player player) {
        Economy economy = this.economy;
        if (economy == null) {
            player.sendMessage(error("No economy is available to charge the access fee."));
            return;
        }
        UUID id = player.getUniqueId();
        CallerToken.runWith(callerToken, () -> economy
                .withdraw(id, ACCESS_FEE, WITHDRAW_REASON)
                .thenAccept(result -> handle(player, economy, result))
                .exceptionally(throwable -> {
                    player.sendMessage(error("Could not charge the access fee: " + throwable.getMessage()));
                    return null;
                }));
    }

    private void handle(Player player, Economy economy, EconomyResult result) {
        switch (result) {
            case EconomyResult.Success success -> openEnderChest(player, economy, success.newBalance());
            case EconomyResult.InsufficientFunds insufficient -> player.sendMessage(error(
                    "You need " + economy.format(ACCESS_FEE) + " to open your ender chest (you have "
                            + economy.format(insufficient.balance()) + ")."));
            case EconomyResult.AccountNotFound ignored -> player.sendMessage(error(
                    "You don't have an economy account yet."));
            case EconomyResult.CurrencyNotSupported unsupported -> player.sendMessage(error(
                    "Currency not supported: " + unsupported.currency().id() + "."));
            case EconomyResult.Rejected rejected -> player.sendMessage(error(
                    "Access denied: " + rejected.reason()));
            case EconomyResult.Unsupported unsupported -> player.sendMessage(error(
                    "Not supported by this economy: " + unsupported.feature() + "."));
            case EconomyResult.ProviderError providerError -> player.sendMessage(error(
                    "Economy error: " + providerError.message()));
            case EconomyResult.Indeterminate indeterminate -> player.sendMessage(error(
                    "Fee outcome unknown, not retried: " + indeterminate.message()));
        }
    }

    private void openEnderChest(Player player, Economy economy, BigDecimal newBalance) {
        // The result can arrive on any thread; the inventory is opened on the
        // player's own thread, which Folia requires.
        player.getScheduler().run(this, task -> {
            player.openInventory(player.getEnderChest());
            player.sendMessage(success("Charged " + economy.format(ACCESS_FEE)
                    + "; balance now " + economy.format(newBalance) + "."));
        }, null);
    }

    private static Component success(String message) {
        return Component.text(message, NamedTextColor.GREEN);
    }

    private static Component error(String message) {
        return Component.text(message, NamedTextColor.RED);
    }
}
