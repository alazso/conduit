package so.alaz.conduit.core.economy;

import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.economy.BankingEconomy;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.economy.MultiCurrencyEconomy;
import so.alaz.conduit.api.economy.TransactionalEconomy;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Covers the dispatcher's refusal of a transfer whose source equals its
 * destination on the base, currency and idempotent paths.
 */
class EconomyDispatcherSelfTransferTest {

    private static final Currency GEMS = new SimpleCurrency("gems", "gem", "gems", "G", 0, false);
    private static final BigDecimal TEN = new BigDecimal("10");

    private final UUID alice = UUID.randomUUID();
    private final List<String> providerCalls = new CopyOnWriteArrayList<>();
    private final AtomicInteger interceptorCalls = new AtomicInteger();

    private MockEconomy backing;
    private RecordingEventPublisher events;
    private EconomyDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        backing = MockEconomy.builder()
                .withCurrency("coins", "$", 2)
                .withCurrency(GEMS)
                .withAccount(alice, new BigDecimal("100.00"))
                .build();
        events = new RecordingEventPublisher();
        InterceptorBus interceptors = new InterceptorBus();
        interceptors.register(ctx -> {
            interceptorCalls.incrementAndGet();
            return true;
        }, TestPlugins.named("Recorder"), ServicePriority.Normal);
        dispatcher = new EconomyDispatcher(recording(backing), interceptors, events);
    }

    @Test
    void base_transfer_to_self_throws_before_provider_interceptors_and_events() {
        assertThatThrownBy(() -> dispatcher.transfer(alice, alice, TEN))
                .isInstanceOf(IllegalArgumentException.class);

        assertNothingHappened();
    }

    @Test
    void base_transfer_with_reason_to_self_throws_before_provider_interceptors_and_events() {
        assertThatThrownBy(() -> dispatcher.transfer(alice, alice, TEN, "self"))
                .isInstanceOf(IllegalArgumentException.class);

        assertNothingHappened();
    }

    @Test
    void currency_transfer_to_self_throws_before_provider_interceptors_and_events() {
        assertThatThrownBy(() -> dispatcher.transfer(alice, alice, TEN, GEMS))
                .isInstanceOf(IllegalArgumentException.class);

        assertNothingHappened();
    }

    @Test
    void idempotent_transfer_to_self_throws_before_provider_interceptors_and_events() {
        assertThatThrownBy(() -> dispatcher.transferIdempotent(alice, alice, TEN, UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);

        assertNothingHappened();
    }

    @Test
    void transfer_between_distinct_accounts_still_reaches_the_provider() {
        UUID bob = UUID.randomUUID();

        dispatcher.transfer(alice, bob, TEN).join();

        assertThat(providerCalls).contains("execute");
        assertThat(backing.getBalance(bob).join().amount()).isEqualByComparingTo("10");
    }

    private void assertNothingHappened() {
        assertThat(providerCalls).isSubsetOf("defaultCurrency");
        assertThat(interceptorCalls).hasValue(0);
        assertThat(events.events()).isEmpty();
        assertThat(backing.getBalance(alice).join().amount()).isEqualByComparingTo("100.00");
    }

    private Economy recording(MockEconomy target) {
        return (Economy) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{MultiCurrencyEconomy.class, TransactionalEconomy.class, BankingEconomy.class},
                (proxy, method, args) -> {
                    providerCalls.add(method.getName());
                    try {
                        return method.invoke(target, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}
