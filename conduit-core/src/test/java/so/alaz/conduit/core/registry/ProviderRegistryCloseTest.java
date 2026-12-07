package so.alaz.conduit.core.registry;

import org.bukkit.Server;
import org.bukkit.event.Event;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.ServicePriority;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.economy.BankingEconomy;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.event.ActiveProviderChangeEvent;
import so.alaz.conduit.api.event.EconomyTransactionInterceptor;
import so.alaz.conduit.api.event.ProviderUnregisterEvent;
import so.alaz.conduit.api.exception.ProviderNotFoundException;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.core.events.BukkitEventPublisher;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.scheduler.SchedulerAdapter;
import so.alaz.conduit.core.support.LogCapture;
import so.alaz.conduit.core.support.ScriptedEconomy;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Covers {@link ProviderRegistryImpl#close()}, which Conduit calls when it is
 * disabled. The registry publishes through {@link BukkitEventPublisher} on a
 * scheduler that, like Paper's, refuses tasks once Conduit is disabled.
 */
class ProviderRegistryCloseTest {

    private static final UUID ALICE = new UUID(0, 1);
    private static final BigDecimal TEN = new BigDecimal("10.00");

    private final List<Event> called = new CopyOnWriteArrayList<>();
    private ConduitScheduler scheduler;
    private LogCapture log;
    private InterceptorBus interceptors;
    private ProviderRegistryImpl registry;
    private Plugin ledger;
    private Plugin bridge;

    @BeforeEach
    void setUp() {
        scheduler = new ConduitScheduler();
        log = new LogCapture();
        interceptors = new InterceptorBus(log.logger());
        registry = new ProviderRegistryImpl(new BukkitEventPublisher(server(called), scheduler), interceptors,
                log.logger());
        ledger = TestPlugins.named("Ledger");
        bridge = TestPlugins.named("ConduitEssentialsX");
    }

    @Test
    void close_retires_every_handle_and_leaves_no_provider() {
        ScriptedEconomy scripted = new ScriptedEconomy();
        MockEconomy mock = economy("Mock");
        registry.register(scripted, ledger, ServicePriority.High);
        registry.register(mock, bridge, ServicePriority.Normal);
        Economy active = registry.requireProvider(Economy.class);
        Economy other = registry.getProvider("Mock").orElseThrow();

        disableConduit();

        assertRetired(active.deposit(ALICE, TEN).join());
        assertRetired(other.deposit(ALICE, TEN).join());
        assertThat(scripted.calls()).isEmpty();
        assertThatThrownBy(() -> other.getBalance(ALICE).join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(ProviderNotFoundException.class);
        assertThat(registry.getProvider(Economy.class)).isEmpty();
        assertThat(registry.getProviders(Economy.class)).isEmpty();
        assertThat(registry.getProvider("Scripted")).isEmpty();
        assertThat(registry.getProvider("Mock")).isEmpty();
        assertThat(registry.getProviderInfo(Economy.class).allProviders()).isEmpty();
        assertThatThrownBy(() -> registry.requireProvider(Economy.class))
                .isInstanceOf(ProviderNotFoundException.class);
    }

    @Test
    void close_publishes_no_event_calls_no_consumer_and_logs_nothing() {
        List<Economy> subscribed = new ArrayList<>();
        List<BankingEconomy> waiting = new ArrayList<>();
        registry.subscribeProvider(Economy.class, ledger, subscribed::add);
        registry.whenProviderAvailable(BankingEconomy.class, waiting::add);
        registry.registerInterceptor(context -> true, bridge, ServicePriority.Normal);
        registry.registerCaller(bridge);
        registry.register(new ScriptedEconomy(), ledger, ServicePriority.Normal);
        called.clear();
        subscribed.clear();

        disableConduit();

        assertThat(called).isEmpty();
        assertThat(scheduler.refused).isZero();
        assertThat(subscribed).isEmpty();
        assertThat(waiting).isEmpty();
        assertThat(interceptors.size()).isZero();
        assertThat(log.records()).isEmpty();
    }

    @Test
    @SuppressWarnings("deprecation")
    void unregister_and_purge_after_close_publish_nothing_and_log_nothing() {
        ScriptedEconomy provider = new ScriptedEconomy();
        MockEconomy mock = economy("Mock");
        EconomyTransactionInterceptor interceptor = context -> true;
        Consumer<Economy> consumer = handle -> { };
        registry.register(provider, ledger, ServicePriority.Normal);
        registry.register(mock, bridge, ServicePriority.Low);
        registry.registerInterceptor(interceptor, ledger, ServicePriority.Normal);
        registry.subscribeProvider(Economy.class, ledger, consumer);
        called.clear();

        disableConduit();
        registry.unregister(provider);
        registry.unregister(Economy.class, mock);
        registry.purge(ledger);
        registry.purge(bridge);
        registry.unsubscribeProvider(consumer);
        registry.unregisterInterceptor(interceptor);

        assertThat(called).isEmpty();
        assertThat(scheduler.refused).isZero();
        assertThat(log.records()).isEmpty();
    }

    @Test
    @SuppressWarnings("deprecation")
    void registration_calls_after_close_throw_IllegalStateException_and_register_nothing() {
        disableConduit();

        assertThatThrownBy(() -> registry.register(new ScriptedEconomy(), ledger, ServicePriority.Normal))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Conduit is disabled");
        assertThatThrownBy(() -> registry.register(Economy.class, economy("Mock"), ledger, ServicePriority.Normal))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> registry.register(Runnable.class, () -> { }, ledger, ServicePriority.Normal))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> registry.subscribeProvider(Economy.class, ledger, handle -> { }))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> registry.whenProviderAvailable(Economy.class, handle -> { }))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> registry.registerCaller(ledger))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> registry.registerInterceptor(context -> false, ledger, ServicePriority.Normal))
                .isInstanceOf(IllegalStateException.class);

        assertThat(registry.getProviders(Economy.class)).isEmpty();
        assertThat(registry.getProvider(Runnable.class)).isEmpty();
        assertThat(interceptors.size()).isZero();
        assertThat(called).isEmpty();
        assertThat(log.records()).isEmpty();
    }

    @Test
    void closing_twice_has_no_effect() {
        registry.register(new ScriptedEconomy(), ledger, ServicePriority.Normal);
        called.clear();

        disableConduit();

        assertThatCode(registry::close).doesNotThrowAnyException();
        assertThat(called).isEmpty();
        assertThat(log.records()).isEmpty();
    }

    @Test
    void a_normal_stop_publishes_the_purge_of_each_dependent_and_close_adds_nothing() {
        registry.register(new ScriptedEconomy(), ledger, ServicePriority.High);
        registry.register(economy("Mock"), bridge, ServicePriority.Normal);
        called.clear();

        registry.purge(bridge);
        registry.purge(ledger);

        assertThat(called).hasExactlyElementsOfTypes(
                ProviderUnregisterEvent.class,
                ProviderUnregisterEvent.class,
                ActiveProviderChangeEvent.class);
        ActiveProviderChangeEvent<?> change = (ActiveProviderChangeEvent<?>) called.get(2);
        assertThat(change.getNewProvider()).isNull();

        disableConduit();

        assertThat(called).hasSize(3);
        assertThat(scheduler.refused).isZero();
        assertThat(log.records()).isEmpty();
    }

    /** As {@code ConduitPlugin.onDisable}: Conduit is no longer enabled when the registry closes. */
    private void disableConduit() {
        scheduler.enabled = false;
        registry.close();
    }

    private static void assertRetired(EconomyResult result) {
        assertThat(result).isInstanceOfSatisfying(EconomyResult.Rejected.class,
                rejected -> assertThat(rejected.code()).isEqualTo(EconomyResult.Rejected.PROVIDER_RETIRED));
    }

    private static MockEconomy economy(String name) {
        return MockEconomy.builder().name(name).withCurrency("coins", "$", 2).build();
    }

    /** A server whose plugin manager records every event it is asked to call. */
    private static Server server(List<Event> called) {
        PluginManager manager = (PluginManager) Proxy.newProxyInstance(
                ProviderRegistryCloseTest.class.getClassLoader(),
                new Class<?>[]{PluginManager.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("callEvent")) {
                        called.add((Event) args[0]);
                        return null;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        return (Server) Proxy.newProxyInstance(
                ProviderRegistryCloseTest.class.getClassLoader(),
                new Class<?>[]{Server.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getPluginManager")) {
                        return manager;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    /**
     * Runs a task at once while Conduit is enabled and, like Paper's
     * schedulers, refuses it with {@link IllegalPluginAccessException} once
     * Conduit is disabled.
     */
    private static final class ConduitScheduler implements SchedulerAdapter {

        volatile boolean enabled = true;
        volatile int refused;

        @Override
        public void runAsync(@NotNull Runnable task) {
            run(task);
        }

        @Override
        public void runGlobal(@NotNull Runnable task) {
            run(task);
        }

        private void run(Runnable task) {
            if (!enabled) {
                refused++;
                throw new IllegalPluginAccessException("Plugin attempted to register task while disabled");
            }
            task.run();
        }
    }
}
