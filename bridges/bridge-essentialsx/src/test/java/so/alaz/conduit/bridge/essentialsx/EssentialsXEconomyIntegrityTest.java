package so.alaz.conduit.bridge.essentialsx;

import org.bukkit.event.Event;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;

import so.alaz.conduit.api.economy.Economy;
import so.alaz.conduit.api.event.EconomyTransactionEvent;
import so.alaz.conduit.api.model.TransactionType;
import so.alaz.conduit.api.result.EconomyResult;
import so.alaz.conduit.core.economy.EconomyDispatcher;
import so.alaz.conduit.core.interceptor.InterceptorBus;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Money-integrity tests for the EssentialsX bridge: transfer compensation under
 * a failing credit, transfer and set entries, account guards, and concurrent
 * read-modify-write safety.
 */
class EssentialsXEconomyIntegrityTest {

    private static final BigDecimal TEN = new BigDecimal("10.00");

    @Test
    void restored_failure_is_ProviderError() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        // Backend that refuses the credit leg (writes to `to`) before writing.
        FakeEssentialsBackend backend = new FakeEssentialsBackend() {
            @Override
            public void setBalance(@NotNull UUID uuid, @NotNull BigDecimal balance) {
                if (uuid.equals(to)) {
                    throw new EssentialsBackendException("simulated credit failure", null);
                }
                super.setBalance(uuid, balance);
            }
        };
        backend.join(from);
        backend.setBalance(from, new BigDecimal("100.00"));
        backend.join(to);

