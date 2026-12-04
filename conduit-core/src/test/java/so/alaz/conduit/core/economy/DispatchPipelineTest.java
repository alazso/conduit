package so.alaz.conduit.core.economy;

import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import so.alaz.conduit.api.Conduit;
import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.economy.MultiCurrencyEconomy;
import so.alaz.conduit.api.economy.MutationRequest;
import so.alaz.conduit.api.economy.TransactionContext;
import so.alaz.conduit.api.economy.TransactionalEconomy;
import so.alaz.conduit.api.event.EconomyTransactionEvent;
import so.alaz.conduit.api.event.EconomyTransactionInterceptor.InterceptContext;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.SimpleCurrency;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.registry.ProviderRegistryImpl;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.core.support.RecordingNativeEconomy;
import so.alaz.conduit.core.support.ScriptedEconomy;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Covers the single dispatch pipeline that every money mutation route passes.
 */
class DispatchPipelineTest {

    private static final BigDecimal TEN = new BigDecimal("10.00");
    private static final UUID ALICE = UUID.randomUUID();
    private static final UUID BOB = UUID.randomUUID();
    private static final Currency RUBIES = new SimpleCurrency("rubies", "ruby", "rubies", "R", 2, false);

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

    /**
     * A named way of submitting one mutation through a handle.
     *
     * @param name the route name
     * @param call the submission
     */
    record Route(String name, Function<Economy, CompletableFuture<EconomyResult>> call) {
        @Override
        public String toString() {
            return name;
        }
    }

    static Stream<Route> depositRoutes() {
        return Stream.of(
                new Route("plain", economy -> economy.deposit(ALICE, TEN)),
                new Route("reason", economy -> economy.deposit(ALICE, TEN, "route")),
                new Route("currency", economy -> ((MultiCurrencyEconomy) economy).deposit(ALICE, TEN, economy.defaultCurrency())),
                new Route("static facade", economy -> Conduit.deposit(ALICE, TEN, "route")),
                new Route("keyed", economy -> ((TransactionalEconomy) economy).depositIdempotent(ALICE, TEN, UUID.randomUUID())),
                new Route("builder", economy -> economy.transaction().deposit(ALICE, TEN).reason("route").execute()),
                new Route("direct execute", economy -> economy.execute(request(MutationRequest.Kind.DEPOSIT, null, economy))));
    }

