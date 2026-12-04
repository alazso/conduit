package so.alaz.conduit.core.interceptor;

import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.event.EconomyTransactionInterceptor;
import so.alaz.conduit.api.event.EconomyTransactionInterceptor.InterceptContext;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.core.support.LogCapture;
import so.alaz.conduit.core.support.TestPlugins;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InterceptorBusTest {

    private static final Currency CURRENCY = SimpleCurrency.ofDefault("coins", "$", 2);

    private InterceptorBus bus;
    private Plugin plugin;

    @BeforeEach
    void setUp() {
        bus = new InterceptorBus();
        plugin = TestPlugins.named("Test");
    }

    private static InterceptContext context() {
        return new InterceptContext(UUID.randomUUID(), new BigDecimal("10.00"),
                TransactionType.WITHDRAWAL, CURRENCY, CallerToken.ANONYMOUS, null);
    }

    @Test
    void unregisterAll_removes_every_interceptor_of_the_plugin() {
        Plugin other = TestPlugins.named("Other");
        List<String> consulted = new ArrayList<>();
        bus.register(ctx -> {
            consulted.add("first");
            return true;
        }, plugin, ServicePriority.High);
        bus.register(ctx -> {
            consulted.add("second");
            return false;
        }, plugin, ServicePriority.Low);
        bus.register(ctx -> {
            consulted.add("other");
            return true;
        }, other, ServicePriority.Normal);

        bus.unregisterAll(plugin);

        assertThat(bus.size()).isEqualTo(1);
        assertThat(bus.preAuthorize(context())).isTrue();
        assertThat(consulted).containsExactly("other");
    }

    @Test
    void empty_bus_authorises() {
        assertThat(bus.preAuthorize(context())).isTrue();
    }

    @Test
    void single_veto_aborts() {
        bus.register(ctx -> false, plugin, ServicePriority.Normal);
        assertThat(bus.preAuthorize(context())).isFalse();
    }

    @Test
    void runs_highest_priority_first_and_short_circuits_on_veto() {
        List<String> order = new ArrayList<>();
        bus.register(ctx -> {
            order.add("low");
            return true;
        }, plugin, ServicePriority.Low);
        bus.register(ctx -> {
            order.add("high");
            return false;
        }, plugin, ServicePriority.Highest);

        boolean allowed = bus.preAuthorize(context());

        assertThat(allowed).isFalse();
        // Highest runs first and vetoes; low never runs.
        assertThat(order).containsExactly("high");
    }

    @Test
    void unregister_removes_interceptor() {
        EconomyTransactionInterceptor veto = ctx -> false;
        bus.register(veto, plugin, ServicePriority.Normal);
        bus.unregister(veto);

        assertThat(bus.preAuthorize(context())).isTrue();
        assertThat(bus.size()).isZero();
    }

    @Test
    void throwing_interceptor_is_a_veto_and_is_logged() {
        LogCapture log = new LogCapture();
        InterceptorBus logged = new InterceptorBus(log.logger());
        IllegalStateException failure = new IllegalStateException("policy store offline");
        List<String> order = new ArrayList<>();
        logged.register(ctx -> { throw failure; }, TestPlugins.named("PolicyGuard"), ServicePriority.High);
        logged.register(ctx -> {
            order.add("later");
            return true;
        }, plugin, ServicePriority.Low);

        boolean allowed = logged.preAuthorize(context());

        assertThat(allowed).isFalse();
        assertThat(order).isEmpty();
        assertThat(log.records()).singleElement().satisfies(record -> {
            assertThat(record.getLevel()).isEqualTo(Level.WARNING);
            assertThat(record.getMessage()).contains("PolicyGuard");
            assertThat(record.getThrown()).isSameAs(failure);
        });
    }

    @Test
    void throwing_error_from_an_interceptor_is_a_veto() {
        bus.register(ctx -> { throw new NoClassDefFoundError("stale/Policy"); }, plugin, ServicePriority.Normal);

        assertThat(bus.preAuthorize(context())).isFalse();
    }

    @Test
    void virtual_machine_error_is_not_caught() {
        bus.register(ctx -> { throw new StackOverflowError(); }, plugin, ServicePriority.Normal);

        assertThatThrownBy(() -> bus.preAuthorize(context())).isInstanceOf(StackOverflowError.class);
    }
}
