package so.alaz.conduit.core.economy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.economy.MutationRequest;
import so.alaz.conduit.api.event.EconomyTransactionEvent;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.core.support.RecordingNativeEconomy;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Exercises {@code DefaultTransactionBuilder} (obtained via
 * {@link Economy#transaction()}) through the dispatcher: the operation and every
 * refinement reach the provider as one request.
 */
class TransactionBuilderRoutingTest {

    private static final Currency GEMS = new SimpleCurrency("gems", "gem", "gems", "G", 0, false);

    private final UUID alice = UUID.randomUUID();
    private final UUID bob = UUID.randomUUID();

    private RecordingEventPublisher events;
    private Economy economy;
    private RecordingNativeEconomy recording;
    private Economy recorded;

    @BeforeEach
    void setUp() {
        MockEconomy backing = MockEconomy.builder()
                .withCurrency("coins", "$", 2)
                .withCurrency(GEMS)
                .withAccount(alice, new BigDecimal("100.00"))
                .withAccount(bob, new BigDecimal("0.00"))
                .build();
        events = new RecordingEventPublisher();
        economy = new EconomyDispatcher(backing, new InterceptorBus(), events);
        recording = new RecordingNativeEconomy();
        recorded = new EconomyDispatcher(recording, new InterceptorBus(), events);
    }

    @Test
    void builder_with_currency_reason_metadata_actor_and_key_reaches_the_provider_as_one_request() throws Exception {
        UUID actor = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        CallerToken caller = CallerToken.create(TestPlugins.named("Shop"), "Shop");
        Currency consumerGems = new SimpleCurrency("gems", "Gem", "Gems", "g", 0, false);

        EconomyResult result = CallerToken.callWith(caller, () -> recorded.transaction()
                .transfer(alice, bob, new BigDecimal("3"))
                .currency(consumerGems)
                .reason("sale")
                .metadata("shop", "north")
                .actor(actor)
                .idempotencyKey(operationId)
                .execute()).join();

        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        assertThat(recording.requests()).singleElement().satisfies(request -> {
            assertThat(request.kind()).isEqualTo(MutationRequest.Kind.TRANSFER);
            assertThat(request.account()).isEqualTo(alice);
            assertThat(request.counterparty()).isEqualTo(bob);
            assertThat(request.amount()).isEqualByComparingTo("3");
            assertThat(request.currency()).isSameAs(RecordingNativeEconomy.GEMS);
            assertThat(request.reason()).isEqualTo("sale");
            assertThat(request.metadata()).isEqualTo(Map.of("shop", "north"));
            assertThat(request.actor()).isEqualTo(actor);
            assertThat(request.operationId()).isEqualTo(operationId);
            assertThat(request.caller()).isSameAs(caller);
        });
    }

    @Test
    void builder_set_with_actor_reaches_the_provider() {
        UUID actor = UUID.randomUUID();

        recorded.transaction().set(alice, new BigDecimal("12.50")).actor(actor).execute().join();

        assertThat(recording.requests()).singleElement().satisfies(request -> {
            assertThat(request.kind()).isEqualTo(MutationRequest.Kind.SET);
            assertThat(request.account()).isEqualTo(alice);
            assertThat(request.amount()).isEqualByComparingTo("12.50");
            assertThat(request.actor()).isEqualTo(actor);
            assertThat(request.currency()).isSameAs(RecordingNativeEconomy.COINS);
        });
        assertThat(events.ofType(EconomyTransactionEvent.class)).singleElement()
                .satisfies(event -> assertThat(event.getTransaction().actor()).isEqualTo(actor));
    }

    @Test
    void metadata_is_carried_into_the_published_event() {
        EconomyResult result = economy.transaction()
                .deposit(alice, new BigDecimal("5.00"))
                .metadata("source", "quest")
                .execute()
                .join();

        EconomyTransactionEvent event = events.ofType(EconomyTransactionEvent.class).get(0);
        assertThat(event.getTransaction().metadata()).isEqualTo(Map.of("source", "quest"));
        assertThat(((EconomyResult.Success) result).transaction().metadata()).isEqualTo(Map.of("source", "quest"));
    }

    @Test
    void currency_reaches_the_provider_in_one_request() {
        economy.transaction()
                .deposit(alice, new BigDecimal("7"))
                .currency(GEMS)
                .execute()
                .join();
        recorded.transaction().deposit(alice, new BigDecimal("7")).currency(GEMS).execute().join();

        assertThat(((EconomyDispatcher) economy).getBalance(alice, GEMS).join().amount()).isEqualByComparingTo("7");
        assertThat(recording.requests()).singleElement().satisfies(request -> {
            assertThat(request.kind()).isEqualTo(MutationRequest.Kind.DEPOSIT);
            assertThat(request.currency()).isSameAs(RecordingNativeEconomy.GEMS);
            assertThat(request.operationId()).isNull();
        });
    }

    @Test
    void idempotencyKey_reaches_the_provider_in_one_request() {
        UUID op = UUID.randomUUID();
        economy.transaction().deposit(alice, new BigDecimal("10.00")).idempotencyKey(op).execute().join();
        EconomyResult replay = economy.transaction().deposit(alice, new BigDecimal("10.00")).idempotencyKey(op).execute().join();
        recorded.transaction().deposit(alice, new BigDecimal("10.00")).idempotencyKey(op).execute().join();

        assertThat(economy.getBalance(alice).join().amount()).isEqualByComparingTo("110.00");
        assertThat(replay).isInstanceOfSatisfying(EconomyResult.Success.class,
                success -> assertThat(success.replayed()).isTrue());
        assertThat(recording.requests()).singleElement().satisfies(request -> {
            assertThat(request.operationId()).isEqualTo(op);
            assertThat(request.currency()).isSameAs(RecordingNativeEconomy.COINS);
        });
    }

    @Test
    void combining_currency_and_idempotencyKey_reaches_the_provider_as_one_request() {
        UUID op = UUID.randomUUID();

        EconomyResult result = economy.transaction()
                .deposit(alice, new BigDecimal("1"))
                .currency(GEMS)
                .idempotencyKey(op)
                .execute()
                .join();
        recorded.transaction().deposit(alice, new BigDecimal("1")).currency(GEMS).idempotencyKey(op).execute().join();

        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        assertThat(((EconomyDispatcher) economy).getBalance(alice, GEMS).join().amount()).isEqualByComparingTo("1");
        assertThat(recording.requests()).singleElement().satisfies(request -> {
            assertThat(request.currency()).isSameAs(RecordingNativeEconomy.GEMS);
            assertThat(request.operationId()).isEqualTo(op);
        });
    }

    @Test
    void execute_without_an_operation_fails_fast() {
        assertThatThrownBy(() -> economy.transaction().execute())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void null_amount_throws_IAE_at_execute_as_on_a_legacy_route() {
        assertThatThrownBy(() -> recorded.transaction().deposit(alice, null).execute())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> recorded.transaction().set(alice, null).execute())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> recorded.transaction().transfer(alice, bob, null).execute())
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(recording.requests()).isEmpty();
    }

    @Test
    void transfer_through_builder_succeeds() {
        EconomyResult result = economy.transaction()
                .transfer(alice, bob, new BigDecimal("20.00"))
                .reason("gift")
                .execute()
                .join();
        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        assertThat(economy.getBalance(bob).join().amount()).isEqualByComparingTo("20.00");
    }
}