        Economy economy = new EssentialsXEconomy(backend, Runnable::run);
        EconomyResult result = economy.transfer(from, to, new BigDecimal("40.00")).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.ProviderError.class,
                error -> assertThat(error.message()).contains("written back"));
        assertThat(backend.balance(from)).isEqualByComparingTo("100.00");
        assertThat(backend.balance(to)).isEqualByComparingTo("0.00");
    }

    @Test
    void double_failure_is_Indeterminate() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        AtomicInteger sourceWrites = new AtomicInteger();
        // Backend that refuses the credit, then fails to write the debit back.
        FakeEssentialsBackend backend = new FakeEssentialsBackend() {
            @Override
            public void setBalance(@NotNull UUID uuid, @NotNull BigDecimal balance) {
                if (uuid.equals(to)) {
                    throw new EssentialsBackendException("simulated credit failure", null);
                }
                if (uuid.equals(from) && sourceWrites.incrementAndGet() > 2) {
                    throw new EssentialsWriteFailedException("simulated restore failure", null);
                }
                super.setBalance(uuid, balance);
            }
        };
        backend.join(from);
        backend.setBalance(from, new BigDecimal("100.00"));
        backend.join(to);

        Economy economy = new EssentialsXEconomy(backend, Runnable::run);
        EconomyResult result = economy.transfer(from, to, new BigDecimal("40.00")).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class, unknown -> {
            assertThat(unknown.operationId()).isNull();
            assertThat(unknown.message()).contains("may be short by 40.00");
            assertThat(unknown.cause()).hasMessage("simulated credit failure");
            assertThat(unknown.cause().getSuppressed()).singleElement()
                    .isInstanceOf(EssentialsWriteFailedException.class);
        });
        assertThat(backend.balance(from)).isEqualByComparingTo("60.00");
        assertThat(backend.balance(to)).isEqualByComparingTo("0.00");
    }

    @Test
    void credit_that_may_have_been_applied_is_Indeterminate_and_keeps_the_debit() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        // Backend that applies the credit and then fails it.
        FakeEssentialsBackend backend = new FakeEssentialsBackend() {
            @Override
            public void setBalance(@NotNull UUID uuid, @NotNull BigDecimal balance) {
                super.setBalance(uuid, balance);
                if (uuid.equals(to)) {
                    throw new EssentialsWriteFailedException("simulated failure after the write", null);
                }
            }
        };
        backend.join(from);
        backend.setBalance(from, new BigDecimal("100.00"));
        backend.join(to);

        Economy economy = new EssentialsXEconomy(backend, Runnable::run);
        EconomyResult result = economy.transfer(from, to, new BigDecimal("40.00")).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                unknown -> assertThat(unknown.message()).contains("was kept"));
        assertThat(backend.balance(from)).isEqualByComparingTo("60.00");
        assertThat(backend.balance(to)).isEqualByComparingTo("40.00");
    }

    @Test
    void failed_credit_write_that_left_the_recipient_unchanged_is_written_back() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        // Backend that fails the credit with a may-have-written failure but writes nothing.
        FakeEssentialsBackend backend = new FakeEssentialsBackend() {
            @Override
            public void setBalance(@NotNull UUID uuid, @NotNull BigDecimal balance) {
                if (uuid.equals(to)) {
                    throw new EssentialsWriteFailedException("simulated failure before the write", null);
                }
                super.setBalance(uuid, balance);
            }
        };
        backend.join(from);
        backend.setBalance(from, new BigDecimal("100.00"));
        backend.join(to);

        Economy economy = new EssentialsXEconomy(backend, Runnable::run);
        EconomyResult result = economy.transfer(from, to, new BigDecimal("40.00")).join();

        assertThat(result).isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(backend.balance(from)).isEqualByComparingTo("100.00");
        assertThat(backend.balance(to)).isEqualByComparingTo("0.00");
    }

    @Test
    void recipient_read_failure_after_the_debit_writes_the_debit_back() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        AtomicInteger recipientReads = new AtomicInteger();
        // The read of the recipient made after the debit is written fails.
        FakeEssentialsBackend backend = new FakeEssentialsBackend() {
            @Override
            public @NotNull BigDecimal balance(@NotNull UUID uuid) {
                if (uuid.equals(to) && recipientReads.incrementAndGet() == 2) {
                    throw new EssentialsBackendException("simulated recipient read failure", null);
                }
                return super.balance(uuid);
            }
        };
        backend.join(from);
        backend.setBalance(from, new BigDecimal("100.00"));
        backend.join(to);
        Economy economy = new EssentialsXEconomy(backend, Runnable::run);

        EconomyResult result = economy.transfer(from, to, TEN).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.ProviderError.class, error -> {
            assertThat(error.message()).contains("could not read the balance of " + to).contains("written back");
            assertThat(error.cause()).hasMessage("simulated recipient read failure");
        });
        assertThat(backend.stored(from)).isEqualByComparingTo("100.00");
        assertThat(backend.stored(to)).isEqualByComparingTo("0.00");
    }

    @Test
    void restore_that_a_listener_changed_is_Indeterminate() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        AtomicBoolean taxIncreases = new AtomicBoolean();
        // A listener lowers every increase of the source by 1.00; the credit is refused before writing.
        FakeEssentialsBackend backend = new FakeEssentialsBackend() {
            @Override
            public void setBalance(@NotNull UUID uuid, @NotNull BigDecimal balance) {
                if (uuid.equals(to)) {
                    throw new EssentialsAccountMissingException("simulated missing user", null);
                }
                if (uuid.equals(from) && taxIncreases.get() && balance.compareTo(stored(from)) > 0) {
                    super.setBalance(uuid, balance.subtract(new BigDecimal("1.00")));
                    return;
                }
                super.setBalance(uuid, balance);
            }
        };
        backend.join(from);
        backend.setBalance(from, new BigDecimal("100.00"));
        backend.join(to);
        taxIncreases.set(true);
        Economy economy = new EssentialsXEconomy(backend, Runnable::run);

        EconomyResult result = economy.transfer(from, to, TEN).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class, indeterminate ->
                assertThat(indeterminate.message()).contains("restored balance of " + from)
                        .contains("reads 99.00 instead of 100.00"));
        assertThat(backend.stored(from)).isEqualByComparingTo("99.00");
        assertThat(backend.stored(to)).isEqualByComparingTo("0.00");
    }

    @Test
    void restore_that_cannot_be_read_back_is_Indeterminate() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        AtomicInteger sourceReads = new AtomicInteger();
        // The credit is refused before writing; the read of the restored source balance fails.
        FakeEssentialsBackend backend = new FakeEssentialsBackend() {
            @Override
            public void setBalance(@NotNull UUID uuid, @NotNull BigDecimal balance) {
                if (uuid.equals(to)) {
                    throw new EssentialsBackendException("simulated credit failure", null);
                }
                super.setBalance(uuid, balance);
            }

            @Override
            public @NotNull BigDecimal balance(@NotNull UUID uuid) {
                if (uuid.equals(from) && sourceReads.incrementAndGet() == 3) {
                    throw new EssentialsBackendException("simulated read failure", null);
                }
                return super.balance(uuid);
            }
        };
        backend.join(from);
        backend.setBalance(from, new BigDecimal("100.00"));
        backend.join(to);
        Economy economy = new EssentialsXEconomy(backend, Runnable::run);

        EconomyResult result = economy.transfer(from, to, TEN).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class, indeterminate ->
                assertThat(indeterminate.message()).contains("restored balance of " + from)
                        .contains("could not be read back"));
        assertThat(backend.stored(from)).isEqualByComparingTo("100.00");
    }

    @Test
    void transfer_supplies_both_entries() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        FakeEssentialsBackend backend = funded(from, "100.00");
        backend.join(to);
        backend.setBalance(to, new BigDecimal("5.00"));
        Economy economy = new EssentialsXEconomy(backend, Runnable::run);

        EconomyResult result = economy.transfer(from, to, new BigDecimal("40.00"), "rent").join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Success.class, success -> {
            assertThat(success.account()).isEqualTo(from);
            assertThat(success.newBalance()).isEqualByComparingTo("60.00");
            assertThat(success.transaction()).isEqualTo(success.entries().get(0));
            assertThat(success.entries()).satisfiesExactly(
                    out -> {
                        assertThat(out.type()).isEqualTo(TransactionType.TRANSFER_OUT);
                        assertThat(out.target()).isEqualTo(from);
                        assertThat(out.amount()).isEqualByComparingTo("40.00");
                        assertThat(out.balanceBefore()).isEqualByComparingTo("100.00");
                        assertThat(out.balanceAfter()).isEqualByComparingTo("60.00");
                        assertThat(out.reason()).isEqualTo("rent");
                    },
                    in -> {
                        assertThat(in.type()).isEqualTo(TransactionType.TRANSFER_IN);
                        assertThat(in.target()).isEqualTo(to);
                        assertThat(in.amount()).isEqualByComparingTo("40.00");
                        assertThat(in.balanceBefore()).isEqualByComparingTo("5.00");
                        assertThat(in.balanceAfter()).isEqualByComparingTo("45.00");
                        assertThat(in.reason()).isEqualTo("rent");
                    });
        });
        assertThat(backend.balance(to)).isEqualByComparingTo("45.00");
    }

    @Test
    void transfer_to_the_same_account_is_refused_and_does_not_mint() {
        UUID account = UUID.randomUUID();
        FakeEssentialsBackend backend = new FakeEssentialsBackend();
        backend.join(account);
        backend.setBalance(account, new BigDecimal("100.00"));
        Economy economy = new EssentialsXEconomy(backend, Runnable::run);

        Throwable refusal = catchThrowable(() -> economy.transfer(account, account, TEN).join());
        Throwable refusalWithReason = catchThrowable(() -> economy.transfer(account, account, TEN, "self").join());

        assertThat(backend.balance(account)).isEqualByComparingTo("100.00");
        assertThat(refusal).isInstanceOf(IllegalArgumentException.class);
        assertThat(refusalWithReason).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void mutation_on_unknown_account_resolves_to_AccountNotFound() {
        FakeEssentialsBackend backend = new FakeEssentialsBackend();
        Economy economy = new EssentialsXEconomy(backend, Runnable::run);

        EconomyResult deposit = economy.deposit(UUID.randomUUID(), TEN).join();
        EconomyResult set = economy.set(UUID.randomUUID(), TEN).join();

        assertThat(deposit).isInstanceOf(EconomyResult.AccountNotFound.class);
        assertThat(set).isInstanceOf(EconomyResult.AccountNotFound.class);
    }

    @Test
    void set_returns_ADMIN_SET_entry() {
        UUID account = UUID.randomUUID();
        FakeEssentialsBackend backend = funded(account, "100.00");
        Economy economy = new EssentialsXEconomy(backend, Runnable::run);

        EconomyResult result = economy.set(account, new BigDecimal("25.00")).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Success.class, success -> {
            assertThat(success.newBalance()).isEqualByComparingTo("25.00");
            assertThat(success.entries()).singleElement().satisfies(entry -> {
                assertThat(entry.type()).isEqualTo(TransactionType.ADMIN_SET);
                assertThat(entry.target()).isEqualTo(account);
                assertThat(entry.balanceBefore()).isEqualByComparingTo("100.00");
                assertThat(entry.balanceAfter()).isEqualByComparingTo("25.00");
                assertThat(entry.amount()).isEqualByComparingTo("75.00");
            });
        });
    }

    @Test
    void set_through_the_dispatcher_publishes_exactly_one_event() {
        UUID account = UUID.randomUUID();
        FakeEssentialsBackend backend = funded(account, "100.00");
        List<Event> events = new CopyOnWriteArrayList<>();
        Economy economy = new EconomyDispatcher(new EssentialsXEconomy(backend, Runnable::run),
                new InterceptorBus(), events::add);

        assertThat(economy.set(account, new BigDecimal("140.00")).join()).isInstanceOf(EconomyResult.Success.class);

        assertThat(events).singleElement().isInstanceOfSatisfying(EconomyTransactionEvent.class, event -> {
            assertThat(event.getTransaction().type()).isEqualTo(TransactionType.ADMIN_SET);
            assertThat(event.getTransaction().target()).isEqualTo(account);
            assertThat(event.getTransaction().balanceBefore()).isEqualByComparingTo("100.00");
            assertThat(event.getTransaction().balanceAfter()).isEqualByComparingTo("140.00");
        });
    }

    @Test
    void concurrent_withdrawals_never_overdraw() throws Exception {
        UUID account = UUID.randomUUID();
        FakeEssentialsBackend backend = new FakeEssentialsBackend();
        backend.join(account);
        backend.setBalance(account, new BigDecimal("100.00")); // exactly 10 withdrawals of 10

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            Economy economy = new EssentialsXEconomy(backend, pool);
            int attempts = 50; // far more than the balance allows

            CompletableFuture<?>[] futures = new CompletableFuture<?>[attempts];
            for (int i = 0; i < attempts; i++) {
                futures[i] = economy.withdraw(account, TEN);
            }
            CompletableFuture.allOf(futures).join();

            long successes = 0;
            for (CompletableFuture<?> future : futures) {
                if (((EconomyResult) future.join()) instanceof EconomyResult.Success) {
                    successes++;
                }
            }
            // Without per-account locking this races and overdraws; with it,
            // exactly 10 succeed and the balance never goes negative.
            assertThat(successes).isEqualTo(10);
            assertThat(backend.balance(account)).isEqualByComparingTo("0.00");
        } finally {
            pool.shutdown();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void deposit_and_withdrawal_whose_balance_a_listener_changed_are_Indeterminate_and_kept() {
        UUID account = UUID.randomUUID();
        FakeEssentialsBackend backend = funded(account, "100.00");
        backend.listenerAdds(account, new BigDecimal("-1.00"));
        Economy economy = new EssentialsXEconomy(backend, Runnable::run);

        EconomyResult deposit = economy.deposit(account, TEN).join();
        EconomyResult withdrawal = economy.withdraw(account, TEN).join();

        assertThat(deposit).isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                indeterminate -> assertThat(indeterminate.message()).contains("reads 109.00 instead of 110.00"));
        assertThat(withdrawal).isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                indeterminate -> assertThat(indeterminate.message()).contains("reads 98.00 instead of 99.00"));
        assertThat(backend.stored(account)).isEqualByComparingTo("98.00");
    }

    @Test
    void transfer_whose_debit_a_listener_changed_is_Indeterminate_and_credits_nothing() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        FakeEssentialsBackend backend = funded(from, "100.00");
        backend.join(to);
        backend.listenerAdds(from, new BigDecimal("2.00"));
        Economy economy = new EssentialsXEconomy(backend, Runnable::run);

        EconomyResult result = economy.transfer(from, to, TEN).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                indeterminate -> assertThat(indeterminate.message()).contains("nothing was credited"));
        assertThat(backend.stored(from)).isEqualByComparingTo("92.00");
        assertThat(backend.stored(to)).isEqualByComparingTo("0.00");
    }

    @Test
    void transfer_whose_credit_a_listener_changed_is_Indeterminate_and_keeps_both_writes() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        FakeEssentialsBackend backend = funded(from, "100.00");
        backend.join(to);
        backend.listenerAdds(to, new BigDecimal("-3.00"));
        Economy economy = new EssentialsXEconomy(backend, Runnable::run);

        EconomyResult result = economy.transfer(from, to, TEN).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                indeterminate -> assertThat(indeterminate.message()).contains("the debit of 10.00 from " + from
                        + " was kept"));
        assertThat(backend.stored(from)).isEqualByComparingTo("90.00");
        assertThat(backend.stored(to)).isEqualByComparingTo("7.00");
    }

    @Test
    void set_reports_the_balance_a_listener_changed() {
        UUID account = UUID.randomUUID();
        FakeEssentialsBackend backend = funded(account, "100.00");
        backend.listenerAdds(account, new BigDecimal("5.00"));
        Economy economy = new EssentialsXEconomy(backend, Runnable::run);

        EconomyResult result = economy.set(account, new BigDecimal("25.00")).join();

        assertThat(result).isInstanceOfSatisfying(EconomyResult.Success.class, success -> {
            assertThat(success.newBalance()).isEqualByComparingTo("30.00");
            assertThat(success.entries()).singleElement().satisfies(entry -> {
                assertThat(entry.balanceAfter()).isEqualByComparingTo("30.00");
                assertThat(entry.amount()).isEqualByComparingTo("70.00");
            });
        });
    }

    @Test
    void balance_that_cannot_be_read_back_is_Indeterminate() {
        UUID account = UUID.randomUUID();
        AtomicInteger reads = new AtomicInteger();
        // The read before the write succeeds; the read back fails.
        FakeEssentialsBackend backend = new FakeEssentialsBackend() {
            @Override
            public @NotNull BigDecimal balance(@NotNull UUID uuid) {
                if (reads.incrementAndGet() % 2 == 0) {
                    throw new EssentialsBackendException("simulated read failure", null);
                }
                return super.balance(uuid);
            }
        };
        backend.join(account);
        backend.setBalance(account, new BigDecimal("100.00"));
        Economy economy = new EssentialsXEconomy(backend, Runnable::run);

        EconomyResult deposit = economy.deposit(account, TEN).join();
        EconomyResult set = economy.set(account, new BigDecimal("50.00")).join();

        assertThat(deposit).isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                indeterminate -> assertThat(indeterminate.message()).contains("could not be read back"));
        assertThat(set).isInstanceOfSatisfying(EconomyResult.Indeterminate.class,
                indeterminate -> assertThat(indeterminate.message()).contains("could not be read back"));
        assertThat(backend.stored(account)).isEqualByComparingTo("50.00");
    }

    @Test
    void write_for_a_user_EssentialsX_no_longer_has_is_AccountNotFound() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        // EssentialsX reports the user, then finds no user when it writes.
        FakeEssentialsBackend backend = new FakeEssentialsBackend() {
            @Override
            public void setBalance(@NotNull UUID uuid, @NotNull BigDecimal balance) {
                if (uuid.equals(to)) {
                    throw new EssentialsAccountMissingException("simulated missing user", null);
                }
                super.setBalance(uuid, balance);
            }
        };
        backend.join(from);
        backend.setBalance(from, new BigDecimal("100.00"));
        backend.join(to);
        Economy economy = new EssentialsXEconomy(backend, Runnable::run);

        EconomyResult deposit = economy.deposit(to, TEN).join();
        EconomyResult set = economy.set(to, TEN).join();
        EconomyResult transfer = economy.transfer(from, to, TEN).join();

        assertThat(deposit).isEqualTo(new EconomyResult.AccountNotFound(to));
        assertThat(set).isEqualTo(new EconomyResult.AccountNotFound(to));
        assertThat(transfer).isEqualTo(new EconomyResult.AccountNotFound(to));
        assertThat(backend.stored(from)).isEqualByComparingTo("100.00");
        assertThat(backend.stored(to)).isEqualByComparingTo("0.00");
    }

    private static FakeEssentialsBackend funded(UUID account, String balance) {
        FakeEssentialsBackend backend = new FakeEssentialsBackend();
        backend.join(account);
        backend.setBalance(account, new BigDecimal(balance));
        return backend;
    }
}
