package so.alaz.conduit.example.enderfee;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.result.EconomyResult;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Charges the ender chest access fee and opens the chest of a player who paid.
 *
 * <p>The withdrawal completes on a thread the provider chooses, so the chest is
 * opened by a task on the player's own scheduler, which Folia requires. When
 * that task cannot run because the player left first (the scheduler returns no
 * task, or retires the task before it runs), the fee is deposited back through
 * the same economy. A refund that does not succeed is logged with its outcome.
 */
final class EnderChestFee {

    /** Flat fee charged per ender-chest access. Scale 0 is valid for any currency precision. */
    static final BigDecimal ACCESS_FEE = new BigDecimal("10");

    private static final String WITHDRAW_REASON = "Ender chest access fee";
    private static final String REFUND_REASON = "Ender chest access fee refund";

    private final Plugin plugin;
    private final CallerToken callerToken;
    private final Logger logger;

    EnderChestFee(Plugin plugin, CallerToken callerToken, Logger logger) {
        this.plugin = plugin;
        this.callerToken = callerToken;
        this.logger = logger;
    }

    /**
     * Withdraw the fee from {@code player} and open the ender chest when the
     * withdrawal succeeds. With no economy the chest stays closed and the
     * player is told so.
     *
     * @param player  the player who opens the chest
     * @param economy the economy handle to charge, or {@code null} when no
     *                provider is registered
     */
    void chargeThenOpen(Player player, @Nullable Economy economy) {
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
        // run returns null for a player who has already left, and calls the
        // retired callback instead of the task for one who leaves before it runs.
        ScheduledTask scheduled = player.getScheduler().run(plugin, task -> {
            player.openInventory(player.getEnderChest());
            player.sendMessage(success("Charged " + economy.format(ACCESS_FEE)
                    + "; balance now " + economy.format(newBalance) + "."));
        }, () -> refund(player, economy));
        if (scheduled == null) {
            refund(player, economy);
        }
    }

    private void refund(Player player, Economy economy) {
        CallerToken.runWith(callerToken, () -> economy
                .deposit(player.getUniqueId(), ACCESS_FEE, REFUND_REASON)
                .thenAccept(result -> {
                    if (!result.isSuccess()) {
                        refundFailed(player, economy, result.describe());
                    }
                })
                .exceptionally(throwable -> {
                    refundFailed(player, economy, String.valueOf(throwable.getMessage()));
                    return null;
                }));
    }

    private void refundFailed(Player player, Economy economy, String detail) {
        logger.warn("Refund of the ender chest fee {} to {} via {} failed: {}",
                ACCESS_FEE, player.getUniqueId(), economy.getName(), detail);
    }

    private static Component success(String message) {
        return Component.text(message, NamedTextColor.GREEN);
    }

    private static Component error(String message) {
        return Component.text(message, NamedTextColor.RED);
    }
}
