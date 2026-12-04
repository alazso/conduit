package so.alaz.conduit.core.registry;

import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.economy.BankingEconomy;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.economy.LeaderboardEconomy;
import so.alaz.conduit.api.economy.MultiCurrencyEconomy;
import so.alaz.conduit.api.economy.TransactionalEconomy;
import so.alaz.conduit.api.event.ProviderRegisterEvent;
import so.alaz.conduit.api.exception.ProviderNotFoundException;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.core.economy.DispatchInvocationHandler;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Covers one registration per economy backend, its stable id, and the handle
 * the registry creates for it.
 */
class ProviderIdentityTest {

    private static final Currency COINS = SimpleCurrency.ofDefault("coins", "$", 2);
    private static final List<Class<?>> EXTENSIONS = List.of(
            MultiCurrencyEconomy.class, TransactionalEconomy.class, BankingEconomy.class, LeaderboardEconomy.class);

    /** A composite of two extension interfaces; the registry cannot serve it. */
    interface CompositeEconomy extends MultiCurrencyEconomy, TransactionalEconomy {}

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
    void register_refuses_a_second_provider_with_the_same_id_ignoring_case() {
        registry.register(mock("Coins"), plugin, ServicePriority.Normal);

        assertThatThrownBy(() -> registry.register(mock("COINS"), plugin, ServicePriority.Highest))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Coins");
        assertThat(registry.getProviders(Economy.class)).hasSize(1);
    }

    @Test
    void getProvider_by_id_resolves_on_the_line_after_register_returns() throws Exception {
        MockEconomy coins = mock("Coins");
        registry.register(coins, plugin, ServicePriority.Normal);

        Optional<Economy> sameThread = registry.getProvider("Coins");

        assertThat(sameThread).hasValueSatisfying(handle ->
                assertThat(DispatchInvocationHandler.unwrap(handle)).isSameAs(coins));
        assertThat(sameThread).containsSame(registry.requireProvider(Economy.class));

        MockEconomy gems = mock("Gems");
        CompletableFuture<Optional<Economy>> otherThread = CompletableFuture.supplyAsync(() -> {
            registry.register(gems, plugin, ServicePriority.Low);
            return registry.getProvider("Gems");
        });

        assertThat(otherThread.get()).hasValueSatisfying(handle ->
                assertThat(DispatchInvocationHandler.unwrap(handle)).isSameAs(gems));
        assertThat(registry.getProvider("Gems")).isEqualTo(otherThread.get());
    }

    @Test
    void getProvider_by_id_ignores_case() {
        registry.register(mock("Coins"), plugin, ServicePriority.Normal);

        assertThat(registry.getProvider("cOINS")).isPresent();
        assertThat(registry.getProvider("Gems")).isEmpty();
    }

    @Test
    void with_two_backends_extension_lookup_is_empty_unless_the_active_one_implements_it() {
        Economy plain = fake("Plain");
        MockEconomy rich = mock("Rich");
        registry.register(plain, plugin, ServicePriority.High);
        registry.register(rich, plugin, ServicePriority.Normal);

        assertThat(registry.getProvider(Economy.class)).hasValueSatisfying(handle ->
                assertThat(DispatchInvocationHandler.unwrap(handle)).isSameAs(plain));
        assertThat(registry.getProvider(BankingEconomy.class)).isEmpty();
        assertThat(registry.getProvider(MultiCurrencyEconomy.class)).isEmpty();
        assertThat(registry.getProvider(TransactionalEconomy.class)).isEmpty();
        assertThat(registry.getProviderInfo(BankingEconomy.class).activeProvider()).isEmpty();
        assertThatThrownBy(() -> registry.requireProvider(BankingEconomy.class))
                .isInstanceOf(ProviderNotFoundException.class);
        assertThat(registry.getProviders(BankingEconomy.class)).singleElement().satisfies(handle ->
                assertThat(DispatchInvocationHandler.unwrap(handle)).isSameAs(rich));
    }

    @Test
    void getProviders_lists_both_in_priority_order() {
        MockEconomy low = mock("Low");
        MockEconomy high = mock("High");
        registry.register(low, plugin, ServicePriority.Low);
        registry.register(high, plugin, ServicePriority.Highest);

        assertThat(registry.getProviders(Economy.class))
                .extracting(DispatchInvocationHandler::unwrap)
                .containsExactly(high, low);
        assertThat(registry.getProviders(MultiCurrencyEconomy.class))
                .extracting(handle -> DispatchInvocationHandler.unwrap(handle))
                .containsExactly(high, low);
        assertThat(registry.getProviderInfo(Economy.class).allProviders())
                .extracting(DispatchInvocationHandler::unwrap)
                .containsExactly(high, low);
    }

