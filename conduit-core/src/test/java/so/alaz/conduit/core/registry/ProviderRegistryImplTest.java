package so.alaz.conduit.core.registry;

import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.BankingEconomy;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.event.ActiveProviderChangeEvent;
import so.alaz.conduit.api.event.ProviderRegisterEvent;
import so.alaz.conduit.api.event.ProviderUnregisterEvent;
import so.alaz.conduit.api.exception.ProviderNotFoundException;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.support.LogCapture;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.core.support.ScriptedEconomy;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// rawtypes: ofType(ActiveProviderChangeEvent.class) uses the raw event type.
// deprecation: the typed register and unregister are the calls for non-economy types.
@SuppressWarnings({"rawtypes", "deprecation"})
class ProviderRegistryImplTest {

    // Sibling extension interfaces over a common base, mirroring the economy hierarchy.
    interface Base {}
    interface ExtA extends Base {}
    interface ExtB extends Base {}
    interface Composite extends ExtA, ExtB {}

    static final class BaseProvider implements Base {}
    static final class ExtAProvider implements ExtA {}
    static final class ExtBProvider implements ExtB {}
    static final class CompositeProvider implements Composite {}

    private RecordingEventPublisher events;
    private ProviderRegistryImpl registry;
    private Plugin plugin;

    @BeforeEach
    void setUp() {
        events = new RecordingEventPublisher();
        registry = new ProviderRegistryImpl(events, new InterceptorBus());
        plugin = TestPlugins.named("Test");
    }

    @Test
    void resolves_by_walking_the_registered_type_hierarchy() {
        ExtAProvider provider = new ExtAProvider();
        registry.register(ExtA.class, provider, plugin, ServicePriority.Normal);

        assertThat(registry.getProvider(ExtA.class)).contains(provider);
        assertThat(registry.getProvider(Base.class)).contains(provider);
        assertThat(registry.getProvider(ExtB.class)).isEmpty();
    }

    @Test
    void composite_registration_resolves_all_extension_views_to_one_instance() {
        CompositeProvider provider = new CompositeProvider();
        registry.register(Composite.class, provider, plugin, ServicePriority.High);

        assertThat(registry.getProvider(Base.class)).contains(provider);
        assertThat(registry.getProvider(ExtA.class)).contains(provider);
        assertThat(registry.getProvider(ExtB.class)).contains(provider);
        assertThat(registry.getProvider(Composite.class)).contains(provider);
    }

    @Test
    void duplicate_instance_registration_is_rejected() {
        BaseProvider provider = new BaseProvider();
        registry.register(Base.class, provider, plugin, ServicePriority.Normal);

        assertThatThrownBy(() -> registry.register(Base.class, provider, plugin, ServicePriority.High))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already registered");
    }

    @Test
    void highest_priority_wins_regardless_of_subtype_specificity() {
        BaseProvider baseHigh = new BaseProvider();
        ExtAProvider extNormal = new ExtAProvider();
        registry.register(Base.class, baseHigh, plugin, ServicePriority.High);
        registry.register(ExtA.class, extNormal, plugin, ServicePriority.Normal);

        // Subtype specificity is NOT a tiebreaker; priority is.
        assertThat(registry.getProvider(Base.class)).contains(baseHigh);
    }

    @Test
    void equal_priority_breaks_ties_by_registration_order() {
        BaseProvider first = new BaseProvider();
        BaseProvider second = new BaseProvider();
        registry.register(Base.class, first, plugin, ServicePriority.Normal);
        registry.register(Base.class, second, plugin, ServicePriority.Normal);

        assertThat(registry.getProvider(Base.class)).contains(first);
        assertThat(registry.getProviders(Base.class)).containsExactly(first, second);
    }

    @Test
    void getProviders_returns_priority_order_highest_first() {
        BaseProvider low = new BaseProvider();
        BaseProvider high = new BaseProvider();
        registry.register(Base.class, low, plugin, ServicePriority.Low);
        registry.register(Base.class, high, plugin, ServicePriority.Highest);

        assertThat(registry.getProviders(Base.class)).containsExactly(high, low);
    }

    @Test
    void requireProvider_throws_when_absent() {
        assertThatThrownBy(() -> registry.requireProvider(Base.class))
                .isInstanceOf(ProviderNotFoundException.class);
    }

    @Test
    void whenProviderAvailable_runs_immediately_if_present() {
        BaseProvider provider = new BaseProvider();
        registry.register(Base.class, provider, plugin, ServicePriority.Normal);

        AtomicReference<Base> seen = new AtomicReference<>();
        registry.whenProviderAvailable(Base.class, seen::set);

        assertThat(seen.get()).isSameAs(provider);
    }

    @Test
    void whenProviderAvailable_with_a_provider_present_runs_on_the_calling_thread_and_its_exception_reaches_the_caller() {
        registry.register(Base.class, new BaseProvider(), plugin, ServicePriority.Normal);
        IllegalStateException failure = new IllegalStateException("consumer failed");
        AtomicReference<Thread> ranOn = new AtomicReference<>();

        assertThatThrownBy(() -> registry.whenProviderAvailable(Base.class, provider -> {
            ranOn.set(Thread.currentThread());
            throw failure;
        })).isSameAs(failure);
        assertThat(ranOn.get()).isSameAs(Thread.currentThread());
    }

