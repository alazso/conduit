package so.alaz.conduit.testing;

import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.caller.CallerToken;
import so.alaz.conduit.api.economy.MultiCurrencyEconomy;
import so.alaz.conduit.api.economy.MutationRequest;
import so.alaz.conduit.api.economy.TransactionalEconomy;
import so.alaz.conduit.api.exception.IdempotencyMismatchException;
import so.alaz.conduit.api.model.Currency;
import so.alaz.conduit.api.model.Transaction;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Conformance suite for {@link TransactionalEconomy} providers, focused on the
 * normative idempotency contract and transaction history. An operation id is
 * unique per provider, so the same id on another account is a mismatch.
 *
 * <p>Two hooks reach behaviour the suite cannot cause through the API.
 * {@link #restartProvider()} closes the provider and opens it again over the
 * same storage, and {@link #failNextLookup()} makes the next
 * {@link TransactionalEconomy#findOperation} fail. Each defaults to "not
 * available", and the cases that need it are then skipped through a JUnit
 * assumption.
 *
 * <p>The concurrency cases release several submissions of one operation id at
 * once with a {@link CyclicBarrier}, over many rounds. They do not force the
 * submissions to overlap inside the provider.
 */
public abstract class AbstractTransactionalEconomyConformanceTest {

    private static final int ROUNDS = 50;
    private static final int SUBMISSIONS = 8;
    private static final long TIMEOUT_SECONDS = 30;
    private static final int HISTORY_LIMIT = 1000;

    private TransactionalEconomy economy;

    /**
     * @return a fresh transactional provider with no pre-existing accounts
     */
    protected abstract TransactionalEconomy createTransactionalEconomy();

    /**
     * Close the provider returned by the last
     * {@link #createTransactionalEconomy()} (or by the last call of this
     * method) and open it again over the same storage, as a server restart
     * does. The suite uses the returned provider from then on.
     *
     * @return the reopened provider, or {@code null} when the provider keeps
     *         nothing across a restart; the restart cases are then skipped
     */
    protected @Nullable TransactionalEconomy restartProvider() {
        return null;
    }

    /**
     * Make the next {@link TransactionalEconomy#findOperation} on the provider
     * under test fail, so that its future completes exceptionally.
     *
     * @return {@code true} when the failure is armed; {@code false} (the
     *         default) when the provider cannot inject one, and the case is
     *         then skipped
     */
    protected boolean failNextLookup() {
        return false;
    }

    @BeforeEach
    void initProvider() {
        economy = createTransactionalEconomy();
    }

    private BigDecimal money(String value) {
        return new BigDecimal(value);
    }

    private void fund(UUID uuid, String amount) {
        economy.createAccount(uuid).join();
        economy.set(uuid, money(amount)).join();
    }

    private BigDecimal balanceOf(UUID uuid) {
        return economy.getBalance(uuid).join().amount();
    }

    private List<Transaction> historyOf(UUID uuid) {
        return economy.getTransactionHistory(uuid, HISTORY_LIMIT).join();
    }

    private MutationRequest request(MutationRequest.Kind kind, UUID account, @Nullable UUID counterparty,
                                    String amount, @Nullable UUID operationId, @Nullable UUID actor,
                                    @Nullable String reason, Map<String, String> metadata, CallerToken caller) {
        return new MutationRequest(kind, account, counterparty, money(amount), economy.defaultCurrency(),
                operationId, actor, reason, metadata, caller);
    }

    private MutationRequest keyed(MutationRequest.Kind kind, UUID account, @Nullable UUID counterparty,
                                  String amount, UUID operationId) {
        return request(kind, account, counterparty, amount, operationId, null, null, Map.of(),
                CallerToken.ANONYMOUS);
    }

    private static EconomyResult.Success success(EconomyResult result) {
        assertThat(result).isInstanceOf(EconomyResult.Success.class);
        return (EconomyResult.Success) result;
    }

    @Test
    void deposit_is_recorded_in_history() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");
        economy.deposit(uuid, money("10.00")).join();

        List<Transaction> history = economy.getTransactionHistory(uuid, 10).join();
        assertThat(history).isNotEmpty();
        assertThat(history.get(0).amount()).isEqualByComparingTo("10.00");
    }

    @Test
    void same_id_same_params_returns_original_without_reexecuting() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");
        UUID op = UUID.randomUUID();

        int historyBefore = economy.getTransactionHistory(uuid, 100).join().size();
        EconomyResult first = economy.depositIdempotent(uuid, money("10.00"), op).join();
        EconomyResult second = economy.depositIdempotent(uuid, money("10.00"), op).join();

        assertThat(first).isInstanceOf(EconomyResult.Success.class);
        assertThat(second).isInstanceOf(EconomyResult.Success.class);
        // Not re-executed: balance reflects a single deposit.
        assertThat(economy.getBalance(uuid).join().amount()).isEqualByComparingTo("10.00");
        assertThat(economy.getTransactionHistory(uuid, 100).join()).hasSize(historyBefore + 1);

        EconomyResult.Success s1 = (EconomyResult.Success) first;
        EconomyResult.Success s2 = (EconomyResult.Success) second;
        assertThat(s1.replayed()).isFalse();
        assertThat(s2.replayed()).isTrue();
        assertThat(s2.newBalance()).isEqualByComparingTo(s1.newBalance());
        assertThat(s2.transaction()).isEqualTo(s1.transaction());
        assertThat(s2.entries()).isEqualTo(s1.entries());
        assertThat(s2.operationId()).isEqualTo(op);
    }

    @Test
    void same_id_different_params_fails_with_mismatch() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");
        UUID op = UUID.randomUUID();

        economy.depositIdempotent(uuid, money("10.00"), op).join();

        assertThatThrownBy(() -> economy.depositIdempotent(uuid, money("99.00"), op).join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(IdempotencyMismatchException.class);
    }

    @Test
    void distinct_ids_execute_independently() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");

        economy.depositIdempotent(uuid, money("10.00"), UUID.randomUUID()).join();
        economy.depositIdempotent(uuid, money("10.00"), UUID.randomUUID()).join();

        assertThat(economy.getBalance(uuid).join().amount()).isEqualByComparingTo("20.00");
    }

    @Test
    void same_id_on_a_different_account_is_a_mismatch() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        fund(a, "0.00");
        fund(b, "0.00");
        UUID op = UUID.randomUUID();

        EconomyResult first = economy.depositIdempotent(a, money("10.00"), op).join();

        assertThat(first).isInstanceOf(EconomyResult.Success.class);
        assertThatThrownBy(() -> economy.depositIdempotent(b, money("10.00"), op).join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(IdempotencyMismatchException.class);
        assertThat(economy.getBalance(a).join().amount()).isEqualByComparingTo("10.00");
        assertThat(economy.getBalance(b).join().amount()).isEqualByComparingTo("0.00");
    }

    @Test
    void same_id_with_a_different_kind_is_a_mismatch() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "100.00");
        UUID op = UUID.randomUUID();
        int historyBefore = historyOf(uuid).size();

        success(economy.depositIdempotent(uuid, money("10.00"), op).join());

        assertThatThrownBy(() -> economy.withdrawIdempotent(uuid, money("10.00"), op).join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(IdempotencyMismatchException.class);
        assertThat(balanceOf(uuid)).isEqualByComparingTo("110.00");
        assertThat(historyOf(uuid)).hasSize(historyBefore + 1);
    }

    @Test
    void same_id_with_a_different_counterparty_is_a_mismatch() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        UUID c = UUID.randomUUID();
        fund(a, "100.00");
        fund(b, "0.00");
        fund(c, "0.00");
        UUID op = UUID.randomUUID();

        success(economy.transferIdempotent(a, b, money("25.00"), op).join());

        assertThatThrownBy(() -> economy.transferIdempotent(a, c, money("25.00"), op).join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(IdempotencyMismatchException.class);
        assertThat(balanceOf(a)).isEqualByComparingTo("75.00");
        assertThat(balanceOf(b)).isEqualByComparingTo("25.00");
        assertThat(balanceOf(c)).isEqualByComparingTo("0.00");
    }

    @Test
    void same_id_in_a_different_currency_is_a_mismatch() {
        Currency other = null;
        if (economy instanceof MultiCurrencyEconomy multi) {
            for (Currency supported : multi.supportedCurrencies()) {
                if (!supported.id().equals(economy.defaultCurrency().id())) {
                    other = supported;
                    break;
                }
            }
        }
        assumeTrue(other != null, "the provider supports no currency besides its default");
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");
        UUID op = UUID.randomUUID();
        MutationRequest inOther = new MutationRequest(MutationRequest.Kind.DEPOSIT, uuid, null, money("10.00"),
                other, op, null, null, Map.of(), CallerToken.ANONYMOUS);

        success(economy.depositIdempotent(uuid, money("10.00"), op).join());

        assertThatThrownBy(() -> economy.execute(inOther).join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(IdempotencyMismatchException.class);
        assertThat(balanceOf(uuid)).isEqualByComparingTo("10.00");
        assertThat(((MultiCurrencyEconomy) economy).getBalance(uuid, other).join().amount())
                .isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void transferIdempotent_does_not_double_apply_on_replay() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        fund(from, "100.00");
        fund(to, "0.00");
        UUID op = UUID.randomUUID();

        economy.transferIdempotent(from, to, money("30.00"), op).join();
        economy.transferIdempotent(from, to, money("30.00"), op).join();

        assertThat(economy.getBalance(from).join().amount()).isEqualByComparingTo("70.00");
        assertThat(economy.getBalance(to).join().amount()).isEqualByComparingTo("30.00");
    }

    @Test
    void transferIdempotent_distinct_ids_apply_each_time() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        fund(from, "100.00");
        fund(to, "0.00");

        economy.transferIdempotent(from, to, money("30.00"), UUID.randomUUID()).join();
        economy.transferIdempotent(from, to, money("30.00"), UUID.randomUUID()).join();

        assertThat(economy.getBalance(from).join().amount()).isEqualByComparingTo("40.00");
        assertThat(economy.getBalance(to).join().amount()).isEqualByComparingTo("60.00");
    }

    @Test
    void transferIdempotent_to_the_same_account_is_refused_on_first_call_and_on_replay() {
        UUID account = UUID.randomUUID();
        fund(account, "100.00");
        UUID op = UUID.randomUUID();

        AbstractEconomyConformanceTest.assertRefused(
                () -> economy.transferIdempotent(account, account, money("30.00"), op).join());
        AbstractEconomyConformanceTest.assertRefused(
                () -> economy.transferIdempotent(account, account, money("30.00"), op).join());

        assertThat(economy.getBalance(account).join().amount()).isEqualByComparingTo("100.00");
    }

    // --- Operation ids and replays ---

    @Test
    void every_mutation_Success_carries_a_non_null_operation_id() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        fund(a, "100.00");
        fund(b, "0.00");

        List<EconomyResult> plain = List.of(
                economy.deposit(a, money("5.00")).join(),
                economy.withdraw(a, money("5.00")).join(),
                economy.set(a, money("90.00")).join(),
                economy.transfer(a, b, money("5.00")).join());
        for (EconomyResult result : plain) {
            EconomyResult.Success fresh = success(result);
            assertThat(fresh.operationId()).as("operation id of %s", result.describe()).isNotNull();
            assertThat(economy.findOperation(fresh.operationId()).join())
                    .as("findOperation for the operation id of %s", result.describe())
                    .hasValueSatisfying(found -> {
                        assertThat(found.replayed()).isTrue();
                        assertThat(found.operationId()).isEqualTo(fresh.operationId());
                        assertThat(found.entries()).isEqualTo(fresh.entries());
                    });
        }

        for (MutationRequest.Kind kind : MutationRequest.Kind.values()) {
            UUID op = UUID.randomUUID();
            UUID counterparty = kind == MutationRequest.Kind.TRANSFER ? b : null;
            EconomyResult result = economy.execute(keyed(kind, a, counterparty, "1.00", op)).join();
            assertThat(success(result).operationId()).as("operation id of a keyed %s", kind).isEqualTo(op);
        }
    }

    @Test
    void keyed_resubmission_under_the_id_of_an_unkeyed_Success_is_a_replay() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");
        int historyBefore = historyOf(uuid).size();

        EconomyResult.Success fresh = success(economy.deposit(uuid, money("10.00")).join());
        EconomyResult.Success replay = success(
                economy.depositIdempotent(uuid, money("10.00"), fresh.operationId()).join());

        assertThat(fresh.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.operationId()).isEqualTo(fresh.operationId());
        assertThat(replay.entries()).isEqualTo(fresh.entries());
        assertThat(balanceOf(uuid)).isEqualByComparingTo("10.00");
        assertThat(historyOf(uuid)).hasSize(historyBefore + 1);
    }

    @Test
    void replay_returns_recorded_values_with_replayed_true() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");
        UUID op = UUID.randomUUID();

        EconomyResult.Success fresh = success(economy.depositIdempotent(uuid, money("10.00"), op).join());
        economy.deposit(uuid, money("5.00")).join();
        int historySize = historyOf(uuid).size();

        EconomyResult.Success replay = success(economy.depositIdempotent(uuid, money("10.00"), op).join());

        assertThat(fresh.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.newBalance()).as("newBalance recorded at commit").isEqualByComparingTo("10.00");
        assertThat(replay.entries()).isEqualTo(fresh.entries());
        assertThat(replay.operationId()).isEqualTo(op);
        assertThat(balanceOf(uuid)).isEqualByComparingTo("15.00");
        assertThat(historyOf(uuid)).hasSize(historySize);
    }

    @Test
    void same_id_with_1_00_and_1_000_is_a_replay() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");
        UUID op = UUID.randomUUID();

        EconomyResult.Success fresh = success(economy.depositIdempotent(uuid, money("1.00"), op).join());
        EconomyResult.Success replay = success(economy.depositIdempotent(uuid, money("1.000"), op).join());

        assertThat(fresh.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();
        assertThat(balanceOf(uuid)).isEqualByComparingTo("1.00");
    }

    @Test
    void same_id_different_reason_is_a_replay() {
        UUID uuid = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        fund(uuid, "0.00");
        UUID op = UUID.randomUUID();

        EconomyResult.Success fresh = success(economy.execute(request(MutationRequest.Kind.DEPOSIT, uuid, null,
                "10.00", op, null, "first", Map.of("try", "1"), CallerToken.ANONYMOUS)).join());
        EconomyResult.Success replay = success(economy.execute(request(MutationRequest.Kind.DEPOSIT, uuid, null,
                "10.00", op, actor, "second", Map.of("try", "2"), CallerToken.ANONYMOUS)).join());

        assertThat(fresh.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.entries()).isEqualTo(fresh.entries());
        assertThat(balanceOf(uuid)).isEqualByComparingTo("10.00");
    }

    @Test
    void different_caller_same_id_same_fingerprint_gets_the_replay() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        fund(from, "100.00");
        fund(to, "0.00");
        UUID op = UUID.randomUUID();
        CallerToken other = CallerToken.create(plugin("ConformanceCaller"), "ConformanceCaller");

        EconomyResult.Success fresh = success(economy.execute(request(MutationRequest.Kind.TRANSFER, from, to,
                "25.00", op, null, null, Map.of(), CallerToken.ANONYMOUS)).join());
        EconomyResult.Success replay = success(economy.execute(request(MutationRequest.Kind.TRANSFER, from, to,
                "25.00", op, null, null, Map.of(), other)).join());

        assertThat(fresh.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.entries()).isEqualTo(fresh.entries());
        assertThat(balanceOf(from)).isEqualByComparingTo("75.00");
        assertThat(balanceOf(to)).isEqualByComparingTo("25.00");
    }

    @Test
    void refused_submission_is_not_stored_and_a_retry_re_evaluates() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");
        UUID op = UUID.randomUUID();

        EconomyResult refused = economy.withdrawIdempotent(uuid, money("10.00"), op).join();

        assertThat(refused).isInstanceOf(EconomyResult.InsufficientFunds.class);
        assertThat(economy.findOperation(op).join()).isEmpty();

        economy.deposit(uuid, money("20.00")).join();
        EconomyResult.Success retried = success(economy.withdrawIdempotent(uuid, money("10.00"), op).join());

        assertThat(retried.replayed()).isFalse();
        assertThat(retried.operationId()).isEqualTo(op);
        assertThat(balanceOf(uuid)).isEqualByComparingTo("10.00");
        assertThat(historyOf(uuid)).filteredOn(entry -> entry.type() == TransactionType.WITHDRAWAL).hasSize(1);
    }

    @Test
    void refused_id_can_be_reused_with_different_parameters() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");
        UUID op = UUID.randomUUID();

        EconomyResult refused = economy.withdrawIdempotent(uuid, money("10.00"), op).join();
        assertThat(refused).isInstanceOf(EconomyResult.InsufficientFunds.class);

        EconomyResult.Success deposited = success(economy.depositIdempotent(uuid, money("5.00"), op).join());

        assertThat(deposited.replayed()).isFalse();
        assertThat(deposited.operationId()).isEqualTo(op);
        assertThat(balanceOf(uuid)).isEqualByComparingTo("5.00");
        assertThat(economy.findOperation(op).join()).hasValueSatisfying(stored -> {
            assertThat(stored.entries()).singleElement().satisfies(entry -> {
                assertThat(entry.type()).isEqualTo(TransactionType.DEPOSIT);
                assertThat(entry.amount()).isEqualByComparingTo("5.00");
            });
        });
    }

    // --- Concurrent submissions ---

    @Test
    void conflicting_fingerprint_race_executes_once_and_the_other_fails_with_mismatch() throws Exception {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                UUID op = UUID.randomUUID();
                int historyBefore = historyOf(uuid).size();

                List<Object> outcomes = race(pool, List.of(
                        () -> economy.depositIdempotent(uuid, money("10.00"), op).join(),
                        () -> economy.depositIdempotent(uuid, money("20.00"), op).join()));

                assertThat(outcomes).as("round %d", round)
                        .filteredOn(outcome -> outcome instanceof EconomyResult.Success).hasSize(1);
                assertThat(outcomes).as("round %d", round)
                        .filteredOn(outcome -> outcome instanceof IdempotencyMismatchException).hasSize(1);
                assertThat(historyOf(uuid)).as("history after round %d", round).hasSize(historyBefore + 1);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrent_same_id_executes_once() throws Exception {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");
        ExecutorService pool = Executors.newFixedThreadPool(SUBMISSIONS);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                UUID op = UUID.randomUUID();
                int historyBefore = historyOf(uuid).size();
                List<Callable<EconomyResult>> submissions = new ArrayList<>();
                for (int i = 0; i < SUBMISSIONS; i++) {
                    submissions.add(() -> economy.depositIdempotent(uuid, money("1.00"), op).join());
                }

                List<Object> outcomes = race(pool, submissions);

                assertThat(outcomes).as("round %d", round).allSatisfy(outcome ->
                        assertThat(outcome).isInstanceOf(EconomyResult.Success.class));
                assertThat(outcomes).as("round %d", round)
                        .filteredOn(outcome -> !((EconomyResult.Success) outcome).replayed()).hasSize(1);
                assertThat(historyOf(uuid)).as("history after round %d", round).hasSize(historyBefore + 1);
            }
            assertThat(balanceOf(uuid)).isEqualByComparingTo(BigDecimal.valueOf(ROUNDS));
        } finally {
            pool.shutdownNow();
        }
    }

    // --- findOperation ---

    @Test
    void present_after_commit() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");
        UUID op = UUID.randomUUID();
        EconomyResult.Success fresh = success(economy.depositIdempotent(uuid, money("10.00"), op).join());

        Optional<EconomyResult.Success> found = economy.findOperation(op).join();

        assertThat(found).hasValueSatisfying(stored -> {
            assertThat(stored.replayed()).isTrue();
            assertThat(stored.operationId()).isEqualTo(op);
            assertThat(stored.newBalance()).isEqualByComparingTo(fresh.newBalance());
            assertThat(stored.entries()).isEqualTo(fresh.entries());
        });
    }

    @Test
    void empty_when_nothing_committed() {
        assertThat(economy.findOperation(UUID.randomUUID()).join()).isEmpty();
    }

    @Test
    void exceptional_on_injected_lookup_failure() {
        UUID op = UUID.randomUUID();
        assumeTrue(failNextLookup(), "the provider cannot inject a lookup failure");

        assertThatThrownBy(() -> economy.findOperation(op).join()).isInstanceOf(CompletionException.class);
    }

    @Test
    void keyed_transfer_entries_hold_both_sides_fresh_and_from_findOperation() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        fund(from, "100.00");
        fund(to, "0.00");
        UUID op = UUID.randomUUID();

        EconomyResult.Success fresh = success(economy.transferIdempotent(from, to, money("30.00"), op).join());
        Optional<EconomyResult.Success> found = economy.findOperation(op).join();

        assertTransferLegs(fresh.entries(), from, to);
        assertThat(found).hasValueSatisfying(stored -> {
            assertTransferLegs(stored.entries(), from, to);
            assertThat(stored.entries()).isEqualTo(fresh.entries());
        });
    }

    @Test
    void keyed_set_entries_hold_ADMIN_SET_fresh_and_from_findOperation() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "40.00");
        UUID op = UUID.randomUUID();

        EconomyResult.Success fresh = success(economy.execute(
                keyed(MutationRequest.Kind.SET, uuid, null, "15.00", op)).join());
        Optional<EconomyResult.Success> found = economy.findOperation(op).join();

        assertSetEntry(fresh.entries(), uuid);
        assertThat(found).hasValueSatisfying(stored -> {
            assertSetEntry(stored.entries(), uuid);
            assertThat(stored.entries()).isEqualTo(fresh.entries());
        });
    }

    @Test
    void keyed_deposit_and_withdraw_entries_hold_the_one_entry_fresh_and_from_findOperation() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "100.00");
        UUID depositOp = UUID.randomUUID();
        UUID withdrawOp = UUID.randomUUID();

        EconomyResult.Success deposit = success(economy.execute(
                keyed(MutationRequest.Kind.DEPOSIT, uuid, null, "10.00", depositOp)).join());
        EconomyResult.Success withdraw = success(economy.execute(
                keyed(MutationRequest.Kind.WITHDRAW, uuid, null, "30.00", withdrawOp)).join());

        assertSingleEntry(deposit.entries(), TransactionType.DEPOSIT, uuid, "10.00");
        assertSingleEntry(withdraw.entries(), TransactionType.WITHDRAWAL, uuid, "30.00");
        assertThat(economy.findOperation(depositOp).join()).hasValueSatisfying(stored -> {
            assertSingleEntry(stored.entries(), TransactionType.DEPOSIT, uuid, "10.00");
            assertThat(stored.entries()).isEqualTo(deposit.entries());
        });
        assertThat(economy.findOperation(withdrawOp).join()).hasValueSatisfying(stored -> {
            assertSingleEntry(stored.entries(), TransactionType.WITHDRAWAL, uuid, "30.00");
            assertThat(stored.entries()).isEqualTo(withdraw.entries());
        });
    }

    // --- Restart ---

    @Test
    void same_id_after_restart_returns_the_stored_Success() {
        UUID uuid = UUID.randomUUID();
        fund(uuid, "0.00");
        UUID op = UUID.randomUUID();
        EconomyResult.Success fresh = success(economy.depositIdempotent(uuid, money("10.00"), op).join());

        TransactionalEconomy reopened = restartProvider();
        assumeTrue(reopened != null, "the provider keeps nothing across a restart");
        economy = reopened;

        EconomyResult.Success replay = success(economy.depositIdempotent(uuid, money("10.00"), op).join());
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.operationId()).isEqualTo(op);
        assertThat(replay.newBalance()).isEqualByComparingTo(fresh.newBalance());
        assertThat(replay.entries()).isEqualTo(fresh.entries());
        assertThat(balanceOf(uuid)).isEqualByComparingTo("10.00");
        assertThat(economy.findOperation(op).join()).hasValueSatisfying(
                stored -> assertThat(stored.entries()).isEqualTo(fresh.entries()));
    }

    // --- History ---

    @Test
    void request_context_appears_in_history() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        fund(from, "100.00");
        fund(to, "0.00");
        Map<String, String> metadata = Map.of("quest_id", "q-7", "source", "conformance");

        success(economy.execute(request(MutationRequest.Kind.DEPOSIT, from, null, "10.00", null, actor,
                "quest reward", metadata, CallerToken.ANONYMOUS)).join());
        success(economy.execute(request(MutationRequest.Kind.TRANSFER, from, to, "5.00", UUID.randomUUID(), actor,
                "gift", metadata, CallerToken.ANONYMOUS)).join());

        List<Transaction> fromHistory = historyOf(from);
        assertContext(entryOf(fromHistory, TransactionType.DEPOSIT), actor, "quest reward", metadata);
        assertContext(entryOf(fromHistory, TransactionType.TRANSFER_OUT), actor, "gift", metadata);
        assertContext(entryOf(historyOf(to), TransactionType.TRANSFER_IN), actor, "gift", metadata);
    }

    private Transaction entryOf(List<Transaction> history, TransactionType type) {
        return history.stream().filter(entry -> entry.type() == type).findFirst()
                .orElseThrow(() -> new AssertionError("no " + type + " entry in " + history));
    }

    private void assertContext(Transaction entry, UUID actor, String reason, Map<String, String> metadata) {
        assertThat(entry.currency().id()).as("currency of the %s entry", entry.type())
                .isEqualTo(economy.defaultCurrency().id());
        assertThat(entry.reason()).as("reason of the %s entry", entry.type()).isEqualTo(reason);
        assertThat(entry.actor()).as("actor of the %s entry", entry.type()).isEqualTo(actor);
        assertThat(entry.metadata()).as("metadata of the %s entry", entry.type()).containsAllEntriesOf(metadata);
    }

    private static void assertTransferLegs(List<Transaction> entries, UUID from, UUID to) {
        assertThat(entries).hasSize(2);
        assertThat(entries.get(0).type()).isEqualTo(TransactionType.TRANSFER_OUT);
        assertThat(entries.get(0).target()).isEqualTo(from);
        assertThat(entries.get(0).amount()).isEqualByComparingTo("30.00");
        assertThat(entries.get(1).type()).isEqualTo(TransactionType.TRANSFER_IN);
        assertThat(entries.get(1).target()).isEqualTo(to);
        assertThat(entries.get(1).amount()).isEqualByComparingTo("30.00");
        assertThat(entries.get(1).currency().id()).isEqualTo(entries.get(0).currency().id());
    }

    /**
     * Assert that {@code entries}, without its {@link TransactionType#SYSTEM}
     * side entries, is the one entry of a deposit or withdraw: its type, its
     * target, its amount and the provider's default currency.
     */
    private void assertSingleEntry(List<Transaction> entries, TransactionType type, UUID account, String amount) {
        List<Transaction> operationEntries = entries.stream()
                .filter(entry -> entry.type() != TransactionType.SYSTEM)
                .toList();
        assertThat(operationEntries).as("entries of the %s", type).singleElement().satisfies(entry -> {
            assertThat(entry.type()).isEqualTo(type);
            assertThat(entry.target()).isEqualTo(account);
            assertThat(entry.amount()).isEqualByComparingTo(amount);
            assertThat(entry.currency().id()).isEqualTo(economy.defaultCurrency().id());
        });
    }

    private static void assertSetEntry(List<Transaction> entries, UUID account) {
        assertThat(entries).singleElement().satisfies(entry -> {
            assertThat(entry.type()).isEqualTo(TransactionType.ADMIN_SET);
            assertThat(entry.target()).isEqualTo(account);
            assertThat(entry.balanceBefore()).isEqualByComparingTo("40.00");
            assertThat(entry.balanceAfter()).isEqualByComparingTo("15.00");
        });
    }

    /**
     * Run {@code calls} together, released at once by a barrier. Each outcome is
     * the call's result, or the cause of the {@link CompletionException} it
     * threw.
     */
    private static List<Object> race(ExecutorService pool, List<Callable<EconomyResult>> calls) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(calls.size());
        List<Future<Object>> futures = new ArrayList<>();
        for (Callable<EconomyResult> call : calls) {
            futures.add(pool.submit(() -> {
                barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                try {
                    return call.call();
                } catch (CompletionException completion) {
                    return completion.getCause();
                }
            }));
        }
        List<Object> outcomes = new ArrayList<>();
        for (Future<Object> future : futures) {
            outcomes.add(future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        }
        return outcomes;
    }

    /** A {@link Plugin} with only a name, for a {@link CallerToken} outside a server. */
    private static Plugin plugin(String name) {
        return (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName", "toString" -> name;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
