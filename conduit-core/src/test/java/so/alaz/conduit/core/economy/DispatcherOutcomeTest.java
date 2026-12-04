package so.alaz.conduit.core.economy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.TransactionContext;
import so.alaz.conduit.api.event.EconomyTransactionEvent;
import so.alaz.conduit.api.exception.IdempotencyMismatchException;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.support.LogCapture;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.core.support.ScriptedEconomy;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static so.alaz.conduit.core.support.ScriptedEconomy.COINS;

/**
 * Covers the normalisation of provider failures and the publication of one
 * event per provider entry.
 */
class DispatcherOutcomeTest {

    private static final BigDecimal TEN = new BigDecimal("10.00");

    private final UUID alice = UUID.randomUUID();
    private final UUID bob = UUID.randomUUID();

    private ScriptedEconomy provider;
    private RecordingEventPublisher events;
    private EconomyDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        provider = new ScriptedEconomy();
        events = new RecordingEventPublisher();
        dispatcher = new EconomyDispatcher(provider, new InterceptorBus(), events);
    }

    @Test
    void provider_throw_is_Indeterminate() {
        IllegalStateException failure = new IllegalStateException("database offline");
        provider.answering(call -> { throw failure; });

        EconomyResult result = dispatcher.deposit(alice, TEN).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class, unknown -> {
            assertThat(unknown.cause()).isSameAs(failure);
            assertThat(unknown.operationId()).isNull();
            assertThat(unknown.message()).contains("database offline");
        });
        assertThat(events.events()).isEmpty();
    }

    @Test
    void exceptional_completion_is_Indeterminate() {
        IllegalStateException failure = new IllegalStateException("commit lost");
        provider.answering(call -> CompletableFuture.failedFuture(failure));

        EconomyResult result = dispatcher.withdraw(alice, TEN).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                unknown -> assertThat(unknown.cause()).isSameAs(failure));
    }

    @Test
    void exceptional_completion_through_a_dependent_stage_carries_the_original_cause() {
        IllegalStateException failure = new IllegalStateException("commit lost");
        provider.answering(call -> CompletableFuture.<EconomyResult>completedFuture(null)
                .thenApply(ignored -> { throw failure; }));

        EconomyResult result = dispatcher.withdraw(alice, TEN).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                unknown -> assertThat(unknown.cause()).isSameAs(failure));
    }

    @Test
    void null_future_is_Indeterminate() {
        provider.answering(call -> null);

        EconomyResult result = dispatcher.set(alice, TEN).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                unknown -> assertThat(unknown.cause()).isNull());
    }

    @Test
    void null_result_is_Indeterminate() {
        provider.answering(call -> CompletableFuture.completedFuture(null));

        EconomyResult result = dispatcher.transfer(alice, bob, TEN).join();

        assertThat(result).isInstanceOf(EconomyResult.Indeterminate.class);
    }

    @Test
    void mismatch_in_cause_chain_passes_through_exceptionally() {
        IdempotencyMismatchException mismatch = new IdempotencyMismatchException(UUID.randomUUID(), "parameters differ");
        provider.answering(call -> CompletableFuture.failedFuture(new IllegalStateException("wrapped", mismatch)));

        assertThatThrownBy(() -> dispatcher.deposit(alice, TEN).join())
                .isInstanceOf(CompletionException.class)
                .hasCause(mismatch);

        provider.answering(call -> { throw new IllegalStateException("thrown", mismatch); });

        assertThatThrownBy(() -> dispatcher.deposit(alice, TEN).join())
                .isInstanceOf(CompletionException.class)
                .hasCause(mismatch);
    }

    @Test
    void synchronous_IAE_from_conduit_checks_is_unchanged() {
        assertThatThrownBy(() -> dispatcher.deposit(alice, new BigDecimal("1.001")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dispatcher.withdraw(alice, BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dispatcher.transfer(alice, alice, TEN))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(provider.calls()).isEmpty();
    }

    @Test
    void provider_thrown_IAE_is_Indeterminate() {
        IllegalArgumentException failure = new IllegalArgumentException("provider refuses the amount");
        provider.answering(call -> { throw failure; });

        EconomyResult result = dispatcher.deposit(alice, TEN).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                unknown -> assertThat(unknown.cause()).isSameAs(failure));
    }

    @Test
    void one_event_per_entry() {
        Transaction first = entry(TransactionType.DEPOSIT, alice, null, Map.of());
        Transaction second = entry(TransactionType.DEPOSIT, alice, null, Map.of());
        provider.answering(success(alice, List.of(first, second), null));

        dispatcher.deposit(alice, TEN).join();

        assertThat(published()).extracting(EconomyTransactionEvent::getTransaction).containsExactly(first, second);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("callerInterruptions")
    void caller_that_ends_its_future_first_does_not_suppress_the_events(
            String name, Consumer<CompletableFuture<EconomyResult>> interrupt) {

        CompletableFuture<EconomyResult> answer = new CompletableFuture<>();
        provider.answering(call -> answer);
        Transaction deposited = entry(TransactionType.DEPOSIT, alice, null, Map.of());

        CompletableFuture<EconomyResult> returned = dispatcher.deposit(alice, TEN);
        interrupt.accept(returned);
        answer.complete(success(alice, List.of(deposited), null));

        assertThat(returned).isDone();
        assertThat(published()).extracting(EconomyTransactionEvent::getTransaction).containsExactly(deposited);
    }

    static Stream<Arguments> callerInterruptions() {
        return Stream.of(
                Arguments.of("cancel", (Consumer<CompletableFuture<EconomyResult>>) future -> future.cancel(false)),
                Arguments.of("orTimeout", (Consumer<CompletableFuture<EconomyResult>>) future -> {
                    future.orTimeout(1, TimeUnit.MILLISECONDS);
                    assertThatThrownBy(future::join).hasCauseInstanceOf(TimeoutException.class);
                }),
                Arguments.of("complete", (Consumer<CompletableFuture<EconomyResult>>) future ->
                        future.complete(new EconomyResult.ProviderError("caller default", null))));
    }

    @Test
    void returned_future_carries_the_provider_answer_and_a_mismatch_unchanged() {
        CompletableFuture<EconomyResult> answer = new CompletableFuture<>();
        provider.answering(call -> answer);
        EconomyResult.Success committed = success(alice, List.of(entry(TransactionType.DEPOSIT, alice, null, Map.of())), null);

        CompletableFuture<EconomyResult> returned = dispatcher.deposit(alice, TEN);
        assertThat(returned).isNotDone();
        answer.complete(committed);

        assertThat(returned.join()).isSameAs(committed);

        IdempotencyMismatchException mismatch = new IdempotencyMismatchException(UUID.randomUUID(), "parameters differ");
        provider.answering(call -> CompletableFuture.failedFuture(mismatch));

        assertThatThrownBy(() -> dispatcher.deposit(alice, TEN).get())
                .isInstanceOf(ExecutionException.class)
                .hasCause(mismatch);
    }

    @Test
    void two_transfer_events_share_the_operation_id() {
        UUID operationId = UUID.randomUUID();
        Transaction out = entry(TransactionType.TRANSFER_OUT, alice, null, Map.of());
        Transaction in = entry(TransactionType.TRANSFER_IN, bob, null, Map.of());
        provider.answering(success(alice, List.of(out, in), operationId));

        dispatcher.transfer(alice, bob, TEN).join();

        assertThat(published()).hasSize(2)
                .allSatisfy(event -> assertThat(event.getOperationId()).isEqualTo(operationId));
    }

    @Test
    void no_event_for_Success_without_entries() {
        provider.answering(new EconomyResult.Success(alice, COINS, TEN, null));

        EconomyResult result = dispatcher.deposit(alice, TEN).join();

        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        assertThat(events.events()).isEmpty();
    }

    @Test
    void source_only_transfer_publishes_no_TRANSFER_IN_event() {
        Transaction out = entry(TransactionType.TRANSFER_OUT, alice, null, Map.of());
        provider.answering(success(alice, List.of(out), null));

        dispatcher.transfer(alice, bob, TEN).join();

        assertThat(published()).extracting(event -> event.getTransaction().type())
                .containsExactly(TransactionType.TRANSFER_OUT);
    }

    @Test
    void no_balance_read_in_the_transfer_path() {
        Transaction out = entry(TransactionType.TRANSFER_OUT, alice, null, Map.of());
        provider.answering(success(alice, List.of(out), null));

        dispatcher.transfer(alice, bob, TEN).join();
        dispatcher.transfer(alice, bob, TEN, "gift").join();

        assertThat(provider.balanceReads()).isZero();
    }

    @Test
    @SuppressWarnings("deprecation")
    void event_copy_takes_request_metadata_and_reason_only_where_entry_has_none() {
        Transaction bare = entry(TransactionType.DEPOSIT, alice, null, Map.of());
        Transaction annotated = entry(TransactionType.DEPOSIT, alice, "provider reason", Map.of("provider", "tag"));
        provider.answering(success(alice, List.of(bare, annotated), null));

        EconomyResult result = TransactionContext.supplyWith(Map.of("source", "quest"),
                () -> dispatcher.deposit(alice, TEN, "call reason")).join();

        List<Transaction> copies = published().stream().map(EconomyTransactionEvent::getTransaction).toList();
        assertThat(copies.get(0).reason()).isEqualTo("call reason");
        assertThat(copies.get(0).metadata()).isEqualTo(Map.of("source", "quest"));
        assertThat(copies.get(0)).usingRecursiveComparison().ignoringFields("reason", "metadata").isEqualTo(bare);
        assertThat(copies.get(1)).isEqualTo(annotated);
        assertThat(((EconomyResult.Success) result).entries()).containsExactly(bare, annotated);
    }

    @Test
    void publish_failure_never_changes_the_result() {
        LogCapture log = new LogCapture();
        EconomyDispatcher failing = new EconomyDispatcher(provider, new InterceptorBus(),
                event -> { throw new IllegalStateException("listener exploded"); }, log.logger());
        EconomyResult.Success success = success(alice, List.of(entry(TransactionType.DEPOSIT, alice, null, Map.of())), null);
        provider.answering(success);

        EconomyResult result = failing.deposit(alice, TEN).join();

        assertThat(result).isSameAs(success);
        assertThat(log.records()).hasSize(1);
        assertThat(log.records().get(0).getThrown()).hasMessage("listener exploded");
    }

    @ParameterizedTest
    @MethodSource("noEffectOutcomes")
    void no_event_on_Rejected_Unsupported_ProviderError_Indeterminate(EconomyResult outcome) {
        provider.answering(outcome);

        EconomyResult deposit = dispatcher.deposit(alice, TEN).join();
        EconomyResult transfer = dispatcher.transfer(alice, bob, TEN).join();

        assertThat(deposit).isSameAs(outcome);
        assertThat(transfer).isSameAs(outcome);
        assertThat(events.events()).isEmpty();
    }

    static Stream<EconomyResult> noEffectOutcomes() {
        return Stream.of(
                new EconomyResult.Rejected("scripted:refused", "refused"),
                new EconomyResult.Unsupported("currency"),
                new EconomyResult.ProviderError("failed", null),
                new EconomyResult.Indeterminate(null, "unknown", null));
    }

    @Test
    void set_publishes_exactly_one_ADMIN_SET_event() {
        MockEconomy mock = MockEconomy.builder().withCurrency("coins", "$", 2).withAccount(alice, TEN).build();
        EconomyDispatcher overMock = new EconomyDispatcher(mock, new InterceptorBus(), events);

        overMock.set(alice, new BigDecimal("25.00")).join();

        assertThat(published()).singleElement().satisfies(event -> {
            assertThat(event.getTransaction().type()).isEqualTo(TransactionType.ADMIN_SET);
            assertThat(event.getTransaction().balanceBefore()).isEqualByComparingTo("10.00");
            assertThat(event.getTransaction().balanceAfter()).isEqualByComparingTo("25.00");
        });
    }

    @Test
    void failed_provider_read_fails_the_future() {
        IllegalStateException failure = new IllegalStateException("read failed");
        provider.balances(() -> { throw failure; });

        CompletableFuture<?> thrown = dispatcher.getBalance(alice);
        provider.balances(() -> null);
        CompletableFuture<?> missing = dispatcher.getBalance(alice);
        provider.balances(() -> CompletableFuture.failedFuture(failure));
        CompletableFuture<?> failed = dispatcher.getBalance(alice);

        assertThat(thrown).isCompletedExceptionally();
        assertThatThrownBy(thrown::join).hasCause(failure);
        assertThat(missing).isCompletedExceptionally();
        assertThat(failed).isCompletedExceptionally();
    }

    @Test
    void caller_is_attributed_on_every_event() {
        CallerToken token = CallerToken.create(TestPlugins.named("Shop"), "Shop");
        provider.answering(success(alice, List.of(
                entry(TransactionType.TRANSFER_OUT, alice, null, Map.of()),
                entry(TransactionType.TRANSFER_IN, bob, null, Map.of())), null));

        CallerToken.runWith(token, () -> dispatcher.transfer(alice, bob, TEN).join());

        assertThat(published()).hasSize(2).allSatisfy(event -> assertThat(event.getCaller()).isSameAs(token));
    }

    private List<EconomyTransactionEvent> published() {
        return events.ofType(EconomyTransactionEvent.class);
    }

    private static EconomyResult.Success success(UUID account, List<Transaction> entries, UUID operationId) {
        return new EconomyResult.Success(account, COINS, TEN, entries.isEmpty() ? null : entries.get(0), entries,
                operationId, false);
    }

    private static Transaction entry(TransactionType type, UUID target, String reason, Map<String, String> metadata) {
        return new Transaction(UUID.randomUUID(), type, null, target, COINS, TEN, BigDecimal.ZERO, TEN, reason,
                metadata, Instant.now());
    }
}
