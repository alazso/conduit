package so.alaz.conduit.core.economy;

import org.bukkit.event.Event;
import org.bukkit.plugin.ServicePriority;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import so.alaz.conduit.api.Conduit;
import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.economy.MutationRequest;
import so.alaz.conduit.api.economy.MutationRequest.Kind;
import so.alaz.conduit.api.economy.TransactionalEconomy;
import so.alaz.conduit.api.event.EconomyTransactionEvent;
import so.alaz.conduit.api.event.EconomyTransactionInterceptor.InterceptContext;
import so.alaz.conduit.api.exception.IdempotencyMismatchException;
import so.alaz.conduit.api.exception.ProviderNotFoundException;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.core.interceptor.InterceptorBus;
import so.alaz.conduit.core.registry.ProviderRegistryImpl;
import so.alaz.conduit.core.support.GatedTransactionalEconomy;
import so.alaz.conduit.core.support.RecordingEventPublisher;
import so.alaz.conduit.core.support.RecordingNativeEconomy;
import so.alaz.conduit.core.support.TestPlugins;
import so.alaz.conduit.testing.MockEconomy;
import so.alaz.taffy.test.RaceRunner;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Covers keyed mutations, {@link TransactionalEconomy#findOperation} through a
 * handle, the answer to a vetoed keyed resubmission, and concurrent
 * submissions under one key.
 */
class IdempotencyDispatchTest {

    private static final BigDecimal TEN = new BigDecimal("10.00");
    private static final UUID ALICE = UUID.randomUUID();
    private static final UUID BOB = UUID.randomUUID();
    private static final UUID CAROL = UUID.randomUUID();
    private static final Currency COINS = RecordingNativeEconomy.COINS;
    private static final Currency GEMS = RecordingNativeEconomy.GEMS;

    private final List<InterceptContext> contexts = new CopyOnWriteArrayList<>();
    private final AtomicBoolean veto = new AtomicBoolean();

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
        interceptors.register(context -> !veto.get(), TestPlugins.named("Guard"), ServicePriority.Low);
        registry = new ProviderRegistryImpl(events, interceptors);
        Conduit.init(registry);
    }

    @AfterEach
    void tearDown() {
        Conduit.shutdown();
    }

    /**
     * The fingerprint components of one request.
     *
     * @param kind         the kind
     * @param account      the account
     * @param counterparty the counterparty of a transfer
     * @param currency     the currency
     * @param amount       the amount
     */
    record Spec(Kind kind, UUID account, @Nullable UUID counterparty, Currency currency, BigDecimal amount) {
        MutationRequest keyed(UUID operationId, String reason) {
            return new MutationRequest(kind, account, counterparty, amount, currency, operationId, null, reason,
                    Map.of(), CallerToken.ANONYMOUS);
        }
    }

    /**
     * A committed request and a resubmission that changes one component.
     *
     * @param component   the changed component
     * @param committed   the committed request
     * @param resubmitted the resubmitted request
     */
    record Change(String component, Spec committed, Spec resubmitted) {
        @Override
        public String toString() {
            return component;
        }
    }

    static Stream<Change> changes() {
        Spec deposit = new Spec(Kind.DEPOSIT, ALICE, null, COINS, TEN);
        Spec transfer = new Spec(Kind.TRANSFER, ALICE, BOB, COINS, TEN);
        return Stream.of(
                new Change("kind", deposit, new Spec(Kind.WITHDRAW, ALICE, null, COINS, TEN)),
                new Change("account", deposit, new Spec(Kind.DEPOSIT, BOB, null, COINS, TEN)),
                new Change("counterparty", transfer, new Spec(Kind.TRANSFER, ALICE, CAROL, COINS, TEN)),
                new Change("currency id", deposit, new Spec(Kind.DEPOSIT, ALICE, null, GEMS, TEN)),
                new Change("amount", deposit, new Spec(Kind.DEPOSIT, ALICE, null, COINS, new BigDecimal("11.00"))));
    }

    static Spec specOf(Kind kind) {
        return switch (kind) {
            case DEPOSIT -> new Spec(Kind.DEPOSIT, ALICE, null, COINS, TEN);
            case WITHDRAW -> new Spec(Kind.WITHDRAW, ALICE, null, COINS, TEN);
            case SET -> new Spec(Kind.SET, ALICE, null, COINS, new BigDecimal("25.00"));
            case TRANSFER -> new Spec(Kind.TRANSFER, ALICE, BOB, COINS, TEN);
        };
    }

    /**
     * A named way for a provider to fail an operation lookup.
     *
     * @param name   the failure form
     * @param lookup the failing lookup
     */
    record LookupFailure(String name, Function<UUID, CompletableFuture<Optional<EconomyResult.Success>>> lookup) {
        @Override
        public String toString() {
            return name;
        }
    }

    static Stream<LookupFailure> lookupFailures() {
        return Stream.of(
                new LookupFailure("exceptional lookup future",
                        id -> CompletableFuture.failedFuture(new IllegalStateException("database offline"))),
                new LookupFailure("synchronous throw", id -> {
                    throw new IllegalStateException("connection pool exhausted");
                }),
                new LookupFailure("null future", id -> null),
                new LookupFailure("AbstractMethodError from a provider built before findOperation", id -> {
                    throw new AbstractMethodError("findOperation");
                }));
    }

    /**
     * A stored success from which the fingerprint of a transfer cannot be read.
     *
     * @param name    the defect
     * @param entries the stored entries
     */
    record Unreadable(String name, List<Transaction> entries) {
        @Override
        public String toString() {
            return name;
        }
    }

    static Stream<Unreadable> unreadableEntries() {
        return Stream.of(
                new Unreadable("no entries", List.of()),
                new Unreadable("source entry only", List.of(entry(TransactionType.TRANSFER_OUT, ALICE, TEN))),
                new Unreadable("bank entry", List.of(entry(TransactionType.BANK_DEPOSIT, ALICE, TEN))),
                new Unreadable("legs with different amounts", List.of(
                        entry(TransactionType.TRANSFER_OUT, ALICE, TEN),
                        entry(TransactionType.TRANSFER_IN, BOB, new BigDecimal("9.00")))));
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

    @ParameterizedTest
    @EnumSource(Kind.class)
    void veto_committed_same_fingerprint_returns_stored_replay(Kind kind) {
        MockEconomy backing = funded();
        RecordingNativeEconomy provider = recordingOver(backing);
        Economy handle = handleOver(provider);
        UUID operationId = UUID.randomUUID();
        Spec spec = specOf(kind);
        EconomyResult.Success first = (EconomyResult.Success) handle.execute(spec.keyed(operationId, "first")).join();
        Map<UUID, BigDecimal> balances = balances(backing);
        List<Transaction> history = backing.getTransactionHistory(ALICE, 100).join();
        events.clear();
        veto.set(true);

        EconomyResult replay = handle.execute(spec.keyed(operationId, "retry")).join();

        assertThat(first.replayed()).isFalse();
        assertThat(replay).isInstanceOfSatisfying(EconomyResult.Success.class, success -> {
            assertThat(success.replayed()).isTrue();
            assertThat(success.operationId()).isEqualTo(operationId);
            assertThat(success.entries()).isEqualTo(first.entries());
            assertThat(success.newBalance()).isEqualByComparingTo(first.newBalance());
        });
        assertThat(balances(backing)).isEqualTo(balances);
        assertThat(backing.getTransactionHistory(ALICE, 100).join()).isEqualTo(history);
        assertThat(provider.requests()).hasSize(1);
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("changes")
    void veto_committed_different_fingerprint_fails_with_mismatch(Change change) {
        MockEconomy backing = funded();
        RecordingNativeEconomy provider = recordingOver(backing);
        Economy handle = handleOver(provider);
        UUID operationId = UUID.randomUUID();
        assertThat(handle.execute(change.committed().keyed(operationId, null)).join())
                .isInstanceOf(EconomyResult.Success.class);
        Map<UUID, BigDecimal> balances = balances(backing);
        events.clear();
        veto.set(true);

        CompletableFuture<EconomyResult> resubmitted = handle.execute(change.resubmitted().keyed(operationId, null));

        assertThatThrownBy(resubmitted::join)
                .isInstanceOf(CompletionException.class)
                .cause()
                .isInstanceOfSatisfying(IdempotencyMismatchException.class,
                        mismatch -> assertThat(mismatch.operationId()).isEqualTo(operationId));
        assertThat(balances(backing)).isEqualTo(balances);
        assertThat(provider.requests()).hasSize(1);
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @Test
    void veto_not_committed_answers_interceptor_veto() {
        RecordingNativeEconomy provider = new RecordingNativeEconomy();
        Economy handle = handleOver(provider);
        UUID operationId = UUID.randomUUID();
        veto.set(true);

        EconomyResult result = handle.execute(specOf(Kind.DEPOSIT).keyed(operationId, null)).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Rejected.class,
                rejected -> assertThat(rejected.code()).isEqualTo(EconomyResult.Rejected.INTERCEPTOR_VETO));
        assertThat(provider.lookups()).containsExactly(operationId);
        assertThat(provider.requests()).isEmpty();
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("lookupFailures")
    void veto_lookup_failure_answers_Indeterminate(LookupFailure failure) {
        RecordingNativeEconomy provider = new RecordingNativeEconomy().lookingUp(failure.lookup());
        Economy handle = handleOver(provider);
        UUID operationId = UUID.randomUUID();
        veto.set(true);

        EconomyResult result = handle.execute(specOf(Kind.TRANSFER).keyed(operationId, null)).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                unknown -> assertThat(unknown.operationId()).isEqualTo(operationId));
        assertThat(provider.lookups()).containsExactly(operationId);
        assertThat(provider.requests()).isEmpty();
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @Test
    void veto_lookup_completing_with_no_value_answers_Indeterminate() {
        RecordingNativeEconomy provider = new RecordingNativeEconomy()
                .lookingUp(id -> CompletableFuture.completedFuture(null));
        Economy handle = handleOver(provider);
        UUID operationId = UUID.randomUUID();
        veto.set(true);

        EconomyResult result = handle.execute(specOf(Kind.DEPOSIT).keyed(operationId, null)).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                unknown -> assertThat(unknown.operationId()).isEqualTo(operationId));
        assertThat(provider.requests()).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unreadableEntries")
    void veto_unreadable_stored_entries_answers_Indeterminate(Unreadable stored) {
        UUID operationId = UUID.randomUUID();
        RecordingNativeEconomy provider = new RecordingNativeEconomy().lookingUp(id -> CompletableFuture.completedFuture(
                Optional.of(stored(stored.entries(), operationId))));
        Economy handle = handleOver(provider);
        veto.set(true);

        EconomyResult result = handle.execute(specOf(Kind.TRANSFER).keyed(operationId, null)).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                unknown -> assertThat(unknown.operationId()).isEqualTo(operationId));
        assertThat(provider.requests()).isEmpty();
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @Test
    void veto_lookup_is_answered_from_the_provider_alone() {
        MockEconomy backing = funded();
        Economy first = handleOver(backing);
        UUID operationId = UUID.randomUUID();
        EconomyResult.Success committed = (EconomyResult.Success) first
                .execute(specOf(Kind.TRANSFER).keyed(operationId, null)).join();
        EconomyDispatcher second = new EconomyDispatcher(backing, interceptors, new RecordingEventPublisher());
        veto.set(true);

        EconomyResult replay = second.execute(specOf(Kind.TRANSFER).keyed(operationId, null)).join();

        assertThat(replay).isInstanceOfSatisfying(EconomyResult.Success.class, success -> {
            assertThat(success.replayed()).isTrue();
            assertThat(success.entries()).isEqualTo(committed.entries());
        });
        assertThat(backing.getBalance(ALICE).join().amount()).isEqualByComparingTo("90.00");
        assertThat(backing.getBalance(BOB).join().amount()).isEqualByComparingTo("10.00");
    }

    @Test
    void veto_on_unkeyed_request_does_not_call_findOperation() {
        RecordingNativeEconomy provider = new RecordingNativeEconomy();
        Economy handle = handleOver(provider);
        veto.set(true);

        EconomyResult result = handle.deposit(ALICE, TEN).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Rejected.class,
                rejected -> assertThat(rejected.code()).isEqualTo(EconomyResult.Rejected.INTERCEPTOR_VETO));
        assertThat(provider.lookups()).isEmpty();
        assertThat(provider.requests()).isEmpty();
    }

    @Test
    void veto_with_1_00_against_stored_1_000_is_a_replay() {
        UUID operationId = UUID.randomUUID();
        EconomyResult.Success stored = stored(List.of(entry(TransactionType.DEPOSIT, ALICE, new BigDecimal("1.000"))),
                operationId);
        RecordingNativeEconomy provider = new RecordingNativeEconomy()
                .lookingUp(id -> CompletableFuture.completedFuture(Optional.of(stored)));
        Economy handle = handleOver(provider);
        veto.set(true);

        EconomyResult result = handle.execute(new Spec(Kind.DEPOSIT, ALICE, null, COINS, new BigDecimal("1.00"))
                .keyed(operationId, null)).join();

        assertThat(stored.replayed()).isFalse();
        assertThat(result).isInstanceOfSatisfying(EconomyResult.Success.class, success -> {
            assertThat(success.replayed()).isTrue();
            assertThat(success.entries()).isEqualTo(stored.entries());
            assertThat(success.operationId()).isEqualTo(operationId);
        });
        assertThat(provider.requests()).isEmpty();
        assertThat(events.ofType(EconomyTransactionEvent.class)).isEmpty();
    }

    @Test
    void concurrent_same_key_through_the_handle_executes_once() throws Exception {
        GatedTransactionalEconomy provider = new GatedTransactionalEconomy();
        Economy handle = handleOver(provider);
        UUID operationId = UUID.randomUUID();
        MutationRequest request = new Spec(Kind.TRANSFER, ALICE, BOB, COINS, TEN).keyed(operationId, "race");
        List<EconomyResult> results;
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<List<EconomyResult>> race = caller.submit(
                    () -> RaceRunner.race(8, submission -> handle.execute(request).join()));
            assertThat(provider.awaitStarted()).isTrue();
            awaitOthersParked(provider, 8);
            provider.release();
            results = race.get(30, TimeUnit.SECONDS);
        } finally {
            provider.release();
            caller.shutdownNow();
        }

        assertThat(provider.executions()).isEqualTo(1);
        assertThat(provider.entered()).hasSize(8).doesNotHaveDuplicates();
        assertThat(results).hasSize(8).allSatisfy(result ->
                assertThat(result).isInstanceOfSatisfying(EconomyResult.Success.class,
                        success -> assertThat(success.operationId()).isEqualTo(operationId)));
        List<EconomyResult.Success> fresh = results.stream()
                .map(EconomyResult.Success.class::cast)
                .filter(success -> !success.replayed())
                .toList();
        assertThat(fresh).hasSize(1);
        assertThat(results.stream().map(EconomyResult.Success.class::cast).filter(EconomyResult.Success::replayed))
                .hasSize(7)
                .allSatisfy(replay -> assertThat(replay.entries()).isEqualTo(fresh.get(0).entries()));
        List<EconomyTransactionEvent> published = events.ofType(EconomyTransactionEvent.class);
        assertThat(published).extracting(event -> event.getTransaction().id())
                .containsExactlyElementsOf(fresh.get(0).entries().stream().map(Transaction::id).toList());
        assertThat(published).extracting(EconomyTransactionEvent::getOperationId).containsOnly(operationId);
    }

    /**
     * Wait until {@code submissions} threads entered the provider and every one
     * of them except the executing thread is parked on the reserved key.
     */
    private static void awaitOthersParked(GatedTransactionalEconomy provider, int submissions)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            List<Thread> entered = provider.entered();
            Thread executing = provider.executing();
            boolean parked = entered.size() == submissions && entered.stream()
                    .filter(thread -> thread != executing)
                    .allMatch(thread -> thread.getState() == Thread.State.WAITING);
            if (parked) {
                return;
            }
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("submissions not parked: " + entered.stream()
                        .map(thread -> thread.getState().toString()).toList());
            }
            Thread.sleep(1);
        }
    }

    private Economy handleOver(Economy provider) {
        registry.register(provider, TestPlugins.named("Provider"), ServicePriority.Normal);
        return registry.getProvider(Economy.class).orElseThrow();
    }

    private static MockEconomy funded() {
        return MockEconomy.builder()
                .withCurrency("coins", "$", 2)
                .withCurrency(GEMS)
                .withAccount(ALICE, new BigDecimal("100.00"))
                .withAccount(BOB, BigDecimal.ZERO)
                .build();
    }

    // Records every request and lookup, and answers them from the backing economy.
    private static RecordingNativeEconomy recordingOver(MockEconomy backing) {
        return new RecordingNativeEconomy().answering(backing::execute).lookingUp(backing::findOperation);
    }

    private static Map<UUID, BigDecimal> balances(MockEconomy backing) {
        return Map.of(
                ALICE, backing.getBalance(ALICE).join().amount(),
                BOB, backing.getBalance(BOB).join().amount(),
                CAROL, backing.getBalance(CAROL).join().amount());
    }

    private static Transaction entry(TransactionType type, UUID target, BigDecimal amount) {
        return new Transaction(UUID.randomUUID(), type, null, target, COINS, amount, BigDecimal.ZERO, amount, null,
                Map.of(), Instant.now());
    }

    private static EconomyResult.Success stored(List<Transaction> entries, UUID operationId) {
        return new EconomyResult.Success(ALICE, COINS, TEN, entries.isEmpty() ? null : entries.get(0), entries,
                operationId, false);
    }
}
