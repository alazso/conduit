package so.alaz.conduit.example.shop;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.jetbrains.annotations.NotNull;

import so.alaz.conduit.api.Conduit;
import so.alaz.conduit.api.economy.Economy;

import java.util.List;

/**
 * {@code /economies}: lists every registered economy with
 * {@code getProviders(Economy.class)} and reports its id and currency, so the
 * server owner knows which ids are valid to put in {@code config.yml}. Also
 * shows whether the configured id resolves with {@code getProvider(String)} and
 * which economy this shop currently uses.
 */
final class EconomiesCommand extends Command {

    private final ConduitShopPlugin plugin;

    EconomiesCommand(ConduitShopPlugin plugin) {
        super("economies");
        this.plugin = plugin;
        setDescription("List all economies registered with Conduit.");
        setUsage("/economies");
    }

    @Override
    public boolean execute(@NotNull CommandSender sender, @NotNull String label, @NotNull String[] args) {
        List<Economy> economies = Conduit.getRegistry().getProviders(Economy.class);
        if (economies.isEmpty()) {
            sender.sendMessage(ConduitShopPlugin.error("No economies are registered."));
            return true;
        }

        String active = plugin.activeEconomy().map(Economy::getName).orElse("");
        sender.sendMessage(ConduitShopPlugin.info("Registered economies (priority order):"));
        for (Economy economy : economies) {
            String marker = economy.getName().equalsIgnoreCase(active) ? " (active)" : "";
            sender.sendMessage(ConduitShopPlugin.info("  - " + economy.getName()
                    + ": currency " + economy.defaultCurrency().id()
                    + ", e.g. " + economy.format(ConduitShopPlugin.ITEM_PRICE) + marker));
        }

        String configured = plugin.configuredEconomyName();
        boolean auto = configured.isEmpty() || configured.equalsIgnoreCase("auto");
        String configuredLabel = auto ? "auto (active provider)"
                : configured + (Conduit.getRegistry().getProvider(configured).isPresent() ? "" : " (not registered)");
        String usingNow = plugin.resolveConfiguredEconomy().map(Economy::getName).orElse("none");
        sender.sendMessage(ConduitShopPlugin.info(
                "Shop config economy = " + configuredLabel + "; charging via: " + usingNow));
        sender.sendMessage(ConduitShopPlugin.info(
                "Server owner: set 'economy' in this plugin's config.yml to one of the ids above."));
        return true;
    }
}
