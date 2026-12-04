package so.alaz.conduit.core.economy;

import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.BankingEconomy;
import so.alaz.conduit.api.economy.TransactionContext;
import so.alaz.conduit.api.event.EconomyTransactionEvent;
import so.alaz.conduit.api.event.EconomyTransactionInterceptor.InterceptContext;
import so.alaz.conduit.api.model.AccountPermission;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.support.LogCapture;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Covers bank mutations, which run through the interceptor bus without a
 * request.
 */
class BankMutationTest {

    private static final UUID ALICE = UUID.randomUUID();
    private static final BigDecimal FIFTY = new BigDecimal("50.00");

    private final List<InterceptContext> contexts = new CopyOnWriteArrayList<>();
    private final LogCapture log = new LogCapture();

    private RecordingEventPublisher events;
    private InterceptorBus interceptors;
    private MockEconomy backing;
    private EconomyDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        events = new RecordingEventPublisher();
        interceptors = new InterceptorBus(log.logger());
        interceptors.register(context -> {
            contexts.add(context);
            return true;
        }, TestPlugins.named("Recorder"), ServicePriority.Normal);
        backing = MockEconomy.builder()
                .withCurrency("coins", "$", 2)
                .withAccount(ALICE, new BigDecimal("100.00"))
                .build();
        backing.createBank("vault", ALICE).join();
        dispatcher = new EconomyDispatcher(backing, interceptors, events);
    }

    @Test
    void bank_mutation_runs_the_bus_with_one_context_and_null_request() throws Exception {
        CallerToken caller = CallerToken.create(TestPlugins.named("Banks"), "Banks");

        EconomyResult deposited = CallerToken.callWith(caller, () -> dispatcher.bankDeposit("vault", ALICE, FIFTY)).join();
        EconomyResult withdrawn = CallerToken.callWith(caller,
                () -> dispatcher.bankWithdraw("vault", ALICE, new BigDecimal("20.00"))).join();

        assertThat(deposited).isInstanceOf(EconomyResult.Success.class);
        assertThat(withdrawn).isInstanceOf(EconomyResult.Success.class);
        assertThat(contexts).hasSize(2).allSatisfy(context -> {
            assertThat(context.request()).isNull();
            assertThat(context.target()).isEqualTo(ALICE);
            assertThat(context.currency()).isSameAs(backing.defaultCurrency());
            assertThat(context.caller()).isSameAs(caller);
        });
        assertThat(contexts).extracting(InterceptContext::type)
                .containsExactly(TransactionType.BANK_DEPOSIT, TransactionType.BANK_WITHDRAWAL);
        assertThat(contexts).extracting(InterceptContext::amount)
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(FIFTY, new BigDecimal("20.00"));
        assertThat(events.ofType(EconomyTransactionEvent.class)).extracting(event -> event.getTransaction().type())
                .containsExactly(TransactionType.BANK_DEPOSIT, TransactionType.BANK_WITHDRAWAL);
        assertThat(events.ofType(EconomyTransactionEvent.class))
                .allSatisfy(event -> {
                    assertThat(event.getCaller()).isSameAs(caller);
                    assertThat(event.getOperationId()).isNull();
                });
    }

    @Test
    void bank_veto_by_false_answers_interceptor_veto() {
        interceptors.register(context -> false, TestPlugins.named("Guard"), ServicePriority.Low);

        EconomyResult result = dispatcher.bankDeposit("vault", ALICE, FIFTY).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Rejected.class,
                rejected -> assertThat(rejected.code()).isEqualTo(EconomyResult.Rejected.INTERCEPTOR_VETO));
        assertThat(backing.getBankBalance("vault").join().amount()).isEqualByComparingTo("0");
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @Test
    void bank_interceptor_throw_is_a_veto_and_nothing_escapes() {
        interceptors.register(context -> {
            throw new IllegalStateException("policy store offline");
        }, TestPlugins.named("Policy"), ServicePriority.Low);

        AtomicReference<CompletableFuture<EconomyResult>> pending = new AtomicReference<>();
        assertThatCode(() -> pending.set(dispatcher.bankWithdraw("vault", ALICE, FIFTY))).doesNotThrowAnyException();

        assertThat(pending.get().join()).isInstanceOfSatisfying(EconomyResult.Rejected.class,
                rejected -> assertThat(rejected.code()).isEqualTo(EconomyResult.Rejected.INTERCEPTOR_VETO));
        assertThat(log.records()).singleElement().satisfies(record -> {
            assertThat(record.getLevel()).isEqualTo(Level.WARNING);
            assertThat(record.getMessage()).contains("Policy").contains("BANK_WITHDRAWAL");
            assertThat(record.getThrown()).hasMessage("policy store offline");
        });
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @Test
    void bank_mutation_on_retired_handle_answers_provider_retired() {
        dispatcher.retire();

        EconomyResult deposit = dispatcher.bankDeposit("vault", ALICE, FIFTY).join();
        EconomyResult overScale = dispatcher.bankWithdraw("vault", ALICE, new BigDecimal("1.001")).join();

        assertThat(List.of(deposit, overScale)).allSatisfy(result -> assertThat(result)
                .isInstanceOfSatisfying(EconomyResult.Rejected.class,
                        rejected -> assertThat(rejected.code()).isEqualTo(EconomyResult.Rejected.PROVIDER_RETIRED)));
        assertThat(contexts).isEmpty();
        assertThat(backing.getBankBalance("vault").join().amount()).isEqualByComparingTo("0");
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    static Stream<Arguments> failingProviders() {
        return Stream.of(
                Arguments.of("throw", (Supplier<CompletableFuture<EconomyResult>>) () -> {
                    throw new IllegalStateException("connection reset");
                }),
                Arguments.of("exceptional completion", (Supplier<CompletableFuture<EconomyResult>>)
                        () -> CompletableFuture.failedFuture(new IllegalStateException("timeout"))),
                Arguments.of("null future", (Supplier<CompletableFuture<EconomyResult>>) () -> null),
                Arguments.of("null result", (Supplier<CompletableFuture<EconomyResult>>)
                        () -> CompletableFuture.completedFuture(null)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("failingProviders")
    void banking_provider_throw_exceptional_null_future_null_result_answer_Indeterminate(
            String name, Supplier<CompletableFuture<EconomyResult>> answer) {

        AtomicInteger calls = new AtomicInteger();
        EconomyDispatcher failing = new EconomyDispatcher(scripted(() -> {
            calls.incrementAndGet();
            return answer.get();
        }), interceptors, events);

        EconomyResult deposit = failing.bankDeposit("vault", ALICE, FIFTY).join();
        EconomyResult withdraw = failing.bankWithdraw("vault", ALICE, FIFTY).join();

        assertThat(List.of(deposit, withdraw)).allSatisfy(result -> assertThat(result)
                .isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                        unknown -> assertThat(unknown.operationId()).isNull()));
        assertThat(calls).hasValue(2);
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @Test
    void cancelled_bank_future_does_not_suppress_the_event_of_a_later_Success() {
        CompletableFuture<EconomyResult> answer = new CompletableFuture<>();
        EconomyDispatcher pending = new EconomyDispatcher(scripted(() -> answer), interceptors, events);
        Transaction deposited = new Transaction(UUID.randomUUID(), TransactionType.BANK_DEPOSIT, null, ALICE,
                backing.defaultCurrency(), FIFTY, BigDecimal.ZERO, FIFTY, null, Map.of(), Instant.now());

        CompletableFuture<EconomyResult> returned = pending.bankDeposit("vault", ALICE, FIFTY);
        returned.cancel(false);
        answer.complete(new EconomyResult.Success(ALICE, backing.defaultCurrency(), FIFTY, deposited));

        assertThat(returned).isCancelled();
        assertThat(events.ofType(EconomyTransactionEvent.class)).singleElement()
                .satisfies(event -> assertThat(event.getTransaction().id()).isEqualTo(deposited.id()));
    }

    @Test
    void banking_provider_without_transaction_publishes_no_event() {
        EconomyResult.Success bare = new EconomyResult.Success(ALICE, backing.defaultCurrency(), FIFTY, null);
        EconomyDispatcher quiet = new EconomyDispatcher(
                scripted(() -> CompletableFuture.completedFuture(bare)), interceptors, events);

        EconomyResult result = quiet.bankDeposit("vault", ALICE, FIFTY).join();

        assertThat(result).isSameAs(bare);
        assertThat(contexts).hasSize(1);
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @Test
    @SuppressWarnings("deprecation")
    void bank_event_copy_takes_TransactionContext_metadata_and_no_reason() {
        EconomyResult result = TransactionContext.supplyWith(Map.of("source", "vault-ui"),
                () -> dispatcher.bankDeposit("vault", ALICE, FIFTY)).join();

        assertThat(events.ofType(EconomyTransactionEvent.class)).singleElement().satisfies(event -> {
            assertThat(event.getTransaction().metadata()).isEqualTo(Map.of("source", "vault-ui"));
            assertThat(event.getTransaction().reason()).isNull();
            assertThat(event.getTransaction().id()).isEqualTo(((EconomyResult.Success) result).transaction().id());
        });
        assertThat(((EconomyResult.Success) result).transaction().metadata()).isEmpty();
    }

    @Test
    @SuppressWarnings("deprecation")
    void bank_metadata_with_the_reserved_native_type_key_throws_before_any_interceptor() {
        Map<String, String> labelled = Map.of(Transaction.NATIVE_TYPE_KEY, "EXCHANGE_OUT");

        assertThatThrownBy(() -> TransactionContext.supplyWith(labelled,
                () -> dispatcher.bankDeposit("vault", ALICE, FIFTY)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(Transaction.NATIVE_TYPE_KEY);
        assertThatThrownBy(() -> TransactionContext.supplyWith(labelled,
                () -> dispatcher.bankWithdraw("vault", ALICE, FIFTY)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(contexts).isEmpty();
        assertThat(backing.getBankBalance("vault").join().amount()).isEqualByComparingTo("0");
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @Test
    void bank_amount_over_scale_throws() {
        assertThatThrownBy(() -> dispatcher.bankDeposit("vault", ALICE, new BigDecimal("1.001")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("scale");
        assertThatThrownBy(() -> dispatcher.bankWithdraw("vault", ALICE, new BigDecimal("-1")))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(contexts).isEmpty();
        assertThat(backing.getBankBalance("vault").join().amount()).isEqualByComparingTo("0");
    }

    @Test
    void bank_lifecycle_call_whose_provider_throws_fails_the_returned_future() {
        IllegalStateException closed = new IllegalStateException("storage closed");
        EconomyDispatcher throwing = new EconomyDispatcher(lifecycle(() -> {
            throw closed;
        }), interceptors, events);

        assertThat(bankLifecycleCalls(throwing)).allSatisfy(future -> assertThatThrownBy(future::join)
                .isInstanceOf(CompletionException.class)
                .cause().isSameAs(closed));
        assertThat(backing.getBanks().join()).containsExactly("vault");
        assertThat(contexts).isEmpty();
    }

    @Test
    void bank_lifecycle_call_whose_provider_returns_no_future_fails_the_returned_future() {
        EconomyDispatcher futureless = new EconomyDispatcher(lifecycle(() -> null), interceptors, events);

        assertThat(bankLifecycleCalls(futureless)).allSatisfy(future -> assertThatThrownBy(future::join)
                .isInstanceOf(CompletionException.class)
                .cause().isInstanceOf(IllegalStateException.class)
                .hasMessage("The provider returned no future"));
        assertThat(backing.getBanks().join()).containsExactly("vault");
        assertThat(contexts).isEmpty();
    }

    private static List<CompletableFuture<?>> bankLifecycleCalls(EconomyDispatcher target) {
        return List.of(target.createBank("reserve", ALICE), target.deleteBank("vault"),
                target.setBankMemberPermission("vault", ALICE, AccountPermission.DEPOSIT, true));
    }

    /** A banking provider over the backing mock whose bank lifecycle calls {@code answer} serves. */
    private BankingEconomy lifecycle(Supplier<CompletableFuture<?>> answer) {
        Set<String> lifecycle = Set.of("createBank", "deleteBank", "setBankMemberPermission");
        return (BankingEconomy) Proxy.newProxyInstance(BankingEconomy.class.getClassLoader(),
                new Class<?>[]{BankingEconomy.class}, (proxy, method, args) -> {
                    if (lifecycle.contains(method.getName())) {
                        return answer.get();
                    }
                    try {
                        return method.invoke(backing, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private BankingEconomy scripted(Supplier<CompletableFuture<EconomyResult>> answer) {
        return (BankingEconomy) Proxy.newProxyInstance(BankingEconomy.class.getClassLoader(),
                new Class<?>[]{BankingEconomy.class}, (proxy, method, args) -> {
                    if (method.getName().equals("bankDeposit") || method.getName().equals("bankWithdraw")) {
                        return answer.get();
                    }
                    try {
                        return method.invoke(backing, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}
