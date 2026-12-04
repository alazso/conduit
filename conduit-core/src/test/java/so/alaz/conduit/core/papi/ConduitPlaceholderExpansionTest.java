package so.alaz.conduit.core.papi;

import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.Conduit;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.registry.ProviderRegistryImpl;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.catchThrowable;

class ConduitPlaceholderExpansionTest {

    private final UUID playerId = UUID.randomUUID();
    private final OfflinePlayer player = player(playerId);
    private final Plugin plugin = TestPlugins.named("Provider");

    private ProviderRegistryImpl registry;
    private ConduitPlaceholderExpansion expansion;

    @BeforeEach
    void setUp() {
        registry = new ProviderRegistryImpl(new RecordingEventPublisher(), new InterceptorBus());
        Conduit.init(registry);
        expansion = new ConduitPlaceholderExpansion("test");
    }

    @AfterEach
    void tearDown() {
        Conduit.shutdown();
    }

    @Test
    void cached_balance_from_a_replaced_provider_is_not_rendered() {
        registry.register(Economy.class, mock("Old", "100.00"), plugin, ServicePriority.Normal);
        expansion.onRequest(player, "balance");
        assertThat(expansion.onRequest(player, "balance")).isEqualTo("100.00");

        registry.register(Economy.class, mock("New", "7.00"), plugin, ServicePriority.High);

        assertThat(expansion.onRequest(player, "balance")).isEqualTo(ConduitPlaceholderExpansion.LOADING);
        assertThat(expansion.onRequest(player, "balance")).isEqualTo("7.00");
        assertThat(expansion.onRequest(player, "provider")).isEqualTo("New");
    }

    @Test
    void no_provider_renders_the_loading_marker_not_zero() {
        assertThat(expansion.onRequest(player, "balance")).isEqualTo(ConduitPlaceholderExpansion.LOADING);
        assertThat(expansion.onRequest(player, "balance_formatted")).isEqualTo(ConduitPlaceholderExpansion.LOADING);
        assertThat(expansion.onRequest(player, "provider")).isEqualTo("none");
    }

    @Test
    void synchronous_getBalance_throw_leaves_no_in_flight_entry() {
        MockEconomy backing = mock("Flaky", "12.00");
        IllegalStateException failure = new IllegalStateException("storage offline");
        AtomicInteger balanceReads = new AtomicInteger();
        Economy flaky = (Economy) Proxy.newProxyInstance(Economy.class.getClassLoader(),
                new Class<?>[]{Economy.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getBalance") && balanceReads.incrementAndGet() == 1) {
                        throw failure;
                    }
                    try {
                        return method.invoke(backing, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        registry.register(Economy.class, flaky, plugin, ServicePriority.Normal);

        Throwable first = catchThrowable(() -> expansion.onRequest(player, "balance"));
        String second = expansion.onRequest(player, "balance");

        assertThat(first).isSameAs(failure);
        assertThat(second).isEqualTo(ConduitPlaceholderExpansion.LOADING);
        assertThat(balanceReads).hasValue(2);
        assertThat(expansion.onRequest(player, "balance")).isEqualTo("12.00");
    }

    @Test
    void lookup_after_disable_does_not_throw() {
        registry.register(Economy.class, mock("Mock", "5.00"), plugin, ServicePriority.Normal);
        expansion.onRequest(player, "balance");

        Conduit.shutdown();

        assertThatNoException().isThrownBy(() -> {
            assertThat(expansion.onRequest(player, "balance")).isEqualTo(ConduitPlaceholderExpansion.LOADING);
            assertThat(expansion.onRequest(player, "balance_formatted")).isEqualTo(ConduitPlaceholderExpansion.LOADING);
            assertThat(expansion.onRequest(player, "provider")).isEqualTo("none");
            assertThat(expansion.onRequest(player, "currency_symbol")).isEmpty();
        });
    }

    private MockEconomy mock(String name, String balance) {
        return MockEconomy.builder()
                .name(name)
                .withCurrency("coins", "$", 2)
                .withAccount(playerId, new BigDecimal(balance))
                .build();
    }

    private static OfflinePlayer player(UUID uuid) {
        return (OfflinePlayer) Proxy.newProxyInstance(OfflinePlayer.class.getClassLoader(),
                new Class<?>[]{OfflinePlayer.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uuid;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "OfflinePlayer[" + uuid + "]";
                    default -> null;
                });
    }
}
