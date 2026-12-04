package so.alaz.conduit.core.registry;

import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.capability.Capable;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.event.ActiveProviderChangeEvent;
import so.alaz.conduit.api.event.EconomyTransactionEvent;
import so.alaz.conduit.api.event.EconomyTransactionInterceptor.InterceptContext;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.core.economy.DispatchInvocationHandler;
import so.alaz.conduit.core.events.EventPublisher;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Covers {@link ActiveProviderChangeEvent}: one event per change of the active
 * economy backend, with handles as payload.
 */
@SuppressWarnings("rawtypes")
class ActiveProviderChangeTest {

    private static final UUID ALICE = new UUID(0, 1);

    private RecordingEventPublisher events;
    private InterceptorBus interceptors;
    private ProviderRegistryImpl registry;
    private Plugin plugin;

    @BeforeEach
    void setUp() {
        events = new RecordingEventPublisher();
        interceptors = new InterceptorBus();
        registry = new ProviderRegistryImpl(events, interceptors);
        plugin = TestPlugins.named("Test");
    }

    @Test
    void override_change_that_switches_the_active_backend_fires_one_change_event() {
        registry.register(mock("High"), plugin, ServicePriority.High);
        registry.register(mock("Low"), plugin, ServicePriority.Low);
        Economy high = registry.getProvider("High").orElseThrow();
        Economy low = registry.getProvider("Low").orElseThrow();
        events.clear();

        registry.setEconomyProviderOverride("low");

        assertThat(changes()).singleElement().satisfies(change -> {
            assertThat(change.getPreviousProvider()).isSameAs(high);
            assertThat(change.getNewProvider()).isSameAs(low);
        });

        events.clear();
        registry.setEconomyProviderOverride("LOW");
        registry.setEconomyProviderOverride("Missing");
        assertThat(changes()).singleElement().satisfies(change -> {
            assertThat(change.getPreviousProvider()).isSameAs(low);
            assertThat(change.getNewProvider()).isSameAs(high);
        });

        events.clear();
        registry.setEconomyProviderOverride(null);
        assertThat(changes()).isEmpty();
    }

    @Test
    void change_event_carries_the_handle_and_fires_on_last_removal_with_null_new_provider() {
        MockEconomy provider = mock("Only");

        registry.register(provider, plugin, ServicePriority.Normal);
        Economy handle = registry.requireProvider(Economy.class);
        registry.unregister(provider);

        List<ActiveProviderChangeEvent> changes = changes();
        assertThat(changes).hasSize(2);
        assertThat(changes.get(0).getService()).isEqualTo(Economy.class);
        assertThat(changes.get(0).getPreviousProvider()).isNull();
        assertThat(changes.get(0).getNewProvider()).isSameAs(handle);
        assertThat(changes.get(0).getNewProvider()).isNotSameAs(provider);
        assertThat(changes.get(1).getPreviousProvider()).isSameAs(handle);
        assertThat(changes.get(1).getNewProvider()).isNull();
    }

    @Test
    void no_change_event_for_Capable() {
        registry.register(mock("First"), plugin, ServicePriority.Normal);
        registry.register(mock("Second"), plugin, ServicePriority.High);
        registry.purge(plugin);

        assertThat(changes()).hasSize(3).allSatisfy(change ->
                assertThat(change.getService()).isEqualTo(Economy.class).isNotEqualTo(Capable.class));
    }

    @Test
    void previous_provider_is_the_old_handle() {
        MockEconomy first = mock("First");
        MockEconomy second = mock("Second");
        registry.register(first, plugin, ServicePriority.Normal);
        Economy firstHandle = registry.requireProvider(Economy.class);
        registry.register(second, plugin, ServicePriority.High);
        Economy secondHandle = registry.requireProvider(Economy.class);
        events.clear();

        registry.unregister(second);

        assertThat(changes()).singleElement().satisfies(change -> {
            assertThat(change.getPreviousProvider()).isSameAs(secondHandle);
            assertThat(change.getNewProvider()).isSameAs(firstHandle);
            EconomyResult retired = ((Economy) change.getPreviousProvider()).deposit(ALICE, BigDecimal.ONE).join();
            assertThat(retired).isInstanceOfSatisfying(EconomyResult.Rejected.class, rejected ->
                    assertThat(rejected.code()).isEqualTo(EconomyResult.Rejected.PROVIDER_RETIRED));
        });
    }

    @Test
    void payload_is_the_object_getProvider_returns() {
        List<Object> payloads = new ArrayList<>();
        List<Object> resolved = new ArrayList<>();
        EventPublisher probing = event -> {
            if (event instanceof ActiveProviderChangeEvent<?> change) {
                payloads.add(change.getNewProvider());
                resolved.add(registry.getProvider(Economy.class).orElse(null));
            }
        };
        registry = new ProviderRegistryImpl(probing, interceptors);
        MockEconomy first = mock("First");

        registry.register(first, plugin, ServicePriority.Normal);
        registry.register(mock("Second"), plugin, ServicePriority.High);
        registry.setEconomyProviderOverride("First");

        assertThat(payloads).hasSize(3);
        for (int i = 0; i < payloads.size(); i++) {
            assertThat(payloads.get(i)).isSameAs(resolved.get(i));
            assertThat(DispatchInvocationHandler.isDecorated((Economy) payloads.get(i))).isTrue();
        }
        assertThat(payloads.get(2)).isSameAs(registry.getProvider("First").orElseThrow());
    }

    @Test
    void mutation_through_the_payload_runs_validation_and_interceptors() {
        List<InterceptContext> consulted = new CopyOnWriteArrayList<>();
        interceptors.register(context -> {
            consulted.add(context);
            return true;
        }, plugin, ServicePriority.Normal);
        MockEconomy provider = mock("Only");
        registry.register(provider, plugin, ServicePriority.Normal);
        Economy payload = (Economy) changes().get(0).getNewProvider();

        assertThatThrownBy(() -> payload.deposit(ALICE, new BigDecimal("0.001")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> payload.deposit(ALICE, new BigDecimal("-1.00")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(consulted).isEmpty();

        EconomyResult result = payload.deposit(ALICE, new BigDecimal("2.50")).join();

        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        assertThat(consulted).singleElement().satisfies(context -> assertThat(context.target()).isEqualTo(ALICE));
        assertThat(events.ofType(EconomyTransactionEvent.class)).hasSize(1);
        assertThat(provider.getBalance(ALICE).join().amount()).isEqualByComparingTo("2.50");
    }

    private List<ActiveProviderChangeEvent> changes() {
        return events.ofType(ActiveProviderChangeEvent.class);
    }

    private static MockEconomy mock(String name) {
        return MockEconomy.builder().name(name).withCurrency("coins", "$", 2).build();
    }
}
