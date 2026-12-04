package so.alaz.conduit.example.shop;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;

import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.result.EconomyResult;

import java.util.Map;
import java.util.Optional;

/**
 * {@code /buy}: purchases one diamond, charging the economy the server owner
 * configured for this shop. The player makes no currency choice; the owner's
 * {@code config.yml} selection decides the tender.
 *
 * <p>The price is debited first and the diamond delivered afterwards on the
 * player's own thread. When the diamond cannot be delivered (the inventory is
 * full, the player left before delivery, or adding the item throws) the price
 * is deposited back through the same economy.
 */
final class BuyCommand extends Command {

    private static final String PURCHASE_REASON = "Shop purchase: diamond";
    private static final String REFUND_REASON = "Shop refund: diamond";

    private final ConduitShopPlugin plugin;

    BuyCommand(ConduitShopPlugin plugin) {
        super("buy");
        this.plugin = plugin;
        setDescription("Buy a diamond using the shop's configured economy.");
        setUsage("/buy");
    }

    @Override
    public boolean execute(@NotNull CommandSender sender, @NotNull String label, @NotNull String[] args) {
        if (!(sender instanceof Player buyer)) {
            sender.sendMessage(ConduitShopPlugin.error("Only players can buy."));
            return true;
        }

        Optional<Economy> resolved = plugin.resolveConfiguredEconomy();
        if (resolved.isEmpty()) {
            buyer.sendMessage(ConduitShopPlugin.error("No economy is available to charge."));
            return true;
        }

        // A registry handle runs validation, interceptors and events itself.
        Economy chosen = resolved.get();
        try {
            CallerToken.runWith(plugin.callerToken(), () ->
                    chosen.withdraw(buyer.getUniqueId(), ConduitShopPlugin.ITEM_PRICE, PURCHASE_REASON)
                            .thenAccept(result -> report(buyer, chosen, result))
                            .exceptionally(throwable -> {
                                buyer.sendMessage(ConduitShopPlugin.error("Purchase failed: " + throwable.getMessage()));
                                return null;
                            }));
        } catch (IllegalArgumentException e) {
            buyer.sendMessage(ConduitShopPlugin.error("Configured price is invalid for "
                    + chosen.getName() + ": " + e.getMessage()));
        }
        return true;
    }

    private void report(Player buyer, Economy economy, EconomyResult result) {
        switch (result) {
            case EconomyResult.Success success -> grantItem(buyer, economy, success);
            case EconomyResult.InsufficientFunds insufficient -> buyer.sendMessage(ConduitShopPlugin.error(
                    "You need " + economy.format(ConduitShopPlugin.ITEM_PRICE) + " (you have "
                            + economy.format(insufficient.balance()) + ")."));
            case EconomyResult.AccountNotFound ignored -> buyer.sendMessage(ConduitShopPlugin.error(
                    "You don't have an account in " + economy.getName() + "."));
            case EconomyResult.CurrencyNotSupported unsupported -> buyer.sendMessage(ConduitShopPlugin.error(
                    "Currency not supported: " + unsupported.currency().id() + "."));
            case EconomyResult.Rejected rejected -> buyer.sendMessage(ConduitShopPlugin.error(
                    "Purchase blocked: " + rejected.reason()));
            case EconomyResult.Unsupported unsupported -> buyer.sendMessage(ConduitShopPlugin.error(
                    "Not supported by " + economy.getName() + ": " + unsupported.feature() + "."));
            case EconomyResult.ProviderError providerError -> buyer.sendMessage(ConduitShopPlugin.error(
                    "Economy error: " + providerError.message()));
            case EconomyResult.Indeterminate indeterminate -> buyer.sendMessage(ConduitShopPlugin.error(
                    "Purchase outcome unknown, not retried: " + indeterminate.message()));
        }
    }

    private void grantItem(Player buyer, Economy economy, EconomyResult.Success success) {
        // The result can arrive on any thread; the inventory is changed on the
        // player's own thread, which Folia requires.
        ScheduledTask scheduled = buyer.getScheduler().run(plugin, task -> deliver(buyer, economy, success),
                () -> refund(buyer, economy, "you left before the diamond was delivered"));
        if (scheduled == null) {
            refund(buyer, economy, "you left before the diamond was delivered");
        }
    }

    private void deliver(Player buyer, Economy economy, EconomyResult.Success success) {
        Map<Integer, ItemStack> leftover;
        try {
            leftover = buyer.getInventory().addItem(new ItemStack(Material.DIAMOND));
        } catch (RuntimeException e) {
            plugin.getSLF4JLogger().warn("Delivering a diamond to {} failed; refunding", buyer.getName(), e);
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
                        + " (balance now " + economy.format(success.newBalance()) + ")."));
    }

    private void refund(Player buyer, Economy economy, String why) {
        CallerToken.runWith(plugin.callerToken(), () ->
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
        plugin.getSLF4JLogger().warn("Refund of {} to {} via {} failed: {}",
                ConduitShopPlugin.ITEM_PRICE, buyer.getUniqueId(), economy.getName(), detail);
        buyer.sendMessage(ConduitShopPlugin.error("Your refund failed (" + detail + "); please contact staff."));
    }
}
