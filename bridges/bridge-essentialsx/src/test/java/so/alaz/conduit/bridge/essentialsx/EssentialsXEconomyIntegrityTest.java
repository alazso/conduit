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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Money-integrity tests for the EssentialsX bridge: transfer atomicity under a
 * failing credit, account guards, and concurrent read-modify-write safety.
 */
class EssentialsXEconomyIntegrityTest {

    private static final BigDecimal TEN = new BigDecimal("10.00");

    @Test
    void transfer_rolls_back_debit_when_credit_fails() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        // Backend that fails the credit leg (writes to `to`).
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

        assertThat(result).isInstanceOf(EconomyResult.ProviderError.class);
        assertThat(backend.balance(from)).isEqualByComparingTo("100.00");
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

    private static FakeEssentialsBackend funded(UUID account, String balance) {
        FakeEssentialsBackend backend = new FakeEssentialsBackend();
        backend.join(account);
        backend.setBalance(account, new BigDecimal(balance));
        return backend;
    }
}
