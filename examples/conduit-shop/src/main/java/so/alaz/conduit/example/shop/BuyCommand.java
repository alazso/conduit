package so.alaz.conduit.example.shop;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.result.EconomyResult;

import java.util.Optional;

/**
 * {@code /buy}: purchases one diamond, charging the economy the server owner
 * configured for this shop. The player makes no currency choice; the owner's
 * {@code config.yml} selection decides the tender.
 *
 * <p>The price is debited first and the diamond delivered afterwards by
 * {@link DiamondDelivery}, which deposits the price back through the same
 * economy when the diamond is not delivered.
 */
final class BuyCommand extends Command {

    private static final String PURCHASE_REASON = "Shop purchase: diamond";

    private final ConduitShopPlugin plugin;
    private final DiamondDelivery delivery;

    BuyCommand(ConduitShopPlugin plugin, DiamondDelivery delivery) {
        super("buy");
        this.plugin = plugin;
        this.delivery = delivery;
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
            case EconomyResult.Success success -> delivery.deliver(buyer, economy, success.newBalance());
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
}
