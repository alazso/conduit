package so.alaz.conduit.example.enderfee;

import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.plugin.java.JavaPlugin;

import so.alaz.conduit.api.Conduit;
import so.alaz.conduit.api.economy.Economy;

/**
 * A consumer-only Conduit example that charges money for an <em>in-game action</em>:
 * opening an ender chest costs a flat fee.
 *
 * <p>It demonstrates the correct async gating pattern. Economy operations are
 * asynchronous, so we cannot block the synchronous interact event to decide
 * whether to allow it. Instead we cancel the default open immediately, withdraw
 * the fee through the economy handle, and only on a successful debit re-open
 * the chest on the player's own region/entity thread (Folia-safe). A player who
 * leaves before the chest opens gets the fee back, and so does every player
 * whose chest has not opened when this plugin is disabled. With no economy
 * provider registered the chest stays closed and the player is told so.
 * {@link EnderChestFee} holds the charge, the open and the refund.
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

    private volatile EnderChestFee fee;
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
        this.fee = new EnderChestFee(this, Conduit.getRegistry().registerCaller(this), getSLF4JLogger());
        Conduit.subscribeProvider(Economy.class, this, handle -> this.economy = handle);
        getServer().getPluginManager().registerEvents(this, this);
        getSLF4JLogger().info("Ender chest access fee active: {} per open.", EnderChestFee.ACCESS_FEE);
    }

    @Override
    public void onDisable() {
        EnderChestFee charged = fee;
        if (charged != null) {
            charged.refundPending();
        }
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
        fee.chargeThenOpen(event.getPlayer(), economy);
    }
}