    @Test
    void handle_implements_exactly_the_extensions_of_the_delegate() {
        Economy plain = fake("Plain");
        Economy multi = fake("Multi", MultiCurrencyEconomy.class);
        Economy ranked = fake("Ranked", TransactionalEconomy.class, LeaderboardEconomy.class);
        Economy composite = fake("Composite", CompositeEconomy.class);

        for (Economy delegate : List.of(plain, multi, ranked, composite)) {
            registry.register(delegate, plugin, ServicePriority.Normal);
            Economy handle = registry.getProvider(delegate.getName()).orElseThrow();

            assertThat(Economy.class.isInstance(handle)).isTrue();
            for (Class<?> extension : EXTENSIONS) {
                assertThat(extension.isInstance(handle))
                        .as("%s on %s", extension.getSimpleName(), delegate.getName())
                        .isEqualTo(extension.isInstance(delegate));
            }
            assertThat(handle).isNotInstanceOf(CompositeEconomy.class);
        }

        registry.setEconomyProviderOverride("Composite");
        assertThat(registry.getProvider(MultiCurrencyEconomy.class)).isPresent();
        assertThat(registry.getProvider(CompositeEconomy.class)).isEmpty();
    }

    @Test
    @SuppressWarnings("deprecation")
    void deprecated_typed_register_registers_the_backend_like_the_new_overload() {
        MockEconomy provider = mock("Typed");

        registry.register(BankingEconomy.class, provider, plugin, ServicePriority.Normal);

        Economy handle = registry.getProvider("Typed").orElseThrow();
        assertThat(DispatchInvocationHandler.unwrap(handle)).isSameAs(provider);
        assertThat(registry.getProvider(Economy.class)).containsSame(handle);
        assertThat(registry.getProvider(TransactionalEconomy.class)).containsSame((TransactionalEconomy) handle);
        assertThat(events.ofType(ProviderRegisterEvent.class)).singleElement().satisfies(event -> {
            assertThat(event.getService()).isEqualTo(Economy.class);
            assertThat(event.getProvider()).isSameAs(provider);
        });
        assertThatThrownBy(() -> registry.register(mock("typed"), plugin, ServicePriority.Normal))
                .isInstanceOf(IllegalStateException.class);

        registry.unregister(MultiCurrencyEconomy.class, provider);

        assertThat(registry.getProvider("Typed")).isEmpty();
    }

    @Test
    @SuppressWarnings({"deprecation", "unchecked", "rawtypes"})
    void deprecated_typed_register_refuses_a_service_the_provider_does_not_implement() {
        Economy plain = fake("Plain");
        Class service = LeaderboardEconomy.class;

        assertThatThrownBy(() -> registry.register(service, plain, plugin, ServicePriority.Normal))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(LeaderboardEconomy.class.getName());
        assertThat(registry.getProvider("Plain")).isEmpty();
    }

    @Test
    void handle_stays_bound_to_its_backend_after_an_active_change() {
        UUID alice = UUID.randomUUID();
        MockEconomy first = mock("First");
        MockEconomy second = mock("Second");
        registry.register(first, plugin, ServicePriority.Normal);
        Economy held = registry.requireProvider(Economy.class);

        registry.register(second, plugin, ServicePriority.Highest);
        held.deposit(alice, new BigDecimal("5.00")).join();

        assertThat(DispatchInvocationHandler.unwrap(registry.requireProvider(Economy.class))).isSameAs(second);
        assertThat(DispatchInvocationHandler.unwrap(held)).isSameAs(first);
        assertThat(registry.getProvider("First")).containsSame(held);
        assertThat(first.getBalance(alice).join().amount()).isEqualByComparingTo("5.00");
        assertThat(second.getBalance(alice).join().amount()).isEqualByComparingTo("0");
    }

    @Test
    void re_registering_the_same_instance_after_unregister_gets_a_new_handle() {
        MockEconomy provider = mock("Again");
        registry.register(provider, plugin, ServicePriority.Normal);
        Economy before = registry.requireProvider(Economy.class);

        assertThatThrownBy(() -> registry.register(provider, plugin, ServicePriority.Normal))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already registered");

        registry.unregister(provider);
        registry.register(provider, plugin, ServicePriority.Normal);
        Economy after = registry.requireProvider(Economy.class);

        assertThat(after).isNotSameAs(before);
        assertThat(DispatchInvocationHandler.unwrap(after)).isSameAs(provider);
        assertThat(registry.getProvider("Again")).containsSame(after);
    }

    private static MockEconomy mock(String name) {
        return MockEconomy.builder().name(name).withCurrency("coins", "$", 2).build();
    }

    /**
     * @return an economy that implements {@link Economy} plus {@code extensions}
     *         and answers only its identity methods
     */
    private static Economy fake(String name, Class<?>... extensions) {
        Class<?>[] interfaces = new Class<?>[extensions.length + 1];
        interfaces[0] = Economy.class;
        System.arraycopy(extensions, 0, interfaces, 1, extensions.length);
        return (Economy) Proxy.newProxyInstance(ProviderIdentityTest.class.getClassLoader(), interfaces,
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> name;
                    case "requiredApiVersion" -> "1.1";
                    case "defaultCurrency" -> COINS;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "Fake[" + name + "]";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
