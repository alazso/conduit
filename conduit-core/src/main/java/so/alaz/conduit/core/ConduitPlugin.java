package so.alaz.conduit.core;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import so.alaz.conduit.api.Conduit;
import so.alaz.conduit.core.command.ConduitCommand;
import so.alaz.conduit.core.events.BukkitEventPublisher;
import so.alaz.conduit.core.events.EventPublisher;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.metrics.MetricsService;
import so.alaz.conduit.core.papi.ConduitPlaceholderExpansion;
import so.alaz.conduit.core.registry.ProviderRegistryImpl;
import so.alaz.conduit.core.scheduler.SchedulerAdapter;
import so.alaz.conduit.core.scheduler.SchedulerAdapterImpl;
import so.alaz.conduit.core.update.UpdateChecker;

import java.net.URI;

/**
 * Conduit runtime entry point. Constructs the registry, interceptor bus, event
 * publisher, and scheduler; installs the {@link Conduit} static facade and the
 * economy dispatch decorator; then registers the operator surface.
 */
@ApiStatus.Internal
public final class ConduitPlugin extends JavaPlugin {

    private static final URI LATEST_RELEASE_ENDPOINT =
            URI.create("https://api.github.com/repos/alazso/conduit/releases/latest");

    /** Value of {@code metrics.enabled} when the config file does not set it. */
    static final boolean METRICS_DEFAULT = true;

    private InterceptorBus interceptors;
    private ProviderRegistryImpl registry;
    private SchedulerAdapter scheduler;
    private EventPublisher eventPublisher;
    private MetricsService metrics;
    private ConduitCommand command;
    private ConduitPlaceholderExpansion placeholders;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        this.scheduler = new SchedulerAdapterImpl(this);
        this.eventPublisher = new BukkitEventPublisher(getServer(), scheduler);
        this.interceptors = new InterceptorBus(getLogger());
        this.registry = new ProviderRegistryImpl(eventPublisher, interceptors, getLogger());

        Conduit.init(registry);
        getServer().getPluginManager().registerEvents(new PluginDisableListener(registry), this);

        applyProviderOverride();
        registerCommand();
        registerPlaceholders();
        startMetrics();
        startUpdateChecker();

        getComponentLogger().info(Component.text("Conduit ", NamedTextColor.GREEN)
                .append(Component.text(getPluginMeta().getVersion(), NamedTextColor.AQUA))
                .append(Component.text(" enabled, economy abstraction ready.", NamedTextColor.GREEN)));
    }

    @Override
    public void onDisable() {
        if (metrics != null) {
            metrics.shutdown();
        }
        unregisterCommand();
        unregisterPlaceholders();
        if (registry != null) {
            registry.close();
        }
        Conduit.shutdown();
    }

    private void registerCommand() {
        this.command = new ConduitCommand(this);
        getServer().getCommandMap().register("conduit", command);
    }

    private void unregisterCommand() {
        if (command == null) {
            return;
        }
        command.unregister(getServer().getCommandMap());
        // Drop any aliases/labels still pointing at our command so a /reload
        // re-enable does not collide with a stale registration.
        getServer().getCommandMap().getKnownCommands().values().removeIf(c -> c == command);
        command = null;
    }

    private void registerPlaceholders() {
        if (!isPluginPresent("PlaceholderAPI")) {
            return;
        }
        ConduitPlaceholderExpansion expansion = new ConduitPlaceholderExpansion(getPluginMeta().getVersion());
        expansion.register();
        this.placeholders = expansion;
        getComponentLogger().info(Component.text("Registered PlaceholderAPI expansion.", NamedTextColor.GREEN));
    }

    private void unregisterPlaceholders() {
        if (placeholders == null) {
            return;
        }
        placeholders.unregister();
        placeholders = null;
    }

    private void applyProviderOverride() {
        String override = getConfig().getString("economy.provider-override", "").trim();
        registry.setEconomyProviderOverride(override.isEmpty() ? null : override);
        // A global task scheduled during startup runs on the first server tick, after every plugin has enabled.
        scheduler.runGlobal(registry::armOverrideWarning);
        if (!override.isEmpty()) {
            getComponentLogger().info(Component.text("Economy provider override active: '", NamedTextColor.AQUA)
                    .append(Component.text(override, NamedTextColor.WHITE))
                    .append(Component.text("'.", NamedTextColor.AQUA)));
        }
    }

    private void startMetrics() {
        if (!getConfig().getBoolean("metrics.enabled", METRICS_DEFAULT)) {
            return;
        }
        this.metrics = new MetricsService(this, registry,
                () -> !getConfig().getString("economy.provider-override", "").trim().isEmpty(),
                () -> isPluginPresent("PlaceholderAPI"),
                getConfig().getBoolean("metrics.debug", false));
        this.metrics.ready();
    }

    private void startUpdateChecker() {
        if (!getConfig().getBoolean("update-checker.enabled", true)) {
            return;
        }
        new UpdateChecker(getPluginMeta().getVersion(), LATEST_RELEASE_ENDPOINT,
                scheduler::runAsync, getComponentLogger()).checkAsync();
    }

    private boolean isPluginPresent(String name) {
        return getServer().getPluginManager().getPlugin(name) != null;
    }

    /**
     * @return the runtime provider registry
     */
    public @NotNull ProviderRegistryImpl registry() {
        return registry;
    }

    /**
     * @return the runtime scheduler adapter
     */
    public @NotNull SchedulerAdapter scheduler() {
        return scheduler;
    }

    /**
     * Purges the registrations of every plugin that is disabled. While the
     * server is stopping, it disarms the unmatched override warning before the
     * purge, so no provider that leaves at shutdown logs that warning.
     */
    private static final class PluginDisableListener implements Listener {

        private final ProviderRegistryImpl registry;

        PluginDisableListener(ProviderRegistryImpl registry) {
            this.registry = registry;
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onPluginDisable(PluginDisableEvent event) {
            if (event.getPlugin().getServer().isStopping()) {
                registry.disarmOverrideWarning();
            }
            registry.purge(event.getPlugin());
        }
    }
}
