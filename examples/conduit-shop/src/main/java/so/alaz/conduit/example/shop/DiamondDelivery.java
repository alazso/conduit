package so.alaz.conduit.example.shop;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;

import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.Economy;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Delivers a paid diamond on the buyer's own thread, which Folia requires, and
 * deposits the price back through the same economy when the diamond is not
 * delivered: the inventory is full, adding the item throws, the buyer left
 * before delivery (the scheduler returns no task, or retires the task before it
 * runs), or the plugin is disabled first (the scheduler refuses the task, or
 * {@link #refundPending()} runs before the task). Each purchase is either
 * delivered or refunded, never both. A refund that does not succeed is logged
 * and the buyer is told.
 */
final class DiamondDelivery {

    private static final String REFUND_REASON = "Shop refund: diamond";
    private static final String PLAYER_LEFT = "you left before the diamond was delivered";
    private static final String SHOP_DISABLED = "the shop closed before the diamond was delivered";

    private final Plugin plugin;
    private final CallerToken callerToken;
    private final Logger logger;
    private final Supplier<ItemStack> diamond;
    private final Set<Purchase> undelivered = ConcurrentHashMap.newKeySet();

    /**
     * @param plugin      the plugin that owns the delivery tasks
     * @param callerToken the token the refunds are made with
     * @param logger      the logger for failed deliveries and refunds
     * @param diamond     creates the item one purchase delivers
     */
    DiamondDelivery(Plugin plugin, CallerToken callerToken, Logger logger, Supplier<ItemStack> diamond) {
        this.plugin = plugin;
        this.callerToken = callerToken;
        this.logger = logger;
        this.diamond = diamond;
    }

    /**
     * Deliver the diamond {@code buyer} paid for through {@code economy}.
     *
     * @param buyer      the buyer
     * @param economy    the economy the price was debited from
     * @param newBalance the buyer's balance after the debit
     */
    void deliver(Player buyer, Economy economy, BigDecimal newBalance) {
        Purchase purchase = new Purchase(buyer, economy);
        undelivered.add(purchase);
        // run returns null for a player who has already left, calls the retired
        // callback instead of the task for one who leaves before it runs, and
        // throws IllegalPluginAccessException once the plugin is disabled.
        ScheduledTask scheduled;
        try {
            scheduled = buyer.getScheduler().run(plugin, task -> {
                if (undelivered.remove(purchase)) {
                    give(buyer, economy, newBalance);
                }
            }, () -> settle(purchase, PLAYER_LEFT));
        } catch (IllegalPluginAccessException disabled) {
            settle(purchase, SHOP_DISABLED);
            return;
        }
        if (scheduled == null) {
            settle(purchase, PLAYER_LEFT);
        }
    }

    /**
     * Refund every purchase whose diamond has not been delivered yet. A delivery
     * task that runs afterwards delivers nothing. Called when the plugin is
     * disabled.
     */
    void refundPending() {
        for (Purchase purchase : undelivered) {
            settle(purchase, SHOP_DISABLED);
        }
    }

    /** Refund {@code purchase} unless it was delivered or refunded already. */
    private void settle(Purchase purchase, String why) {
        if (undelivered.remove(purchase)) {
            refund(purchase.buyer, purchase.economy, why);
        }
    }

    private void give(Player buyer, Economy economy, BigDecimal newBalance) {
        Map<Integer, ItemStack> leftover;
        try {
            leftover = buyer.getInventory().addItem(diamond.get());
        } catch (RuntimeException e) {
            logger.warn("Delivering a diamond to {} failed; refunding", buyer.getName(), e);
            refund(buyer, economy, "the diamond could not be delivered");
            return;
        }
        if (!leftover.isEmpty()) {
            refund(buyer, economy, "your inventory is full");
            return;
        }
        buyer.sendMessage(ConduitShopPlugin.success(
                "Bought a diamond for " + economy.format(ConduitShopPlugin.ITEM_PRICE)
                        + " via " + economy.getName()
                        + " (balance now " + economy.format(newBalance) + ")."));
    }

    private void refund(Player buyer, Economy economy, String why) {
        CallerToken.runWith(callerToken, () ->
                economy.deposit(buyer.getUniqueId(), ConduitShopPlugin.ITEM_PRICE, REFUND_REASON)
                        .thenAccept(result -> {
                            if (result.isSuccess()) {
                                buyer.sendMessage(ConduitShopPlugin.info("Refunded "
                                        + economy.format(ConduitShopPlugin.ITEM_PRICE) + ": " + why + "."));
                            } else {
                                refundFailed(buyer, economy, result.describe());
                            }
                        })
                        .exceptionally(throwable -> {
                            refundFailed(buyer, economy, String.valueOf(throwable.getMessage()));
                            return null;
                        }));
    }

    private void refundFailed(Player buyer, Economy economy, String detail) {
        logger.warn("Refund of {} to {} via {} failed: {}",
                ConduitShopPlugin.ITEM_PRICE, buyer.getUniqueId(), economy.getName(), detail);
        buyer.sendMessage(ConduitShopPlugin.error("Your refund failed (" + detail + "); please contact staff."));
    }

    /** One paid purchase whose diamond has not been delivered; compared by identity. */
    private static final class Purchase {

        final Player buyer;
        final Economy economy;

        Purchase(Player buyer, Economy economy) {
            this.buyer = buyer;
            this.economy = economy;
        }
    }
}
