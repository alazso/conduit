package so.alaz.conduit.core.economy;

import org.bukkit.event.Event;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.Conduit;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.economy.TransactionalEconomy;
import so.alaz.conduit.api.event.EconomyTransactionInterceptor.InterceptContext;
import so.alaz.conduit.api.exception.ProviderNotFoundException;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.registry.ProviderRegistryImpl;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.core.support.RecordingNativeEconomy;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Covers keyed mutations and {@link TransactionalEconomy#findOperation} through
 * a handle.
 */
class IdempotencyDispatchTest {

    private static final BigDecimal TEN = new BigDecimal("10.00");
    private static final UUID ALICE = UUID.randomUUID();
    private static final UUID BOB = UUID.randomUUID();

    private final List<InterceptContext> contexts = new CopyOnWriteArrayList<>();

    private RecordingEventPublisher events;
    private InterceptorBus interceptors;
    private ProviderRegistryImpl registry;

    @BeforeEach
    void setUp() {
        events = new RecordingEventPublisher();
        interceptors = new InterceptorBus();
        interceptors.register(context -> {
            contexts.add(context);
            return true;
        }, TestPlugins.named("Recorder"), ServicePriority.Normal);
        registry = new ProviderRegistryImpl(events, interceptors);
        Conduit.init(registry);
    }

    @AfterEach
    void tearDown() {
        Conduit.shutdown();
    }

    @Test
    void findOperation_is_never_offered_to_interceptors() {
        TransactionalEconomy handle = (TransactionalEconomy) handleOver(funded());
        UUID operationId = UUID.randomUUID();
        EconomyResult committed = handle.transferIdempotent(ALICE, BOB, TEN, operationId).join();
        contexts.clear();
        List<Event> published = events.events();

        Optional<EconomyResult.Success> found = handle.findOperation(operationId).join();

        assertThat(found).hasValueSatisfying(success -> {
            assertThat(success.replayed()).isTrue();
            assertThat(success.operationId()).isEqualTo(operationId);
            assertThat(success.entries()).isEqualTo(((EconomyResult.Success) committed).entries());
        });
        assertThat(handle.findOperation(UUID.randomUUID()).join()).isEmpty();
        assertThat(contexts).isEmpty();
        assertThat(events.events()).isEqualTo(published);
    }

    @Test
    void findOperation_on_a_retired_handle_fails() {
        RecordingNativeEconomy provider = new RecordingNativeEconomy();
        TransactionalEconomy handle = (TransactionalEconomy) handleOver(provider);

        registry.unregister(provider);
        CompletableFuture<Optional<EconomyResult.Success>> lookup = handle.findOperation(UUID.randomUUID());

        assertThatThrownBy(lookup::join)
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(ProviderNotFoundException.class);
        assertThat(provider.lookups()).isEmpty();
    }

    private Economy handleOver(Economy provider) {
        registry.register(provider, TestPlugins.named("Provider"), ServicePriority.Normal);
        return registry.getProvider(Economy.class).orElseThrow();
    }

    private static MockEconomy funded() {
        return MockEconomy.builder()
                .withCurrency("coins", "$", 2)
                .withCurrency(RecordingNativeEconomy.GEMS)
                .withAccount(ALICE, new BigDecimal("100.00"))
                .withAccount(BOB, BigDecimal.ZERO)
                .build();
    }
}
