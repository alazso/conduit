package so.alaz.conduit.bridge.template;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.Conduit;
import so.alaz.conduit.api.registry.ProviderRegistry;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Covers the unregistration step of {@link TemplateBridgePlugin#onDisable()}
 * with Conduit enabled and with Conduit disabled before the bridge.
 */
class TemplateBridgeDisableTest {

    private final TemplateEconomy economy = new TemplateEconomy();
    private final List<Object> unregistered = new ArrayList<>();

    @AfterEach
    void tearDown() {
        Conduit.shutdown();
    }

    @Test
    void unregisters_the_provider_while_conduit_is_initialised() {
        Conduit.init(recordingRegistry());

        TemplateBridgePlugin.unregister(economy);

        assertThat(unregistered).containsExactly(economy);
    }

    @Test
    void skips_unregistration_without_an_exception_when_conduit_is_not_initialised() {
        Conduit.init(recordingRegistry());
        Conduit.shutdown();

        assertThatCode(() -> TemplateBridgePlugin.unregister(economy)).doesNotThrowAnyException();
        assertThat(unregistered).isEmpty();
    }

    @Test
    void does_nothing_when_no_provider_was_registered() {
        Conduit.init(recordingRegistry());

        TemplateBridgePlugin.unregister(null);

        assertThat(unregistered).isEmpty();
    }

    /** A registry that records the provider of every {@code unregister} call and answers nothing else. */
    private ProviderRegistry recordingRegistry() {
        return (ProviderRegistry) Proxy.newProxyInstance(TemplateBridgeDisableTest.class.getClassLoader(),
                new Class<?>[]{ProviderRegistry.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("unregister")) {
                        unregistered.add(args[args.length - 1]);
                        return null;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }
}