    @Test
    void deferred_consumer_runs_on_the_thread_of_the_change_that_made_a_provider_present_and_its_exception_is_logged()
            throws InterruptedException {
        LogCapture log = new LogCapture();
        ProviderRegistryImpl logged = new ProviderRegistryImpl(events, new InterceptorBus(), log.logger());
        ScriptedEconomy plain = new ScriptedEconomy();
        logged.register(plain, plugin, ServicePriority.High);
        logged.register(MockEconomy.builder().name("Bank").withCurrency("coins", "$", 2).build(), plugin,
                ServicePriority.Low);
        IllegalStateException failure = new IllegalStateException("consumer failed");
        AtomicReference<Thread> ranOn = new AtomicReference<>();
        logged.whenProviderAvailable(BankingEconomy.class, bank -> {
            ranOn.set(Thread.currentThread());
            throw failure;
        });
        assertThat(ranOn.get()).isNull();

        AtomicReference<Throwable> escaped = new AtomicReference<>();
        Thread unregistering = new Thread(() -> {
            try {
                logged.unregister(plain);
            } catch (Throwable thrown) {
                escaped.set(thrown);
            }
        });
        unregistering.start();
        unregistering.join();

        assertThat(ranOn.get()).isSameAs(unregistering);
        assertThat(escaped.get()).isNull();
        assertThat(log.records()).singleElement().satisfies(record -> {
            assertThat(record.getLevel()).isEqualTo(Level.WARNING);
            assertThat(record.getMessage()).contains(BankingEconomy.class.getName());
            assertThat(record.getThrown()).isSameAs(failure);
        });
    }

    @Test
    void whenProviderAvailable_defers_until_registration() {
        List<Base> seen = new ArrayList<>();
        registry.whenProviderAvailable(Base.class, seen::add);
        assertThat(seen).isEmpty();

        BaseProvider provider = new BaseProvider();
        registry.register(Base.class, provider, plugin, ServicePriority.Normal);

        assertThat(seen).containsExactly(provider);
    }

    @Test
    void register_fires_register_and_active_change_events() {
        MockEconomy provider = MockEconomy.builder().name("Only").build();
        registry.register(provider, plugin, ServicePriority.Normal);

        assertThat(events.ofType(ProviderRegisterEvent.class)).hasSize(1);
        List<ActiveProviderChangeEvent> changes = events.ofType(ActiveProviderChangeEvent.class);
        assertThat(changes).hasSize(1);
        assertThat(changes.get(0).getPreviousProvider()).isNull();
        assertThat(changes.get(0).getNewProvider()).isSameAs(registry.requireProvider(Economy.class));
    }

    @Test
    void higher_priority_registration_fires_active_change_with_previous() {
        MockEconomy normal = MockEconomy.builder().name("Normal").build();
        MockEconomy high = MockEconomy.builder().name("High").build();
        registry.register(normal, plugin, ServicePriority.Normal);
        Economy normalHandle = registry.requireProvider(Economy.class);
        events.clear();

        registry.register(high, plugin, ServicePriority.High);

        List<ActiveProviderChangeEvent> changes = events.ofType(ActiveProviderChangeEvent.class);
        assertThat(changes).hasSize(1);
        assertThat(changes.get(0).getPreviousProvider()).isSameAs(normalHandle);
        assertThat(changes.get(0).getNewProvider()).isSameAs(registry.requireProvider(Economy.class));
    }

    @Test
    void generic_registration_fires_no_active_change_event() {
        BaseProvider normal = new BaseProvider();
        BaseProvider high = new BaseProvider();

        registry.register(Base.class, normal, plugin, ServicePriority.Normal);
        registry.register(Base.class, high, plugin, ServicePriority.High);
        registry.unregister(Base.class, high);

        assertThat(events.ofType(ProviderRegisterEvent.class)).hasSize(2);
        assertThat(events.ofType(ProviderUnregisterEvent.class)).hasSize(1);
        assertThat(events.ofType(ActiveProviderChangeEvent.class)).isEmpty();
    }

    @Test
    void unregister_removes_and_fires_unregister_event() {
        BaseProvider provider = new BaseProvider();
        registry.register(Base.class, provider, plugin, ServicePriority.Normal);
        events.clear();

        registry.unregister(Base.class, provider);

        assertThat(registry.getProvider(Base.class)).isEmpty();
        assertThat(events.ofType(ProviderUnregisterEvent.class)).hasSize(1);
    }

    @Test
    void registerCaller_is_idempotent() {
        CallerToken first = registry.registerCaller(plugin);
        CallerToken second = registry.registerCaller(plugin);

        assertThat(first).isSameAs(second);
        assertThat(first.pluginName()).isEqualTo("Test");
    }