    static Stream<Route> transferRoutes() {
        return Stream.of(
                new Route("plain", economy -> economy.transfer(ALICE, BOB, TEN)),
                new Route("reason", economy -> economy.transfer(ALICE, BOB, TEN, "route")),
                new Route("currency", economy -> ((MultiCurrencyEconomy) economy).transfer(ALICE, BOB, TEN, economy.defaultCurrency())),
                new Route("static facade", economy -> Conduit.transfer(ALICE, BOB, TEN, "route")),
                new Route("keyed", economy -> ((TransactionalEconomy) economy).transferIdempotent(ALICE, BOB, TEN, UUID.randomUUID())),
                new Route("builder", economy -> economy.transaction().transfer(ALICE, BOB, TEN).reason("route").execute()),
                new Route("direct execute", economy -> economy.execute(request(MutationRequest.Kind.TRANSFER, BOB, economy))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("depositRoutes")
    void every_route_runs_the_same_interceptors_and_events(Route route) {
        Economy handle = handleOver(funded());

        EconomyResult result = route.call().apply(handle).join();

        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        assertThat(contexts).singleElement().satisfies(context -> {
            assertThat(context.type()).isEqualTo(TransactionType.DEPOSIT);
            assertThat(context.target()).isEqualTo(ALICE);
            assertThat(context.amount()).isEqualByComparingTo(TEN);
            assertThat(context.currency().id()).isEqualTo("coins");
            assertThat(context.request()).isNotNull();
            assertThat(context.request().kind()).isEqualTo(MutationRequest.Kind.DEPOSIT);
            assertThat(context.request().account()).isEqualTo(ALICE);
        });
        assertThat(events.ofType(EconomyTransactionEvent.class)).singleElement().satisfies(event -> {
            assertThat(event.getTransaction().type()).isEqualTo(TransactionType.DEPOSIT);
            assertThat(event.getTransaction().target()).isEqualTo(ALICE);
            assertThat(event.getTransaction().amount()).isEqualByComparingTo(TEN);
        });
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("transferRoutes")
    void both_transfer_legs_intercepted_on_every_route(Route route) {
        Economy handle = handleOver(funded());

        EconomyResult result = route.call().apply(handle).join();

        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        assertThat(contexts).extracting(InterceptContext::type)
                .containsExactly(TransactionType.TRANSFER_OUT, TransactionType.TRANSFER_IN);
        assertThat(contexts).extracting(InterceptContext::target).containsExactly(ALICE, BOB);
        assertThat(contexts.get(0).request()).isNotNull().isSameAs(contexts.get(1).request());
        assertThat(contexts.get(0).request().counterparty()).isEqualTo(BOB);
        assertThat(events.ofType(EconomyTransactionEvent.class)).extracting(event -> event.getTransaction().type())
                .containsExactly(TransactionType.TRANSFER_OUT, TransactionType.TRANSFER_IN);
    }

    @Test
    void keyed_transfer_runs_the_recipient_leg_interceptor() {
        MockEconomy backing = funded();
        TransactionalEconomy handle = (TransactionalEconomy) handleOver(backing);
        interceptors.register(context -> !(context.type() == TransactionType.TRANSFER_IN && BOB.equals(context.target())),
                TestPlugins.named("Frozen"), ServicePriority.Low);

        EconomyResult plain = handle.transfer(ALICE, BOB, TEN).join();
        EconomyResult keyed = handle.transferIdempotent(ALICE, BOB, TEN, UUID.randomUUID()).join();

        assertThat(List.of(plain, keyed)).allSatisfy(result -> assertThat(result)
                .isInstanceOfSatisfying(EconomyResult.Rejected.class,
                        rejected -> assertThat(rejected.code()).isEqualTo(EconomyResult.Rejected.INTERCEPTOR_VETO)));
        assertThat(backing.getBalance(ALICE).join().amount()).isEqualByComparingTo("100.00");
        assertThat(backing.getBalance(BOB).join().amount()).isEqualByComparingTo("0");
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @Test
    void keyed_request_to_non_transactional_provider_answers_Unsupported_without_calling_it() {
        ScriptedEconomy provider = new ScriptedEconomy();
        Economy handle = handleOver(provider);

        EconomyResult result = handle.execute(new MutationRequest(MutationRequest.Kind.DEPOSIT, ALICE, null, TEN,
                handle.defaultCurrency(), UUID.randomUUID(), null, null, Map.of(), CallerToken.ANONYMOUS)).join();

        assertThat(handle).isNotInstanceOf(TransactionalEconomy.class);
        assertThat(result).isEqualTo(new EconomyResult.Unsupported("idempotency"));
        assertThat(provider.calls()).isEmpty();
        assertThat(contexts).isEmpty();
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @Test
    void replay_publishes_no_event() {
        MockEconomy backing = funded();
        TransactionalEconomy handle = (TransactionalEconomy) handleOver(backing);
        UUID operationId = UUID.randomUUID();

        EconomyResult first = handle.transferIdempotent(ALICE, BOB, TEN, operationId).join();
        EconomyResult replay = handle.transferIdempotent(ALICE, BOB, TEN, operationId).join();

        assertThat(first).isInstanceOfSatisfying(EconomyResult.Success.class,
                success -> assertThat(success.replayed()).isFalse());
        assertThat(replay).isInstanceOfSatisfying(EconomyResult.Success.class, success -> {
            assertThat(success.replayed()).isTrue();
            assertThat(success.entries()).isEqualTo(((EconomyResult.Success) first).entries());
        });
        assertThat(events.ofType(EconomyTransactionEvent.class)).hasSize(2)
                .allSatisfy(event -> assertThat(event.getOperationId()).isEqualTo(operationId));
        assertThat(backing.getBalance(ALICE).join().amount()).isEqualByComparingTo("90.00");
    }

    static Stream<Arguments> checkPairs() {
        Consumer<EconomyResult> retired = result -> assertThat(result).isInstanceOfSatisfying(EconomyResult.Rejected.class,
                rejected -> assertThat(rejected.code()).isEqualTo(EconomyResult.Rejected.PROVIDER_RETIRED));
        Consumer<EconomyResult> idempotency = result -> assertThat(result)
                .isEqualTo(new EconomyResult.Unsupported("idempotency"));
        Consumer<EconomyResult> currency = result -> assertThat(result)
                .isEqualTo(new EconomyResult.Unsupported("currency"));
        BigDecimal overScale = new BigDecimal("1.001");
        Currency known = ScriptedEconomy.COINS;
        return Stream.of(
                Arguments.of("retired with a key on a non-transactional provider", true, true, known, TEN, retired),
                Arguments.of("retired with an unknown currency", true, false, RUBIES, TEN, retired),
                Arguments.of("retired with an over-scale amount", true, false, known, overScale, retired),
                Arguments.of("key on a non-transactional provider with an unknown currency", false, true, RUBIES, TEN,
                        idempotency),
                Arguments.of("key on a non-transactional provider with an over-scale amount", false, true, known,
                        overScale, idempotency),
                Arguments.of("unknown currency with an over-scale amount", false, false, RUBIES, overScale, currency));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("checkPairs")
    void synchronous_checks_apply_in_listed_order(String name, boolean retire, boolean keyed, Currency currency,
                                                  BigDecimal amount, Consumer<EconomyResult> expected) {

        ScriptedEconomy provider = new ScriptedEconomy();
        EconomyDispatcher dispatcher = new EconomyDispatcher(provider, interceptors, events);
        if (retire) {
            dispatcher.retire();
        }

        EconomyResult result = dispatcher.execute(new MutationRequest(MutationRequest.Kind.DEPOSIT, ALICE, null, amount,
                currency, keyed ? UUID.randomUUID() : null, null, null, Map.of(), CallerToken.ANONYMOUS)).join();

        expected.accept(result);
        assertThat(provider.calls()).isEmpty();
        assertThat(contexts).isEmpty();
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @Test
    void over_scale_amount_on_a_live_handle_throws_at_step_five() {
        EconomyDispatcher dispatcher = new EconomyDispatcher(new ScriptedEconomy(), interceptors, events);

        assertThatThrownBy(() -> dispatcher.execute(new MutationRequest(MutationRequest.Kind.DEPOSIT, ALICE, null,
                new BigDecimal("1.001"), ScriptedEconomy.COINS, null, null, null, Map.of(), CallerToken.ANONYMOUS)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("scale");
        assertThat(contexts).isEmpty();
    }

    @Test
    void scale_validated_against_the_provider_currency_not_the_consumer_object() {
        RecordingNativeEconomy provider = new RecordingNativeEconomy();
        EconomyDispatcher dispatcher = new EconomyDispatcher(provider, interceptors, events);
        Currency wideGems = new SimpleCurrency("gems", "gem", "gems", "G", 2, false);
        Currency narrowCoins = new SimpleCurrency("coins", "coin", "coins", "$", 0, true);

        assertThatThrownBy(() -> dispatcher.execute(new MutationRequest(MutationRequest.Kind.DEPOSIT, ALICE, null,
                new BigDecimal("1.50"), wideGems, null, null, null, Map.of(), CallerToken.ANONYMOUS)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("scale");
        EconomyResult accepted = dispatcher.execute(new MutationRequest(MutationRequest.Kind.DEPOSIT, ALICE, null,
                new BigDecimal("1.50"), narrowCoins, null, null, null, Map.of(), CallerToken.ANONYMOUS)).join();

        assertThat(accepted).isInstanceOf(EconomyResult.Success.class);
        assertThat(provider.requests()).singleElement().satisfies(received -> {
            assertThat(received.currency()).isSameAs(RecordingNativeEconomy.COINS);
            assertThat(received.amount()).isEqualByComparingTo("1.50");
        });
    }

    @Test
    void provider_receives_its_own_Currency_instance() {
        RecordingNativeEconomy provider = new RecordingNativeEconomy();
        Economy handle = handleOver(provider);
        Currency consumerCopy = new SimpleCurrency("gems", "Gem", "Gems", "g", 0, false);

        EconomyResult result = handle.execute(new MutationRequest(MutationRequest.Kind.TRANSFER, ALICE, BOB,
                new BigDecimal("3"), consumerCopy, null, null, null, Map.of(), CallerToken.ANONYMOUS)).join();

        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        assertThat(provider.requests()).singleElement()
                .satisfies(received -> assertThat(received.currency()).isSameAs(RecordingNativeEconomy.GEMS));
        assertThat(contexts).hasSize(2)
                .allSatisfy(context -> assertThat(context.currency()).isSameAs(RecordingNativeEconomy.GEMS));
        assertThat(events.ofType(EconomyTransactionEvent.class)).hasSize(2)
                .allSatisfy(event -> assertThat(event.getTransaction().currency()).isSameAs(RecordingNativeEconomy.GEMS));
    }

    @Test
    void unknown_currency_id_is_CurrencyNotSupported_or_Unsupported_currency() {
        RecordingNativeEconomy multi = new RecordingNativeEconomy();
        ScriptedEconomy single = new ScriptedEconomy();
        EconomyDispatcher multiDispatcher = new EconomyDispatcher(multi, interceptors, events);
        EconomyDispatcher singleDispatcher = new EconomyDispatcher(single, interceptors, events);

        EconomyResult onMulti = multiDispatcher.execute(new MutationRequest(MutationRequest.Kind.DEPOSIT, ALICE, null,
                TEN, RUBIES, null, null, null, Map.of(), CallerToken.ANONYMOUS)).join();
        EconomyResult onSingle = singleDispatcher.execute(new MutationRequest(MutationRequest.Kind.DEPOSIT, ALICE, null,
                TEN, RecordingNativeEconomy.GEMS, null, null, null, Map.of(), CallerToken.ANONYMOUS)).join();

        assertThat(onMulti).isEqualTo(new EconomyResult.CurrencyNotSupported(RUBIES));
        assertThat(onSingle).isEqualTo(new EconomyResult.Unsupported("currency"));
        assertThat(multi.requests()).isEmpty();
        assertThat(single.calls()).isEmpty();
        assertThat(contexts).isEmpty();
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @Test
    void null_amount_on_a_legacy_route_throws_IAE() {
        ScriptedEconomy provider = new ScriptedEconomy();
        EconomyDispatcher dispatcher = new EconomyDispatcher(provider, interceptors, events);

        assertThatThrownBy(() -> dispatcher.deposit(ALICE, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dispatcher.withdraw(ALICE, null, "reason")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dispatcher.set(ALICE, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dispatcher.transfer(ALICE, BOB, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dispatcher.deposit(ALICE, null, ScriptedEconomy.COINS)).isInstanceOf(IllegalArgumentException.class);
        assertThat(provider.calls()).isEmpty();
        assertThat(contexts).isEmpty();
    }

    @Test
    void provider_execute_runs_on_the_submitting_thread_before_the_call_returns() {
        RecordingNativeEconomy provider = new RecordingNativeEconomy().answering(request -> new CompletableFuture<>());
        EconomyDispatcher dispatcher = new EconomyDispatcher(provider, interceptors, events);

        CompletableFuture<EconomyResult> pending = dispatcher.deposit(ALICE, TEN);

        assertThat(pending).isNotDone();
        assertThat(provider.requests()).hasSize(1);
        assertThat(provider.threads()).containsExactly(Thread.currentThread());
    }

    @Test
    void provider_receives_all_ten_components() {
        RecordingNativeEconomy provider = new RecordingNativeEconomy();
        Economy handle = handleOver(provider);
        CallerToken caller = CallerToken.create(TestPlugins.named("Shop"), "Shop");
        UUID operationId = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        MutationRequest request = new MutationRequest(MutationRequest.Kind.TRANSFER, ALICE, BOB, TEN,
                RecordingNativeEconomy.COINS, operationId, actor, "sale", Map.of("shop", "north"), caller);

        handle.execute(request).join();

        assertThat(provider.requests()).singleElement().satisfies(received -> {
            assertThat(received.kind()).isEqualTo(MutationRequest.Kind.TRANSFER);
            assertThat(received.account()).isEqualTo(ALICE);
            assertThat(received.counterparty()).isEqualTo(BOB);
            assertThat(received.amount()).isEqualTo(TEN);
            assertThat(received.currency()).isSameAs(RecordingNativeEconomy.COINS);
            assertThat(received.operationId()).isEqualTo(operationId);
            assertThat(received.actor()).isEqualTo(actor);
            assertThat(received.reason()).isEqualTo("sale");
            assertThat(received.metadata()).isEqualTo(Map.of("shop", "north"));
            assertThat(received.caller()).isSameAs(caller);
        });
    }

    @Test
    void context_carries_the_request() {
        RecordingNativeEconomy provider = new RecordingNativeEconomy();
        Economy handle = handleOver(provider);

        handle.deposit(ALICE, TEN, "reward").join();

        MutationRequest received = provider.requests().get(0);
        assertThat(contexts).singleElement().satisfies(context -> {
            assertThat(context.request()).isSameAs(received);
            assertThat(context.caller()).isSameAs(received.caller());
        });
    }

    @Test
    void set_context_type_is_ADMIN_SET() {
        Economy handle = handleOver(funded());

        handle.set(ALICE, new BigDecimal("5.00")).join();

        assertThat(contexts).singleElement().satisfies(context -> {
            assertThat(context.type()).isEqualTo(TransactionType.ADMIN_SET);
            assertThat(context.request().kind()).isEqualTo(MutationRequest.Kind.SET);
            assertThat(context.amount()).isEqualByComparingTo("5.00");
        });
    }

    @Test
    @SuppressWarnings("deprecation")
    void convenience_call_takes_caller_from_CallerToken_current_and_metadata_from_TransactionContext() {
        RecordingNativeEconomy provider = new RecordingNativeEconomy();
        Economy handle = handleOver(provider);
        CallerToken caller = CallerToken.create(TestPlugins.named("Quests"), "Quests");

        CallerToken.runWith(caller, () -> TransactionContext.supplyWith(Map.of("source", "quest"),
                () -> handle.deposit(ALICE, TEN)).join());

        assertThat(provider.requests()).singleElement().satisfies(received -> {
            assertThat(received.caller()).isSameAs(caller);
            assertThat(received.metadata()).isEqualTo(Map.of("source", "quest"));
            assertThat(received.actor()).isNull();
            assertThat(received.operationId()).isNull();
            assertThat(received.reason()).isNull();
        });
    }

    @Test
    void request_with_actor_is_served_on_a_legacy_route_and_stamped_on_every_entry() {
        Transaction out = legacyEntry(TransactionType.TRANSFER_OUT, ALICE, "100.00", "90.00");
        Transaction in = legacyEntry(TransactionType.TRANSFER_IN, BOB, "0.00", "10.00");
        ScriptedEconomy provider = new ScriptedEconomy().answering(new EconomyResult.Success(ALICE,
                ScriptedEconomy.COINS, new BigDecimal("90.00"), out, List.of(out, in), null, false));
        Economy handle = handleOver(provider);
        UUID actor = UUID.randomUUID();

        EconomyResult result = handle.execute(new MutationRequest(MutationRequest.Kind.TRANSFER, ALICE, BOB, TEN,
                handle.defaultCurrency(), null, actor, null, Map.of(), CallerToken.ANONYMOUS)).join();

        assertThat(provider.calls()).containsExactly(new ScriptedEconomy.Call("transfer", ALICE, BOB, TEN, null));
        assertThat(result).isInstanceOfSatisfying(EconomyResult.Success.class, success -> {
            assertThat(success.entries()).hasSize(2).allSatisfy(entry -> assertThat(entry.actor()).isEqualTo(actor));
            assertThat(success.transaction()).isEqualTo(success.entries().get(0));
        });
        assertThat(events.ofType(EconomyTransactionEvent.class)).hasSize(2)
                .allSatisfy(event -> assertThat(event.getTransaction().actor()).isEqualTo(actor));
    }

    @Test
    @SuppressWarnings("deprecation")
    void request_metadata_with_conduit_native_type_is_refused() {
        RecordingNativeEconomy provider = new RecordingNativeEconomy();
        Economy handle = handleOver(provider);

        assertThatThrownBy(() -> TransactionContext.supplyWith(Map.of(Transaction.NATIVE_TYPE_KEY, "EXCHANGE_OUT"),
                () -> handle.deposit(ALICE, TEN)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(Transaction.NATIVE_TYPE_KEY);
        assertThat(provider.requests()).isEmpty();
        assertThat(contexts).isEmpty();
    }

    @Test
    void admin_set_with_actor_is_vetoable_by_an_interceptor() {
        MockEconomy backing = funded();
        Economy handle = handleOver(backing);
        interceptors.register(context -> context.type() != TransactionType.ADMIN_SET,
                TestPlugins.named("Freeze"), ServicePriority.Low);

        EconomyResult result = handle.execute(new MutationRequest(MutationRequest.Kind.SET, ALICE, null, TEN,
                handle.defaultCurrency(), null, UUID.randomUUID(), "admin", Map.of(), CallerToken.ANONYMOUS)).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Rejected.class,
                rejected -> assertThat(rejected.code()).isEqualTo(EconomyResult.Rejected.INTERCEPTOR_VETO));
        assertThat(backing.getBalance(ALICE).join().amount()).isEqualByComparingTo("100.00");
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @Test
    void dispatch_layer_codes_are_the_Rejected_constants() {
        ScriptedEconomy provider = new ScriptedEconomy();
        EconomyDispatcher dispatcher = new EconomyDispatcher(provider, interceptors, events);
        interceptors.register(context -> false, TestPlugins.named("Guard"), ServicePriority.Low);

        EconomyResult vetoed = dispatcher.deposit(ALICE, TEN).join();
        dispatcher.retire();
        EconomyResult retired = dispatcher.deposit(ALICE, TEN).join();

        assertThat(vetoed).isInstanceOfSatisfying(EconomyResult.Rejected.class,
                rejected -> assertThat(rejected.code()).isEqualTo("interceptor_veto"));
        assertThat(retired).isInstanceOfSatisfying(EconomyResult.Rejected.class,
                rejected -> assertThat(rejected.code()).isEqualTo("provider_retired"));
        assertThat(provider.calls()).isEmpty();
    }

    @Test
    void dispatch_layer_never_retries_Indeterminate() {
        RecordingNativeEconomy provider = new RecordingNativeEconomy()
                .answering(request -> CompletableFuture.failedFuture(new IllegalStateException("timeout")));
        EconomyDispatcher dispatcher = new EconomyDispatcher(provider, interceptors, events);

        EconomyResult result = dispatcher.transfer(ALICE, BOB, TEN).join();

        assertThat(result).isInstanceOf(EconomyResult.Indeterminate.class);
        assertThat(provider.requests()).hasSize(1);
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @Test
    void indeterminate_from_the_dispatch_layer_carries_the_request_operation_id() {
        RecordingNativeEconomy provider = new RecordingNativeEconomy()
                .answering(request -> { throw new IllegalStateException("connection reset"); });
        EconomyDispatcher dispatcher = new EconomyDispatcher(provider, interceptors, events);
        UUID operationId = UUID.randomUUID();

        EconomyResult keyed = dispatcher.execute(new MutationRequest(MutationRequest.Kind.DEPOSIT, ALICE, null, TEN,
                RecordingNativeEconomy.COINS, operationId, null, null, Map.of(), CallerToken.ANONYMOUS)).join();
        EconomyResult unkeyed = dispatcher.deposit(ALICE, TEN).join();

        assertThat(keyed).isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                unknown -> assertThat(unknown.operationId()).isEqualTo(operationId));
        assertThat(unkeyed).isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                unknown -> assertThat(unknown.operationId()).isNull());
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

    // An entry as a provider of the legacy methods returns it: no actor.
    private static Transaction legacyEntry(TransactionType type, UUID target, String before, String after) {
        return new Transaction(UUID.randomUUID(), type, null, target, ScriptedEconomy.COINS, TEN,
                new BigDecimal(before), new BigDecimal(after), null, Map.of(), Instant.now());
    }

    private static MutationRequest request(MutationRequest.Kind kind, UUID counterparty, Economy economy) {
        return new MutationRequest(kind, ALICE, counterparty, TEN, economy.defaultCurrency(), null, null, null,
                Map.of(), CallerToken.current());
    }
}
