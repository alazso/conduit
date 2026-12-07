package so.alaz.conduit.bridge.playerpoints;

import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.Conduit;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.registry.ProviderRegistryImpl;

import java.lang.reflect.Proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Covers the unregistration step of {@link PlayerPointsBridgePlugin#onDisable()}
 * with Conduit enabled and with Conduit disabled before the bridge.
 */
class PlayerPointsBridgeDisableTest {

    private final PlayerPointsEconomy economy = new PlayerPointsEconomy(new FakePlayerPointsBackend(), Runnable::run);
    private ProviderRegistryImpl registry;

    @BeforeEach
    void setUp() {
        registry = new ProviderRegistryImpl(event -> { }, new InterceptorBus());
        registry.register(economy, plugin("ConduitPlayerPoints"), ServicePriority.Normal);
    }

    @AfterEach
    void tearDown() {
        Conduit.shutdown();
    }

    @Test
    void unregisters_the_provider_while_conduit_is_initialised() {
        Conduit.init(registry);

        PlayerPointsBridgePlugin.unregister(economy);

        assertThat(registry.getProvider("PlayerPoints")).isEmpty();
        assertThat(registry.getProviders(Economy.class)).isEmpty();
    }

    @Test
    void skips_unregistration_without_an_exception_when_conduit_is_not_initialised() {
        Conduit.init(registry);
        Conduit.shutdown();

        assertThatCode(() -> PlayerPointsBridgePlugin.unregister(economy)).doesNotThrowAnyException();
        assertThat(registry.getProvider("PlayerPoints")).isPresent();
    }

    @Test
    void does_nothing_when_no_provider_was_registered() {
        assertThatCode(() -> PlayerPointsBridgePlugin.unregister(null)).doesNotThrowAnyException();
    }

    private static Plugin plugin(String name) {
        return (Plugin) Proxy.newProxyInstance(PlayerPointsBridgeDisableTest.class.getClassLoader(),
                new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> name;
                    case "isEnabled" -> true;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "Plugin[" + name + "]";
                    default -> method.getReturnType() == boolean.class ? false : null;
                });
    }
}