    @Test
    void a_plugin_that_is_not_enabled_cannot_register() {
        Plugin gone = TestPlugins.disabled("Gone");
        InterceptorBus bus = new InterceptorBus();
        ProviderRegistryImpl guarded = new ProviderRegistryImpl(events, bus);
        List<Economy> calls = new ArrayList<>();

        assertThatThrownBy(() -> guarded.register(economy("Late"), gone, ServicePriority.Normal))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Gone");
        assertThatThrownBy(() -> guarded.register(Base.class, new BaseProvider(), gone, ServicePriority.Normal))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> guarded.subscribeProvider(Economy.class, gone, calls::add))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> guarded.registerCaller(gone)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> guarded.registerInterceptor(context -> false, gone, ServicePriority.Normal))
                .isInstanceOf(IllegalStateException.class);

        guarded.register(economy("Active"), plugin, ServicePriority.Normal);

        assertThat(guarded.getProviders(Economy.class)).extracting(Economy::getName).containsExactly("Active");
        assertThat(guarded.getProvider(Base.class)).isEmpty();
        assertThat(calls).isEmpty();
        assertThat(bus.size()).isZero();
    }

    @Test
    void a_deferred_consumer_of_a_disabled_plugin_registers_nothing_and_is_logged() {
        LogCapture log = new LogCapture();
        InterceptorBus bus = new InterceptorBus();
        ProviderRegistryImpl guarded = new ProviderRegistryImpl(events, bus, log.logger());
        Plugin gone = TestPlugins.disabled("Gone");
        List<Economy> calls = new ArrayList<>();
        guarded.whenProviderAvailable(Economy.class,
                handle -> guarded.registerInterceptor(context -> false, gone, ServicePriority.Normal));
        guarded.whenProviderAvailable(Economy.class, handle -> guarded.subscribeProvider(Economy.class, gone, calls::add));
        guarded.whenProviderAvailable(Economy.class, handle -> guarded.register(economy("Late"), gone, ServicePriority.High));
        guarded.whenProviderAvailable(Economy.class, handle -> guarded.registerCaller(gone));

        guarded.register(economy("Active"), plugin, ServicePriority.Normal);
        guarded.register(economy("Next"), plugin, ServicePriority.Highest);

        assertThat(log.records()).hasSize(4).allSatisfy(record -> {
            assertThat(record.getLevel()).isEqualTo(Level.WARNING);
            assertThat(record.getThrown()).isInstanceOf(IllegalStateException.class).hasMessageContaining("Gone");
        });
        assertThat(bus.size()).isZero();
        assertThat(calls).isEmpty();
        assertThat(guarded.getProviders(Economy.class)).extracting(Economy::getName).containsExactly("Next", "Active");
    }

    @Test
    void throwing_deferred_consumer_is_isolated_and_register_returns() {
        LogCapture log = new LogCapture();
        ProviderRegistryImpl isolated = new ProviderRegistryImpl(events, new InterceptorBus(), log.logger());
        IllegalStateException failure = new IllegalStateException("consumer failed");
        AtomicInteger healthyCalls = new AtomicInteger();
        isolated.whenProviderAvailable(Base.class, provider -> { throw failure; });
        isolated.whenProviderAvailable(Base.class, provider -> healthyCalls.incrementAndGet());
        BaseProvider provider = new BaseProvider();

        isolated.register(Base.class, provider, plugin, ServicePriority.Normal);

        assertThat(isolated.getProvider(Base.class)).contains(provider);
        assertThat(healthyCalls).hasValue(1);
        assertThat(log.records()).singleElement().satisfies(record -> {
            assertThat(record.getLevel()).isEqualTo(Level.WARNING);
            assertThat(record.getMessage()).contains(Base.class.getName());
            assertThat(record.getThrown()).isSameAs(failure);
        });

        isolated.register(Base.class, new BaseProvider(), plugin, ServicePriority.Low);

        assertThat(healthyCalls).hasValue(1);
    }

    @Test
    void throwing_event_publisher_does_not_fail_register() {
        LogCapture log = new LogCapture();
        IllegalStateException failure = new IllegalStateException("publisher failed");
        ProviderRegistryImpl isolated = new ProviderRegistryImpl(event -> {
            throw failure;
        }, new InterceptorBus(), log.logger());
        List<Base> seen = new ArrayList<>();
        isolated.whenProviderAvailable(Base.class, seen::add);
        BaseProvider provider = new BaseProvider();

        isolated.register(Base.class, provider, plugin, ServicePriority.Normal);
        isolated.unregister(Base.class, provider);

        assertThat(seen).containsExactly(provider);
        assertThat(isolated.getProvider(Base.class)).isEmpty();
        assertThat(log.records())
                .hasSize(2)
                .allSatisfy(record -> assertThat(record.getThrown()).isSameAs(failure));
    }

    private static MockEconomy economy(String name) {
        return MockEconomy.builder().name(name).withCurrency("coins", "$", 2).build();
    }
}
